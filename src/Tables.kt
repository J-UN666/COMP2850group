import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.javatime.datetime

object Clubs : IntIdTable("clubs") {
    val name = varchar("name", 100).uniqueIndex()
    // An empty value marks a record that has not had its original cover assigned yet.
    val coverImage = varchar("cover_image", 40).nullable().default("")
}

object Users : Table("users") {
    val accountId = varchar("account_id", 32)
    val name = varchar("name", 100)
    val passwordHash = varchar("password_hash", 255)
    val role = enumerationByName<Role>("role", 16)
    val club = optReference("club_id", Clubs)
    override val primaryKey = PrimaryKey(accountId)
}

object Events : IntIdTable("events") {
    val club = reference("club_id", Clubs)
    val organizer = reference("organizer_id", Users.accountId)
    val title = varchar("title", 120)
    val description = text("description")
    val category = varchar("category", 32)
    val venue = varchar("venue", 150)
    val requirements = varchar("requirements", 500)
    val capacity = integer("capacity")
    val startsAt = datetime("starts_at")
    val deadline = datetime("deadline")
    val status = enumerationByName<EventStatus>("status", 16)
    val submittedAt = datetime("submitted_at")
    val reviewReason = varchar("review_reason", 500).nullable()
}

object Registrations : Table("registrations") {
    val event = reference("event_id", Events)
    val student = reference("student_id", Users.accountId)
    val active = bool("active").default(true)
    val reminderMinutes = integer("reminder_minutes").nullable()

    // Keep one record per student and event, even after a withdrawal.
    override val primaryKey = PrimaryKey(event, student)
}

object Announcements : IntIdTable("announcements") {
    val club = reference("club_id", Clubs)
    val organizer = reference("organizer_id", Users.accountId)
    val title = varchar("title", 120)
    val body = text("body")
    val postedAt = datetime("posted_at")
}

object Messages : IntIdTable("messages") {
    val event = reference("event_id", Events)
    val student = reference("student_id", Users.accountId)
    val message = varchar("message", 300)
    val sentAt = datetime("sent_at")
}
