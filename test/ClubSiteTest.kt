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
            student.get("/events/1").location shouldBe "/login?next=/events/1"
            student.form("/login?next=/events/1", "account" to "20260001", "password" to "wrong").apply {
                status shouldBe HttpStatusCode.Unauthorized
                bodyAsText() shouldContain "Account ID or password is incorrect."
            }
            student.login("20260001", "/events/1").location shouldBe "/events/1"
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
            MultiFormatReader().decode(symbol).text shouldBe "http://localhost:8080/events/$id"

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
            secondStudent.get("/registrations").bodyAsText().let {
                it shouldContain "The organizer cancelled this event."
                it shouldContain "Event cancelled"
                it shouldNotContain "Upcoming reminders"
            }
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

private fun ApplicationTestBuilder.configureTestSite(clock: TestClock = TestClock()): ClubDatabase {
    environment { config = MapApplicationConfig() }
    val database = ClubDatabase("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", clock)
    application { configureClubSite(database, "http://localhost:8080") }
    return database
}

private fun ApplicationTestBuilder.browser() = createClient {
    followRedirects = false
    install(HttpCookies)
}

private val HttpResponse.location get() = headers[HttpHeaders.Location].orEmpty()

private suspend fun HttpClient.login(account: String, next: String? = null): HttpResponse {
    val path = if (next == null) "/login" else "/login?next=$next"
    return form(path, "account" to account, "password" to "CampusDemo26!")
}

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
