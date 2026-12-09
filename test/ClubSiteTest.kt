import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.client.j2se.BufferedImageLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.imageio.ImageIO

class ClubSiteTest : FreeSpec({
    "navigation identifies the current section for each account role" {
        testApplication {
            configureTestSite()
            val currentLink = Regex("""<a\b(?=[^>]*\baria-current="([^"]+)")[^>]*\bhref="([^"]+)"[^>]*>""")
            val pages = listOf(
                Triple("20260001", "/events?q=chess", "/events" to "page"),
                Triple("20260001", "/events/1", "/events" to "location"),
                Triple("20260001", "/announcements", "/announcements" to "page"),
                Triple("20260001", "/registrations", "/registrations" to "page"),
                Triple("organizer", "/organizer/events/new", "/organizer" to "location"),
                Triple("teacher", "/review", "/review" to "page")
            )

            for ((account, path, expected) in pages) {
                val client = browser()
                client.login(account).status shouldBe HttpStatusCode.Found
                val response = client.get(path)
                response.status shouldBe HttpStatusCode.OK
                currentLink.findAll(response.bodyAsText()).map { match ->
                    match.groupValues[2] to match.groupValues[1]
                }.toList() shouldBe listOf(expected)
            }
        }
    }

    "the chess cover is served on the activity list and detail pages" {
        testApplication {
            configureTestSite()
            val student = browser()
            student.login("20260001")

            val list = student.get("/events?q=chess").bodyAsText()
            list shouldContain "Chess night for beginners"
            list shouldContain "/static/chess-cover.jpg"

            val detailPath = Regex("""href="(/events/\d+)"""").find(list)!!.groupValues[1]
            student.get(detailPath).bodyAsText() shouldContain "/static/chess-cover.jpg"
            val cover = student.get("/static/chess-cover.jpg")
            cover.status shouldBe HttpStatusCode.OK
            cover.headers[HttpHeaders.ContentType] shouldBe "image/jpeg"
        }
    }

    "a teacher reviews an activity before it can be found or registered for" {
        testApplication {
            configureTestSite()
            val student = browser()
            val organizer = browser()
            val teacher = browser()
            val guest = browser()
            guest.get("/events/1").apply {
                status shouldBe HttpStatusCode.OK
                bodyAsText().let {
                    it shouldContain "Guitar practice for beginners"
                    it shouldContain "/static/guitar-cover.jpg"
                    it shouldContain "href=\"/login?next=/events/1\">Sign in to register"
                    it shouldNotContain "Confirm registration"
                    it shouldNotContain "Registration QR code"
                }
            }
            guest.get("/events").location shouldBe "/login"
            guest.get("/events/1/qr").location shouldBe "/login"
            guest.form("/events/1/register", "eligible" to "yes").location shouldBe "/login"
            student.form("/login?next=/events/1", "account" to "20260001", "password" to "wrong").apply {
                status shouldBe HttpStatusCode.Unauthorized
                bodyAsText() shouldContain "Account ID or password is incorrect."
            }
            student.login("20260001", "/events/1").location shouldBe "/events/1"
            student.get("/events/1").bodyAsText() shouldContain "Confirm registration"
            organizer.login("organizer").location shouldBe "/organizer"
            teacher.login("teacher").location shouldBe "/review"

            organizer.get("/organizer/events/new").bodyAsText() shouldContain "Submit for review"
            organizer.form("/organizer/events/new", *activity(title = "")).apply {
                status shouldBe HttpStatusCode.BadRequest
                bodyAsText().let {
                    it shouldContain "Enter an activity title"
                    it shouldContain "aria-invalid=\"true\""
                }
            }
            organizer.form("/organizer/events/new", *activity(deadline = "2026-11-21T17:00")).apply {
                status shouldBe HttpStatusCode.BadRequest
                bodyAsText() shouldContain "The registration deadline must be in the future."
            }
            val draft = organizer.form("/organizer/events/new", *activity())
            val id = draft.location.substringBefore("?").substringAfterLast("/")
            draft.status shouldBe HttpStatusCode.Found
            organizer.get("/organizer/events/$id").bodyAsText() shouldContain "Pending review"
            student.get("/events?q=Workshop").bodyAsText() shouldContain "No published activities match"
            student.get("/events/$id").status shouldBe HttpStatusCode.NotFound
            guest.get("/events/$id").status shouldBe HttpStatusCode.NotFound
            student.get("/events/$id/qr").status shouldBe HttpStatusCode.NotFound
            student.form("/review/$id", "decision" to "approve").status shouldBe HttpStatusCode.Forbidden
            teacher.get("/review").bodyAsText() shouldContain "Workshop for new players"
            teacher.get("/review/$id").bodyAsText() shouldContain "Approve and publish"

            teacher.form("/review/$id", "decision" to "reject").apply {
                status shouldBe HttpStatusCode.BadRequest
                bodyAsText() shouldContain "Enter a reason"
            }
            teacher.form("/review/$id", "decision" to "reject", "reason" to "Confirm the room number.").location shouldBe
                "/review?notice=rejected"
            organizer.get("/organizer/events/$id").bodyAsText() shouldContain "Confirm the room number."
            guest.get("/events/$id").status shouldBe HttpStatusCode.NotFound
            organizer.get("/organizer/events/$id/edit").bodyAsText() shouldContain "Workshop for new players"
            organizer.form("/organizer/events/$id/edit", *activity(venue = "Room 206")).location shouldBe
                "/organizer/events/$id?notice=submitted"
            teacher.form("/review/$id", "decision" to "approve").location shouldBe "/review?notice=approved"
            teacher.get("/review").bodyAsText() shouldContain "No activities awaiting review."

            student.get("/events?q=NEW&club=1&category=Music&date=2026-11-24").bodyAsText().let {
                it shouldContain "Workshop for new players"
                it shouldNotContain "Weekend basketball practice"
            }
            student.get("/events?q=Workshop&club=2&remove=club").bodyAsText() shouldContain "Workshop for new players"
            student.get("/events/$id").bodyAsText() shouldContain "Room 206"
            val qr = student.get("/events/$id/qr")
            qr.headers[HttpHeaders.ContentType] shouldBe "image/png"
            val image = ImageIO.read(ByteArrayInputStream(qr.bodyAsBytes()))
            val symbol = BinaryBitmap(HybridBinarizer(BufferedImageLuminanceSource(image)))
            val link = MultiFormatReader().decode(symbol).text
            link shouldBe "http://localhost:8080/events/$id"
            guest.get(URI(link).path).apply {
                status shouldBe HttpStatusCode.OK
                bodyAsText() shouldContain "Room 206"
            }

            student.form("/logout").location shouldBe "/login"
            student.get("/registrations").location shouldBe "/login"
        }
    }

    "students can withdraw, set a reminder and see organizer updates" {
        testApplication {
            val clock = TestClock()
            val database = configureTestSite(clock)
            val organizer = browser()
            val student = browser()
            val secondStudent = browser()
            val otherOrganizer = browser()
            organizer.login("organizer")
            student.login("20260001")
            secondStudent.login("20260002")
            otherOrganizer.login("sports")

            val owner = database.user("organizer")!!
            val details = EventDetails("One-place lesson", "Starter chords", "Music", "Room 204", "Open to all",
                1, clock.localTime().plusHours(5), clock.localTime().plusHours(4))
            val id = database.createEvent(owner, details)
            database.reviewEvent(id, approved = true, reason = "")
            val closingId = database.createEvent(owner, details.copy(title = "Closing soon"))
            database.reviewEvent(closingId, approved = true, reason = "")
            otherOrganizer.get("/organizer/events/$id").status shouldBe HttpStatusCode.NotFound
            student.form("/events/$id/register").bodyAsText() shouldContain "Confirm that you meet"
            student.form("/events/$id/register", "eligible" to "yes").location shouldBe "/registrations?notice=registered"
            student.form("/events/$id/register", "eligible" to "yes").bodyAsText() shouldContain "already registered"
            secondStudent.form("/events/$id/register", "eligible" to "yes").bodyAsText() shouldContain "This event is full"
            organizer.get("/organizer/events/$id").bodyAsText().let {
                it shouldContain "1 / 1 registered"
                it shouldContain "20260001"
                it shouldNotContain "20260002"
            }
            student.form("/registrations/$id/reminder", "minutes" to "60").location shouldBe "/registrations?notice=reminder"
            student.get("/registrations").bodyAsText().let {
                it shouldContain "In-app reminder from"
                it shouldContain "Withdraw registration"
                it shouldNotContain "Upcoming reminders"
            }
            student.form("/registrations/$id/reminder", "minutes" to "off").location shouldBe "/registrations?notice=reminder"
            student.get("/registrations").bodyAsText() shouldNotContain "In-app reminder from"
            student.form("/registrations/$id/withdraw").location shouldBe "/registrations?notice=withdrawn"
            student.get("/registrations").bodyAsText() shouldContain "Withdrawn"
            secondStudent.form("/events/$id/register", "eligible" to "yes").location shouldBe "/registrations?notice=registered"
            secondStudent.form("/registrations/$id/reminder", "minutes" to "180").location shouldBe "/registrations?notice=reminder"

            clock.advanceHours(3)
            secondStudent.get("/events").bodyAsText() shouldContain "Upcoming reminders"
            val updated = arrayOf(
                "title" to "One-place lesson", "description" to "Starter chords", "category" to "Music",
                "venue" to "Room 206", "requirements" to "Open to all", "capacity" to "2",
                "start" to details.startsAt.toString(), "deadline" to details.deadline.toString()
            )
            organizer.form("/organizer/events/$id/edit", *updated).location shouldBe "/organizer/events/$id?notice=updated"
            secondStudent.get("/registrations").bodyAsText().let {
                it shouldContain "Room 206"
                it shouldContain "The organizer updated this event."
            }
            student.form("/events/$id/register", "eligible" to "yes").location shouldBe "/registrations?notice=registered"
            clock.advanceHours(1)
            student.get("/events/$id").bodyAsText() shouldContain "You are already registered."
            secondStudent.get("/events/$closingId").bodyAsText() shouldContain "Registration has closed."
            secondStudent.form("/events/$closingId/register", "eligible" to "yes").status shouldBe HttpStatusCode.BadRequest
            student.get("/registrations").bodyAsText() shouldNotContain "Withdraw registration"
            student.form("/registrations/$id/withdraw").bodyAsText() shouldContain "This registration can no longer be withdrawn."
            organizer.form("/organizer/events/$id/cancel").location shouldBe "/organizer/events/$id?notice=cancelled"
            browser().get("/events/$id").status shouldBe HttpStatusCode.NotFound
            secondStudent.get("/registrations").bodyAsText().let {
                it shouldContain "The organizer cancelled this event."
                it shouldContain "Event cancelled"
                it shouldNotContain "Upcoming reminders"
            }
        }
    }

    "the administration pages and writes require an administrator" {
        testApplication {
            val database = configureTestSite()
            browser().get("/admin").location shouldBe "/login"
            for (account in listOf("20260001", "organizer", "teacher")) {
                val viewer = browser()
                viewer.login(account)
                viewer.get("/admin").status shouldBe HttpStatusCode.Forbidden
                viewer.get("/admin/users").status shouldBe HttpStatusCode.Forbidden
                viewer.form("/admin/clubs/new", "name" to "Restricted club").status shouldBe HttpStatusCode.Forbidden
                viewer.get("/events").bodyAsText() shouldNotContain "href=\"/admin\""
            }
            database.clubs().none { it.name == "Restricted club" } shouldBe true
        }
    }

    "an administrator manages clubs and gives a new organizer a club for new activities" {
        testApplication {
            val database = configureTestSite(administrator = InitialAdministrator("site-admin", "AdminSetup26!"))
            val admin = browser()
            admin.login("site-admin", password = "AdminSetup26!").location shouldBe "/admin"
            admin.get("/admin").bodyAsText().let {
                it shouldContain "<h1>Administration</h1>"
                it shouldContain "href=\"/admin\" aria-current=\"page\""
                it shouldContain "href=\"/admin/users\""
                it shouldContain "href=\"/admin/clubs\""
            }
            admin.form("/admin/clubs/new", "name" to "Blocked club").status shouldBe HttpStatusCode.Forbidden
            database.clubs().none { it.name == "Blocked club" } shouldBe true

            val clubToken = admin.adminToken("/admin/clubs/new")
            admin.form("/admin/clubs/new", clubToken, "name" to " photography ").location shouldBe "/admin/clubs?notice=created"
            val club = database.clubs().single { it.name == "photography" }
            admin.form("/admin/clubs/${club.id}/edit", clubToken, "name" to "Photography Society").location shouldBe "/admin/clubs?notice=updated"
            admin.get("/admin/clubs").bodyAsText() shouldContain "Photography Society"
            admin.form("/admin/clubs/new", clubToken, "name" to "Photography Society").status shouldBe HttpStatusCode.BadRequest

            val userToken = admin.adminToken("/admin/users/new")
            val name = "name" to "Alex Chen"
            val account = "account" to "photo-organizer"
            val password = "password" to "PhotoOrganizer26!"
            val invalid = admin.form("/admin/users/new", userToken, account, name, password, "role" to "ORGANIZER", "club" to "99999")
            invalid.status shouldBe HttpStatusCode.BadRequest
            invalid.bodyAsText().let {
                it shouldContain "photo-organizer"
                it shouldNotContain password.second
            }
            admin.form("/admin/users/new", userToken, account, name, password, "role" to "STUDENT", "club" to club.id.toString())
                .location shouldBe "/admin/users?notice=created"
            database.user("photo-organizer")?.clubId shouldBe null
            admin.form("/admin/users/new", userToken, account, name, password, "role" to "STUDENT")
                .status shouldBe HttpStatusCode.BadRequest
            admin.form("/admin/users/photo-organizer/edit", userToken, name, "role" to "INVALID")
                .status shouldBe HttpStatusCode.BadRequest
            admin.get("/admin/users/site-admin/edit").status shouldBe HttpStatusCode.NotFound
            admin.form("/admin/users/photo-organizer/edit", userToken, name, "role" to "ORGANIZER", "club" to club.id.toString())
                .location shouldBe "/admin/users?notice=updated"
            admin.get("/admin/users").bodyAsText().let {
                it shouldContain "Photography Society"
                it shouldContain "photo-organizer"
                it shouldNotContain password.second
            }

            val organizer = browser()
            organizer.login("photo-organizer", password = password.second).location shouldBe "/organizer"
            val submission = organizer.form("/organizer/events/new", *activity(title = "Photography walk"))
            submission.status shouldBe HttpStatusCode.Found
            val eventId = submission.location.substringBefore('?').substringAfterLast('/').toInt()
            database.pendingEvent(eventId)?.clubName shouldBe "Photography Society"

            val teacher = browser()
            teacher.login("teacher")
            teacher.form("/review/$eventId", "decision" to "approve").location shouldBe "/review?notice=approved"
            val student = browser()
            student.login("20260001")
            student.form("/events/$eventId/register", "eligible" to "yes").location shouldBe "/registrations?notice=registered"
        }
    }

    "the account form grants all four roles while protecting the signed-in administrator" {
        testApplication {
            val database = configureTestSite(administrator = InitialAdministrator("site-admin", "AdminSetup26!"))
            val admin = browser()
            admin.login("site-admin", password = "AdminSetup26!")
            val form = admin.get("/admin/users/new").bodyAsText()
            for (label in listOf("Student", "Teacher", "Organiser", "Administrator")) {
                form shouldContain ">$label</option>"
            }
            form shouldContain "Club to represent"
            form shouldNotContain "Required for organizers"
            val token = adminField(form, "csrf")

            val newAccount = arrayOf("account" to "second-admin", "name" to "Second Admin", "password" to "AdminSetup26!")
            admin.form("/admin/users/new", token, *newAccount, "role" to "ADMINISTRATOR")
                .location shouldBe "/admin/users?notice=created"
            val secondAdmin = browser()
            secondAdmin.login("second-admin", password = "AdminSetup26!").location shouldBe "/admin"
            admin.form("/admin/users/site-admin/edit", token, "name" to "First Admin", "role" to "STUDENT")
                .status shouldBe HttpStatusCode.NotFound

            val approver = browser()
            approver.login("teacher").location shouldBe "/review"
            admin.form("/admin/users/teacher/edit", token, "name" to "Liu Min", "role" to "ADMINISTRATOR")
                .location shouldBe "/admin/users?notice=updated"
            val approverToken = approver.adminToken("/admin/clubs/new")
            approver.form("/admin/clubs/new", approverToken, "name" to "Film Club")
                .location shouldBe "/admin/clubs?notice=created"

            val secondToken = secondAdmin.adminToken("/admin/users/new")
            secondAdmin.form("/admin/users/teacher/edit", secondToken, "name" to "Liu Min", "role" to "TEACHER")
                .location shouldBe "/admin/users?notice=updated"
            approver.form("/admin/clubs/new", approverToken, "name" to "Unavailable Club").status shouldBe HttpStatusCode.Forbidden
            database.user("teacher")?.role shouldBe Role.TEACHER

            val deletePath = "/admin/users/second-admin/delete"
            val confirmation = admin.get(deletePath).bodyAsText()
            admin.form(deletePath, token, adminField(confirmation, "accountVersion")).location shouldBe "/admin/users?notice=deleted"
            database.user("second-admin") shouldBe null
            database.user("site-admin")?.role shouldBe Role.ADMINISTRATOR
        }
    }

    "an organizer can post a club announcement and students can read it" {
        testApplication {
            configureTestSite()
            val organizer = browser()
            val student = browser()
            organizer.login("organizer")
            student.login("20260001")
            student.get("/organizer/announcements/new").status shouldBe HttpStatusCode.Forbidden
            organizer.get("/organizer/announcements/new").bodyAsText() shouldContain "Post an announcement"
            organizer.form("/organizer/announcements/new", "title" to "Term recruitment", "body" to "Join us on Thursday.")
                .location shouldBe "/announcements?saved=yes"
            student.get("/announcements").bodyAsText().let {
                it shouldContain "Term recruitment"
                it shouldContain "Join us on Thursday."
            }
        }
    }
})

class AdminDeletionTest : FreeSpec({
    "deleting a student removes their records and invalidates their previous sign-in" {
        testApplication {
            val database = configureTestSite(administrator = InitialAdministrator("site-admin", "AdminSetup26!"))
            val admin = browser()
            admin.login("site-admin", password = "AdminSetup26!")
            val originalStudent = browser()
            originalStudent.login("20260001")
            val event = database.publishedEvents(EventSearch("Guitar practice")).single()
            database.register("20260001", event.id, true)
            database.register("20260002", event.id, true)
            database.editEvent("organizer", event.id, event.details.copy(venue = "Room 207"))
            database.messages("20260001").size shouldBe 1

            val path = "/admin/users/20260001/delete"
            originalStudent.get(path).status shouldBe HttpStatusCode.Forbidden
            val page = admin.get(path)
            page.status shouldBe HttpStatusCode.OK
            val html = page.bodyAsText()
            html shouldContain "Delete account"
            val token = adminField(html, "csrf")
            val version = adminField(html, "accountVersion")
            originalStudent.form(path, token, version).status shouldBe HttpStatusCode.Forbidden
            admin.form(path, version).status shouldBe HttpStatusCode.Forbidden
            database.user("20260001")?.id shouldBe "20260001"
            admin.form(path, token, version).location shouldBe "/admin/users?notice=deleted"
            database.user("20260001") shouldBe null
            database.registrations("20260001").size shouldBe 0
            database.messages("20260001").size shouldBe 0
            database.registrations("20260002").single().event.id shouldBe event.id
            database.messages("20260002").size shouldBe 1
            database.publishedEvent(event.id)?.registered shouldBe 1

            database.createAccount(User("20260001", "New student", Role.STUDENT, null), "CampusDemo26!")
            originalStudent.get("/registrations").location shouldBe "/login"
            admin.form(path, token, version).status shouldBe HttpStatusCode.Conflict
            database.user("20260001")?.name shouldBe "New student"
        }
    }

    "deleting an organizer deletes their activities and dependents while keeping their club" {
        testApplication {
            val database = configureTestSite(administrator = InitialAdministrator("site-admin", "AdminSetup26!"))
            val admin = browser()
            admin.login("site-admin", password = "AdminSetup26!")
            val organizer = database.user("organizer")!!
            val guitar = database.publishedEvents(EventSearch("Guitar practice")).single()
            val chess = database.publishedEvents(EventSearch("Chess night")).single()
            database.register("20260001", guitar.id, true)
            database.register("20260001", chess.id, true)
            database.editEvent(organizer.id, guitar.id, guitar.details.copy(venue = "Room 207"))
            database.editEvent("chess", chess.id, chess.details.copy(venue = "Room 208"))
            val pending = database.createEvent(organizer, EventFields.from(guitar.details).details())
            database.announcements().size shouldBe 1
            database.messages("20260001").size shouldBe 2

            val path = "/admin/users/organizer/delete"
            val html = admin.get(path).bodyAsText()
            val token = adminField(html, "csrf")
            admin.form("/admin/users/site-admin/delete", token).status shouldBe HttpStatusCode.NotFound
            admin.form(path, token, adminField(html, "accountVersion")).location shouldBe "/admin/users?notice=deleted"
            database.user(organizer.id) shouldBe null
            database.club(organizer.clubId!!)?.name shouldBe "Guitar Society"
            database.publishedEvent(guitar.id) shouldBe null
            database.pendingEvent(pending) shouldBe null
            database.announcements().size shouldBe 0
            database.registrations("20260001").single().event.id shouldBe chess.id
            database.messages("20260001").single().eventTitle shouldBe chess.title
        }
    }

    "deleting a club deletes its content and clears its organizers' club assignment" {
        testApplication {
            val database = configureTestSite(administrator = InitialAdministrator("site-admin", "AdminSetup26!"))
            val admin = browser()
            admin.login("site-admin", password = "AdminSetup26!")
            val organizer = database.user("organizer")!!
            val guitar = database.publishedEvents(EventSearch("Guitar practice")).single()
            val chess = database.publishedEvents(EventSearch("Chess night")).single()
            database.postAnnouncement(database.user("chess")!!, "Chess update", "Chess remains open.")
            database.register("20260001", guitar.id, true)
            database.register("20260001", chess.id, true)
            database.editEvent(organizer.id, guitar.id, guitar.details.copy(venue = "Room 207"))
            database.messages("20260001").size shouldBe 1

            val path = "/admin/clubs/${organizer.clubId}/delete"
            val page = admin.get(path)
            page.status shouldBe HttpStatusCode.OK
            val html = page.bodyAsText()
            html shouldContain "Delete club"
            val token = adminField(html, "csrf")
            val teacher = browser()
            teacher.login("teacher")
            teacher.form(path, token).status shouldBe HttpStatusCode.Forbidden
            admin.form(path, token).location shouldBe "/admin/clubs?notice=deleted"
            admin.form(path, token).status shouldBe HttpStatusCode.NotFound
            database.club(organizer.clubId!!) shouldBe null
            database.user(organizer.id)?.role shouldBe Role.ORGANIZER
            database.user(organizer.id)?.clubId shouldBe null
            database.login(organizer.id, "CampusDemo26!") shouldBe true
            database.publishedEvent(guitar.id) shouldBe null
            database.announcements().single().title shouldBe "Chess update"
            database.registrations("20260001").single().event.id shouldBe chess.id
            database.messages("20260001").size shouldBe 0
        }
    }
})

private fun ApplicationTestBuilder.configureTestSite(
    clock: TestClock = TestClock(), administrator: InitialAdministrator? = null
): ClubDatabase {
    environment { config = MapApplicationConfig() }
    val database = ClubDatabase("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", clock)
    application { configureClubSite(database, "http://localhost:8080", administrator) }
    return database
}

private fun ApplicationTestBuilder.browser() = createClient {
    followRedirects = false
    install(HttpCookies)
}

private val HttpResponse.location get() = headers[HttpHeaders.Location].orEmpty()

private suspend fun HttpClient.login(account: String, next: String? = null, password: String = "CampusDemo26!"): HttpResponse {
    val path = if (next == null) "/login" else "/login?next=$next"
    return form(path, "account" to account, "password" to password)
}

private suspend fun HttpClient.adminToken(path: String): Pair<String, String> {
    val page = get(path)
    page.status shouldBe HttpStatusCode.OK
    return adminField(page.bodyAsText(), "csrf")
}

private fun adminField(html: String, name: String): Pair<String, String> =
    name to Regex("""name="$name" value="([^"]+)"""").find(html)!!.groupValues[1]

private suspend fun HttpClient.form(path: String, vararg fields: Pair<String, String>) =
    submitForm(path, parameters { fields.forEach { (name, value) -> append(name, value) } })

private fun activity(
    title: String = "Workshop for new players", venue: String = "Room 204", deadline: String = "2026-11-24T17:00"
) = arrayOf(
    "title" to title, "description" to "Learn three chords.", "category" to "Music",
    "venue" to venue, "requirements" to "Open to all", "capacity" to "8",
    "start" to "2026-11-24T18:00", "deadline" to deadline
)

internal class TestClock(private var time: Instant = Instant.parse("2026-11-22T09:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("Asia/Shanghai")
    override fun withZone(zone: ZoneId): Clock = fixed(time, zone)
    override fun instant(): Instant = time

    fun localTime(): java.time.LocalDateTime = java.time.LocalDateTime.now(this)
    fun advanceHours(hours: Long) { time = time.plusSeconds(hours * 3600) }
}
