import com.google.zxing.BarcodeFormat
import com.google.zxing.client.j2se.MatrixToImageWriter
import com.google.zxing.qrcode.QRCodeWriter
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.pebble.respondTemplate
import io.ktor.server.request.path
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.UUID

fun Route.clubRoutes(database: ClubDatabase, baseUrl: String) {
    get("/") { call.respondRedirect("/events") }
    get("/login") {
        call.showPage("login", values = mapOf("next" to eventLink(call.request.queryParameters["next"])))
    }

    authenticate("login-form") {
        post("/login") {
            val account = call.principal<AccountSnapshot>() ?: return@post call.respondRedirect("/login")
            val role = account.user.role
            val adminToken = if (role == Role.ADMINISTRATOR) UUID.randomUUID().toString() else null
            call.sessions.set(UserSession(account.user.id, account.version, adminToken))
            val home = when (role) {
                Role.ADMINISTRATOR -> "/admin"
                Role.TEACHER -> "/review"
                Role.ORGANIZER -> "/organizer"
                else -> "/events"
            }
            call.respondRedirect(eventLink(call.request.queryParameters["next"]) ?: home)
        }
    }

    // QR links open published activity details for guests and signed-in users.
    authenticate("signed-in", optional = true) {
        get("/events/{id}") {
            val user = call.principal<UserSession>()?.let { database.sessionUser(it.userId, it.accountVersion) }
            val event = call.eventId()?.let(database::publishedEvent)
            if (event == null) call.notFound(user)
            else call.eventPage(database, user, event)
        }
    }

    authenticate("signed-in") {
        post("/logout") {
            call.sessions.clear<UserSession>()
            call.respondRedirect("/login")
        }
        studentRoutes(database, baseUrl)
        managementRoutes(database)
        adminRoutes(database)
    }
}

private fun Route.studentRoutes(database: ClubDatabase, baseUrl: String) {
    get("/events") {
        call.withUser(database) { user ->
            val query = call.request.queryParameters
            fun filter(name: String): String =
                if (query["remove"] == name) "" else query[name].orEmpty()

            val date = filter("date")
            val search = EventSearch(
                filter("q").trim(),
                filter("club").toIntOrNull(),
                filter("category"),
                runCatching { LocalDate.parse(date) }.getOrNull()
            )
            call.showPage("events", user, mapOf(
                "events" to database.publishedEvents(search),
                "clubs" to database.clubs(),
                "categories" to CATEGORIES,
                "search" to search,
                "date" to date,
                "reminders" to if (user.role == Role.STUDENT) database.dueReminders(user.id) else emptyList<Registration>()
            ))
        }
    }

    get("/events/{id}/qr") {
        call.withUser(database) { user ->
            val event = call.eventId()?.let(database::publishedEvent)
            if (event == null) return@withUser call.notFound(user)
            val pixels = QRCodeWriter().encode("$baseUrl/events/${event.id}", BarcodeFormat.QR_CODE, 256, 256)
            val bytes = ByteArrayOutputStream()
            MatrixToImageWriter.writeToStream(pixels, "PNG", bytes)
            call.respondBytes(bytes.toByteArray(), ContentType.Image.PNG)
        }
    }

    post("/events/{id}/register") {
        call.withUser(database, Role.STUDENT) { user ->
            val event = call.eventId()?.let(database::publishedEvent)
            if (event == null) return@withUser call.notFound(user)
            val agreed = call.receiveParameters()["eligible"] == "yes"
            try {
                call.writeAs(database, user.role) { database.register(it.id, event.id, agreed) }
                call.respondRedirect("/registrations?notice=registered")
            } catch (problem: FormProblem) {
                val current = database.publishedEvent(event.id)
                if (current == null) call.notFound(user)
                else call.eventPage(database, user, current, problem.message)
            }
        }
    }

    get("/registrations") {
        call.withUser(database, Role.STUDENT) { user -> call.registrationsPage(database, user) }
    }

    post("/registrations/{id}/withdraw") {
        call.withUser(database, Role.STUDENT) { user ->
            val id = call.eventId() ?: return@withUser call.notFound(user)
            try {
                call.writeAs(database, user.role) { database.withdraw(it.id, id) }
                call.respondRedirect("/registrations?notice=withdrawn")
            } catch (problem: FormProblem) {
                call.registrationsPage(database, user, problem.message)
            }
        }
    }

    post("/registrations/{id}/reminder") {
        call.withUser(database, Role.STUDENT) { user ->
            val id = call.eventId() ?: return@withUser call.notFound(user)
            val option = call.receiveParameters()["minutes"]
            try {
                val minutes = when (option) {
                    "off" -> null
                    else -> option?.toIntOrNull() ?: throw FormProblem("Choose a reminder from the list.")
                }
                call.writeAs(database, user.role) { database.setReminder(it.id, id, minutes) }
                call.respondRedirect("/registrations?notice=reminder")
            } catch (problem: FormProblem) {
                call.registrationsPage(database, user, problem.message)
            }
        }
    }

    get("/announcements") {
        call.withUser(database) { user ->
            call.showPage("announcements", user, mapOf(
                "announcements" to database.announcements(),
                "saved" to (call.request.queryParameters["saved"] == "yes")
            ))
        }
    }
}

private suspend fun RoutingCall.eventPage(
    database: ClubDatabase, user: User?, event: ClubEvent, error: String? = null
) {
    val registered = user?.role == Role.STUDENT && database.isRegistered(user.id, event.id)
    val unavailable = when {
        registered -> "You are already registered."
        !database.now().isBefore(event.details.deadline) -> "Registration has closed."
        event.placesLeft == 0 -> "This event is full."
        else -> null
    }
    showPage("event", user, mapOf(
        "event" to event, "unavailable" to unavailable, "registered" to registered, "error" to error
    ), if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

private suspend fun RoutingCall.registrationsPage(database: ClubDatabase, user: User, error: String? = null) {
    val notice = when (request.queryParameters["notice"]) {
        "registered" -> "Registration successful."
        "withdrawn" -> "You withdrew from the activity. Your place is available again."
        "reminder" -> "Reminder settings saved."
        else -> null
    }
    val time = database.now()
    val registrations = database.registrations(user.id)
    val available = registrations.filter { it.active && it.event.status == EventStatus.APPROVED }
    showPage("registrations", user, mapOf(
        "registrations" to registrations,
        "reminders" to database.dueReminders(user.id),
        "messages" to database.messages(user.id),
        "reminderOptions" to REMINDER_OPTIONS.map { mapOf("minutes" to it.key, "label" to it.value) },
        "canWithdraw" to available.filter { time.isBefore(it.event.details.deadline) }.map { it.event.id },
        "canRemind" to available.filter { time.isBefore(it.event.details.startsAt) }.map { it.event.id },
        "notice" to notice,
        "error" to error
    ), if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

fun RoutingCall.eventId(): Int? = parameters["id"]?.toIntOrNull()

internal fun <T> RoutingCall.writeAs(database: ClubDatabase, role: Role, action: (User) -> T): T {
    val session = principal<UserSession>() ?: throw AccountChanged()
    return database.writeAs(session.userId, session.accountVersion, role, action)
}

suspend fun RoutingCall.withUser(database: ClubDatabase, role: Role? = null, action: suspend (User) -> Unit) {
    val user = principal<UserSession>()?.let { database.sessionUser(it.userId, it.accountVersion) }
    when {
        user == null -> respondRedirect("/login")
        role != null && user.role != role -> showPage("error", user,
            mapOf("title" to "Access denied", "error" to "This page is for another account role."),
            HttpStatusCode.Forbidden)
        else -> try {
            action(user)
        } catch (_: AccountChanged) {
            sessions.clear<UserSession>()
            respondRedirect("/login")
        }
    }
}

suspend fun ApplicationCall.notFound(user: User?) = showPage("error", user,
    mapOf("title" to "Activity not found", "error" to "This activity does not exist or is unavailable."),
    HttpStatusCode.NotFound)

suspend fun ApplicationCall.showPage(
    page: String, user: User? = null, values: Map<String, Any?> = emptyMap(), status: HttpStatusCode = HttpStatusCode.OK
) {
    response.status(status)
    val model = mutableMapOf<String, Any>(
        "isStudent" to (user?.role == Role.STUDENT),
        "isOrganizer" to (user?.role == Role.ORGANIZER),
        "isTeacher" to (user?.role == Role.TEACHER),
        "isAdministrator" to (user?.role == Role.ADMINISTRATOR)
    )
    if (user != null) {
        model["user"] = user
        val path = request.path().trimEnd('/')
        val section = path.removePrefix("/").substringBefore('/')
        model["navCurrent"] = mapOf(section to if (path == "/$section") "page" else "location")
    }
    for ((key, value) in values) {
        if (value != null) model[key] = value
    }
    respondTemplate("$page.peb", model)
}
