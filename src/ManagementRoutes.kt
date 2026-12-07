import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.*
import java.time.LocalDateTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

fun Route.managementRoutes(database: ClubDatabase) {
    route("/organizer") {
        get {
            call.withUser(database, Role.ORGANIZER) { user ->
                call.showPage("organizer", user, mapOf("events" to database.organizerEvents(user.id)))
            }
        }
        get("/events/new") {
            call.withUser(database, Role.ORGANIZER) { user -> call.eventForm(user, EventFields()) }
        }
        post("/events/new") {
            call.withUser(database, Role.ORGANIZER) { user ->
                val fields = EventFields.read(call.receiveParameters())
                try {
                    val id = call.writeAs(database, user.role) { database.createEvent(it, fields.details()) }
                    call.respondRedirect("/organizer/events/$id?notice=submitted")
                } catch (problem: FormProblem) {
                    call.eventForm(user, fields, problem = problem)
                }
            }
        }
        get("/events/{id}") {
            call.withUser(database, Role.ORGANIZER) { user ->
                call.organizerPage(database, user)
            }
        }
        get("/events/{id}/edit") {
            call.withUser(database, Role.ORGANIZER) { user ->
                val event = call.eventId()?.let { database.organizerEvent(user.id, it) }
                if (event == null || event.status == EventStatus.CANCELLED) return@withUser call.notFound(user)
                call.eventForm(user, EventFields.from(event.details), event)
            }
        }
        post("/events/{id}/edit") {
            call.withUser(database, Role.ORGANIZER) { user ->
                val event = call.eventId()?.let { database.organizerEvent(user.id, it) }
                if (event == null) return@withUser call.notFound(user)
                val fields = EventFields.read(call.receiveParameters())
                try {
                    call.writeAs(database, user.role) { database.editEvent(it.id, event.id, fields.details()) }
                    val notice = if (event.status == EventStatus.REJECTED) "submitted" else "updated"
                    call.respondRedirect("/organizer/events/${event.id}?notice=$notice")
                } catch (problem: FormProblem) {
                    call.eventForm(user, fields, event, problem)
                }
            }
        }
        post("/events/{id}/cancel") {
            call.withUser(database, Role.ORGANIZER) { user ->
                val event = call.eventId()?.let { database.organizerEvent(user.id, it) }
                if (event == null) return@withUser call.notFound(user)
                try {
                    call.writeAs(database, user.role) { database.cancelEvent(it.id, event.id) }
                    call.respondRedirect("/organizer/events/${event.id}?notice=cancelled")
                } catch (problem: FormProblem) {
                    call.organizerPage(database, user, problem.message)
                }
            }
        }
        get("/announcements/new") {
            call.withUser(database, Role.ORGANIZER) { user -> call.announcementForm(user) }
        }
        post("/announcements/new") {
            call.withUser(database, Role.ORGANIZER) { user ->
                val form = call.receiveParameters()
                val title = form["title"].orEmpty().trim()
                val body = form["body"].orEmpty().trim()
                try {
                    call.writeAs(database, user.role) { database.postAnnouncement(it, title, body) }
                    call.respondRedirect("/announcements?saved=yes")
                } catch (problem: FormProblem) {
                    call.announcementForm(user, title, body, problem.message)
                }
            }
        }
    }

    route("/review") {
        get {
            call.withUser(database, Role.TEACHER) { user ->
                val notice = when (call.request.queryParameters["notice"]) {
                    "approved" -> "Activity approved and published."
                    "rejected" -> "Activity returned to the organizer."
                    else -> null
                }
                call.showPage("review-list", user, mapOf("events" to database.pendingEvents(), "notice" to notice))
            }
        }
        get("/{id}") {
            call.withUser(database, Role.TEACHER) { user ->
                val event = call.eventId()?.let(database::pendingEvent)
                if (event == null) return@withUser call.notFound(user)
                call.showPage("review-event", user, mapOf("event" to event))
            }
        }
        post("/{id}") {
            call.withUser(database, Role.TEACHER) { user ->
                val event = call.eventId()?.let(database::pendingEvent)
                if (event == null) return@withUser call.notFound(user)
                val form = call.receiveParameters()
                val reason = form["reason"].orEmpty().trim()
                try {
                    val approve = when (form["decision"]) {
                        "approve" -> true
                        "reject" -> false
                        else -> throw FormProblem("Choose whether to approve or reject the activity.")
                    }
                    call.writeAs(database, user.role) { database.reviewEvent(event.id, approve, reason) }
                    val notice = if (approve) "approved" else "rejected"
                    call.respondRedirect("/review?notice=$notice")
                } catch (problem: FormProblem) {
                    call.showPage("review-event", user, mapOf(
                        "event" to event, "reason" to reason, "error" to problem.message
                    ), HttpStatusCode.BadRequest)
                }
            }
        }
    }
}

private suspend fun RoutingCall.organizerPage(database: ClubDatabase, user: User, error: String? = null) {
    val event = eventId()?.let { database.organizerEvent(user.id, it) } ?: return notFound(user)
    val notice = when (request.queryParameters["notice"]) {
        "submitted" -> "Activity submitted for review."
        "updated" -> "Activity updated."
        "cancelled" -> "Activity cancelled."
        else -> null
    }
    showPage("organizer-event", user, mapOf(
        "event" to event, "participants" to database.participants(user.id, event.id),
        "published" to (event.status == EventStatus.APPROVED),
        "rejected" to (event.status == EventStatus.REJECTED),
        "cancelled" to (event.status == EventStatus.CANCELLED),
        "notice" to notice, "error" to error
    ), if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

private suspend fun RoutingCall.eventForm(
    user: User, fields: EventFields, event: ClubEvent? = null, problem: FormProblem? = null
) {
    showPage("event-form", user, mapOf(
        "fields" to fields, "event" to event, "categories" to CATEGORIES,
        "error" to problem?.message, "invalidField" to problem?.field,
        "resubmitting" to (event?.status == EventStatus.REJECTED)
    ), if (problem == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

private suspend fun RoutingCall.announcementForm(
    user: User, title: String = "", body: String = "", error: String? = null
) {
    showPage("announcement-form", user, mapOf("heading" to title, "body" to body, "error" to error),
        if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

internal data class EventFields(
    val title: String = "", val description: String = "", val category: String = "", val venue: String = "",
    val requirements: String = "", val capacity: String = "", val start: String = "", val deadline: String = ""
) {
    // Keep submitted text so a validation error doesn't erase the organizer's work.
    fun details(): EventDetails = EventDetails(
        title, description, category, venue, requirements,
        capacity.toIntOrNull() ?: throw FormProblem("Enter a whole number for capacity.", "capacity"),
        parseTime(start, "start", "start time"), parseTime(deadline, "deadline", "registration deadline")
    )

    private fun parseTime(value: String, field: String, label: String): LocalDateTime = try {
        LocalDateTime.parse(value).truncatedTo(ChronoUnit.MINUTES)
    } catch (_: DateTimeParseException) {
        throw FormProblem("Enter a valid $label.", field)
    }

    companion object {
        fun read(form: Parameters) = EventFields(
            form["title"].orEmpty().trim(), form["description"].orEmpty().trim(),
            form["category"].orEmpty(), form["venue"].orEmpty().trim(),
            form["requirements"].orEmpty().trim(), form["capacity"].orEmpty().trim(),
            form["start"].orEmpty(), form["deadline"].orEmpty()
        )

        fun from(details: EventDetails) = EventFields(
            details.title, details.description, details.category, details.venue, details.requirements,
            details.capacity.toString(), details.startsAt.truncatedTo(ChronoUnit.MINUTES).toString(),
            details.deadline.truncatedTo(ChronoUnit.MINUTES).toString()
        )
    }
}
