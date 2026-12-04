import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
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
})

private fun testActivity(clock: TestClock) = EventDetails(
    "One seat", "A session for new members", "Music", "Room 206", "Open to all",
    1, clock.localTime().plusHours(2), clock.localTime().plusHours(1)
)
