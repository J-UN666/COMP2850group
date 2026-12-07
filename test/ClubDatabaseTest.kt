import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClubDatabaseTest : FreeSpec({
    "simultaneous requests cannot both claim the last place" {
        val clock = TestClock()
        val store = ClubDatabase("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", clock)
        store.initialize()
        val event = store.createEvent(store.user("organizer")!!, testActivity(clock))
        store.reviewEvent(event, approved = true, reason = "")

        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val results = listOf("20260001", "20260002").map { student ->
            CompletableFuture.supplyAsync {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                runCatching { store.register(student, event, true) }
            }
        }
        val bothReady = ready.await(5, TimeUnit.SECONDS)
        start.countDown()
        bothReady shouldBe true
        val outcomes = results.map { it.get(10, TimeUnit.SECONDS) }
        outcomes.count { it.isSuccess } shouldBe 1
        outcomes.single { it.isFailure }.exceptionOrNull()?.message shouldBe "This event is full."
        store.publishedEvent(event)?.registered shouldBe 1
    }

    "reopening a file database preserves registrations and does not duplicate demo data" {
        val directory = Files.createTempDirectory("club-db-test-")
        try {
            val url = "jdbc:h2:${directory.resolve("test")}"
            val clock = TestClock()
            val store = ClubDatabase(url, clock)
            store.initialize()
            val event = store.createEvent(store.user("organizer")!!, testActivity(clock))
            store.reviewEvent(event, approved = true, reason = "")
            store.register("20260001", event, true)
            store.setReminder("20260001", event, 60)

            val reopened = ClubDatabase(url, clock)
            reopened.initialize()
            reopened.clubs().size shouldBe 3
            reopened.publishedEvent(event)?.placesLeft shouldBe 0
            reopened.registrations("20260001").single().reminderMinutes shouldBe 60
            reopened.login("20260001", "CampusDemo26!") shouldBe true
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    "the first administrator can be provisioned after the demo accounts already exist" {
        val store = ClubDatabase("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", TestClock())
        store.initialize()
        store.user("site-admin") shouldBe null

        store.initialize(InitialAdministrator("site-admin", "LocalAdmin26!"))
        store.user("site-admin")?.role shouldBe Role.ADMINISTRATOR
        store.login("site-admin", "LocalAdmin26!") shouldBe true
        store.user("organizer")?.role shouldBe Role.ORGANIZER

        store.initialize(InitialAdministrator("site-admin", "ChangedAdmin26!"))
        store.initialize(InitialAdministrator("other-admin", "LocalAdmin26!"))
        store.login("site-admin", "LocalAdmin26!") shouldBe true
        store.login("site-admin", "ChangedAdmin26!") shouldBe false
        store.user("other-admin") shouldBe null
    }

    "an upgraded club keeps its original activity cover after a rename" {
        val url = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"
        val store = ClubDatabase(url, TestClock())
        store.initialize()
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { it.execute("ALTER TABLE clubs DROP COLUMN IF EXISTS cover_image") }
        }

        val reopened = ClubDatabase(url, TestClock())
        reopened.initialize()
        val chess = reopened.clubs().single { it.name == "Chess Club" }
        reopened.saveClub(chess.id, "Chess Society")
        reopened.saveClub(null, "Chess Club")
        reopened.initialize()

        val originalEvent = reopened.publishedEvents(EventSearch("Chess night")).single()
        originalEvent.clubName shouldBe "Chess Society"
        originalEvent.coverImage shouldBe "chess-cover.jpg"

        val newClub = reopened.clubs().single { it.name == "Chess Club" }
        val organizer = reopened.user("chess")!!.copy(clubId = newClub.id)
        val newEvent = reopened.createEvent(organizer, testActivity(TestClock()))
        reopened.reviewEvent(newEvent, approved = true, reason = "")
        reopened.publishedEvent(newEvent)?.coverImage shouldBe null
    }

    "an in-flight write cannot act on a replacement account with the same ID" {
        val store = ClubDatabase("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", TestClock())
        store.initialize()
        val student = store.authenticate("20260001", "CampusDemo26!")!!
        val event = store.publishedEvents(EventSearch("Guitar practice")).single()
        store.deleteAccount(student.user.id, student.version) shouldBe true
        store.createAccount(student.user.copy(name = "New student"), "CampusDemo26!")

        shouldThrow<AccountChanged> {
            store.writeAs(student.user.id, student.version, Role.STUDENT) { store.register(it.id, event.id, true) }
        }
        store.publishedEvent(event.id)?.registered shouldBe 0

        val replacement = store.authenticate(student.user.id, "CampusDemo26!")!!
        shouldThrow<FormProblem> {
            store.writeAs(replacement.user.id, replacement.version, Role.STUDENT) {
                store.register(it.id, event.id, true)
                throw FormProblem("The request failed after writing.")
            }
        }
        store.publishedEvent(event.id)?.registered shouldBe 0
        store.writeAs(replacement.user.id, replacement.version, Role.STUDENT) { store.register(it.id, event.id, true) }
        store.publishedEvent(event.id)?.registered shouldBe 1
    }
})

private fun testActivity(clock: TestClock) = EventDetails(
    "One seat", "A session for new members", "Music", "Room 206", "Open to all",
    1, clock.localTime().plusHours(2), clock.localTime().plusHours(1)
)
