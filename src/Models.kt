import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class Role(val label: String) {
    STUDENT("Student"), ORGANIZER("Organizer"), TEACHER("Teacher"), ADMINISTRATOR("Administrator")
}

enum class EventStatus(val label: String) {
    PENDING("Pending review"),
    APPROVED("Published"),
    REJECTED("Rejected"),
    CANCELLED("Cancelled")
}

data class Club(val id: Int, val name: String)

data class User(val id: String, val name: String, val role: Role, val clubId: Int?)

internal data class AccountSnapshot(val user: User, val version: String)

internal class AccountChanged : IllegalStateException()

class InitialAdministrator(val account: String, val password: String)

data class AccountSummary(val user: User, val clubName: String?) {
    val editable get() = user.role != Role.ADMINISTRATOR
}

data class EventDetails(
    val title: String,
    val description: String,
    val category: String,
    val venue: String,
    val requirements: String,
    val capacity: Int,
    val startsAt: LocalDateTime,
    val deadline: LocalDateTime
)

data class ClubEvent(
    val id: Int,
    val details: EventDetails,
    val clubName: String,
    val status: EventStatus,
    val reviewReason: String?,
    val submittedAt: LocalDateTime,
    val registered: Int,
    val coverImage: String? = null
) {
    val title get() = details.title
    val placesLeft get() = details.capacity - registered
    val startLabel get() = details.startsAt.display()
    val deadlineLabel get() = details.deadline.display()
    val submittedLabel get() = submittedAt.display()
}

data class EventSearch(
    val keyword: String = "",
    val clubId: Int? = null,
    val category: String = "",
    val date: LocalDate? = null
)

data class Registration(val event: ClubEvent, val active: Boolean, val reminderMinutes: Int?) {
    val statusLabel get() = when {
        !active -> "Withdrawn"
        event.status == EventStatus.CANCELLED -> "Event cancelled"
        else -> "Registered"
    }

    val reminderLabel get() = REMINDER_OPTIONS[reminderMinutes] ?: "Off"
    val reminderTimeLabel get() = reminderMinutes?.let {
        event.details.startsAt.minusMinutes(it.toLong()).display()
    }
}

data class Announcement(
    val title: String, val body: String, val clubName: String, val postedAt: LocalDateTime
) {
    val dateLabel get() = postedAt.display()
}

data class StudentMessage(
    val eventTitle: String, val message: String, val sentAt: LocalDateTime
) {
    val dateLabel get() = sentAt.display()
}

val REMINDER_OPTIONS = linkedMapOf(60 to "1 hour", 180 to "3 hours", 1440 to "1 day")
val CATEGORIES = listOf("Arts", "Board games", "Music", "Sports", "Technology", "Volunteering", "Other")

private val displayFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH)

fun LocalDateTime.display(): String = format(displayFormat)

class FormProblem(message: String, val field: String? = null) : IllegalArgumentException(message)
