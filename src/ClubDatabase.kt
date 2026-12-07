import com.password4j.Password
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.HexFormat

class ClubDatabase(url: String, private val clock: Clock = Clock.system(ZoneId.of("Asia/Shanghai"))) {
    private val db = Database.connect(url, driver = "org.h2.Driver")

    fun now(): LocalDateTime = LocalDateTime.now(clock)

    fun initialize(administrator: InitialAdministrator? = null) = transaction(db) {
        SchemaUtils.create(Clubs, Users, Events, Registrations, Announcements, Messages)
        SchemaUtils.addMissingColumnsStatements(Clubs, withLogs = false).forEach { exec(it) }
        if (Users.selectAll().empty()) seedDemoData()
        initializeClubCovers()
        if (administrator != null && Users.selectAll().where { Users.role eq Role.ADMINISTRATOR }.empty()) {
            validateAccount(administrator.account, administrator.password)
            check(findUser(administrator.account) == null) { "The configured administrator account ID is already in use." }
            insertUser(User(administrator.account, "Administrator", Role.ADMINISTRATOR, null), administrator.password)
        }
    }

    fun user(id: String): User? = transaction(db) { findUser(id)?.toUser() }

    fun login(id: String, password: String): Boolean = authenticate(id, password) != null

    internal fun authenticate(id: String, password: String): AccountSnapshot? {
        val row = transaction(db) { findUser(id) } ?: return null
        if (!Password.check(password, row[Users.passwordHash]).withScrypt()) return null
        return AccountSnapshot(row.toUser(), row.accountVersion())
    }

    internal fun sessionUser(id: String, version: String): User? = transaction(db) {
        findUser(id)?.takeIf { it.accountVersion() == version }?.toUser()
    }

    internal fun <T> writeAs(id: String, version: String, role: Role, action: (User) -> T): T = transaction(db) {
        // Hold the actor's row until the write commits so deletion cannot replace it mid-request.
        val row = lockAccount(id)
        if (row == null || row[Users.role] != role || row.accountVersion() != version) throw AccountChanged()
        action(row.toUser())
    }

    internal fun managedAccountSnapshot(id: String): AccountSnapshot? = transaction(db) {
        findUser(id)?.takeIf { it[Users.role] != Role.ADMINISTRATOR }?.let {
            AccountSnapshot(it.toUser(), it.accountVersion())
        }
    }

    fun clubs(): List<Club> = transaction(db) {
        Clubs.selectAll().orderBy(Clubs.name).map { Club(it[Clubs.id].value, it[Clubs.name]) }
    }

    fun club(id: Int): Club? = transaction(db) {
        Clubs.selectAll().where { Clubs.id eq id }.singleOrNull()?.let { Club(id, it[Clubs.name]) }
    }

    fun accounts(): List<AccountSummary> = transaction(db) {
        (Users leftJoin Clubs).selectAll().orderBy(Users.accountId).map {
            AccountSummary(it.toUser(), it.getOrNull(Clubs.name))
        }
    }

    fun createAccount(account: User, password: String) {
        validateAccount(account.id, password)
        try {
            transaction(db) { insertUser(validateManagedAccount(account), password) }
        } catch (error: SQLException) {
            if (error.sqlState != "23505") throw error
            throw FormProblem("That account ID is already in use.", "account")
        }
    }

    fun updateAccount(account: User) = transaction(db) {
        if (lockManagedAccount(account.id) == null) throw FormProblem("Account not found.")
        val updated = validateManagedAccount(account)
        Users.update({ Users.accountId eq account.id }) {
            it[name] = updated.name
            it[role] = updated.role
            it[club] = updated.clubId
        }
    }

    fun deleteAccount(id: String, version: String): Boolean = transaction(db) {
        val account = lockManagedAccount(id) ?: return@transaction false
        if (account.accountVersion() != version) throw FormProblem("This account changed. Review the confirmation again.")

        deleteEvents(Events.select(Events.id).where { Events.organizer eq id })
        Registrations.deleteWhere { student eq id }
        Messages.deleteWhere { student eq id }
        Announcements.deleteWhere { organizer eq id }
        Users.deleteWhere { accountId eq id }
        true
    }

    fun saveClub(id: Int?, name: String) {
        if (name.length !in 1..100) throw FormProblem("Enter a club name (up to 100 characters).", "name")
        try {
            transaction(db) {
                if (id == null) {
                    Clubs.insert {
                        it[Clubs.name] = name
                        it[coverImage] = null
                    }
                } else {
                    val changed = Clubs.update({ Clubs.id eq id }) { it[Clubs.name] = name }
                    if (changed == 0) throw FormProblem("Club not found.")
                }
            }
        } catch (error: SQLException) {
            if (error.sqlState != "23505") throw error
            throw FormProblem("A club with that name already exists.", "name")
        }
    }

    fun deleteClub(id: Int): Boolean = transaction(db) {
        val club = Clubs.select(Clubs.id).where { Clubs.id eq id }.forUpdate().singleOrNull()
            ?: return@transaction false
        val clubId = club[Clubs.id]
        deleteEvents(Events.select(Events.id).where { Events.club eq clubId })
        Announcements.deleteWhere { Announcements.club eq clubId }
        Users.update({ Users.club eq clubId }) { it[Users.club] = null }
        Clubs.deleteWhere { Clubs.id eq clubId }
        true
    }

    fun publishedEvents(search: EventSearch): List<ClubEvent> = transaction(db) {
        (Events innerJoin Clubs).selectAll()
            .where { Events.status eq EventStatus.APPROVED }
            .orderBy(Events.startsAt)
            .filter { row ->
                val matchesKeyword = search.keyword.isBlank() ||
                    listOf(row[Events.title], row[Events.description], row[Events.category]).any {
                        it.contains(search.keyword, ignoreCase = true)
                    }
                matchesKeyword &&
                    (search.clubId == null || row[Events.club].value == search.clubId) &&
                    (search.category.isBlank() || row[Events.category] == search.category) &&
                    (search.date == null || row[Events.startsAt].toLocalDate() == search.date)
            }.map { it.toEvent() }
    }

    fun publishedEvent(id: Int): ClubEvent? = transaction(db) {
        (Events innerJoin Clubs).selectAll()
            .where { (Events.id eq id) and (Events.status eq EventStatus.APPROVED) }
            .singleOrNull()?.toEvent()
    }

    fun organizerEvents(organizerId: String): List<ClubEvent> = transaction(db) {
        (Events innerJoin Clubs).selectAll().where { Events.organizer eq organizerId }
            .orderBy(Events.submittedAt, SortOrder.DESC).map { it.toEvent() }
    }

    fun organizerEvent(organizerId: String, eventId: Int): ClubEvent? = transaction(db) {
        (Events innerJoin Clubs).selectAll()
            .where { (Events.id eq eventId) and (Events.organizer eq organizerId) }
            .singleOrNull()?.toEvent()
    }

    fun participants(organizerId: String, eventId: Int): List<User> = transaction(db) {
        val event = Events.selectAll().where { Events.id eq eventId }.singleOrNull()
        if (event == null || event[Events.organizer] != organizerId) return@transaction emptyList()
        (Registrations innerJoin Users).selectAll()
            .where { (Registrations.event eq eventId) and (Registrations.active eq true) }
            .orderBy(Users.name).map { it.toUser() }
    }

    fun pendingEvents(): List<ClubEvent> = transaction(db) {
        (Events innerJoin Clubs).selectAll().where { Events.status eq EventStatus.PENDING }
            .orderBy(Events.submittedAt, SortOrder.ASC).map { it.toEvent() }
    }

    fun pendingEvent(id: Int): ClubEvent? = transaction(db) {
        (Events innerJoin Clubs).selectAll()
            .where { (Events.id eq id) and (Events.status eq EventStatus.PENDING) }
            .singleOrNull()?.toEvent()
    }

    fun createEvent(organizer: User, details: EventDetails): Int = transaction(db) {
        val clubId = organizer.clubId ?: throw FormProblem("This account has no club.")
        validateEvent(details)
        insertEvent(organizer.id, clubId, details, EventStatus.PENDING)
    }

    fun reviewEvent(eventId: Int, approved: Boolean, reason: String) = transaction(db) {
        val event = lockEvent(eventId)
        if (event[Events.status] != EventStatus.PENDING) throw FormProblem("This event has already been reviewed.")
        if (approved) validateEvent(event.eventDetails())
        if (!approved && reason.length !in 1..500) throw FormProblem("Enter a reason for rejection (up to 500 characters).")

        Events.update({ Events.id eq eventId }) {
            it[status] = if (approved) EventStatus.APPROVED else EventStatus.REJECTED
            it[reviewReason] = if (approved) null else reason
        }
    }

    // Editing a rejected event submits it again. Editing a published event updates its existing link.
    fun editEvent(organizerId: String, eventId: Int, details: EventDetails) = transaction(db) {
        val current = ownedEvent(organizerId, eventId)
        val status = current[Events.status]
        if (status == EventStatus.CANCELLED) throw FormProblem("A cancelled event cannot be edited.")
        val old = current.eventDetails()
        validateEvent(details, if (status == EventStatus.APPROVED) old.deadline else null)
        if (details.capacity < activeCount(eventId)) {
            throw FormProblem("Capacity cannot be less than the number already registered.", "capacity")
        }
        Events.update({ Events.id eq eventId }) { row ->
            row[title] = details.title
            row[description] = details.description
            row[category] = details.category
            row[venue] = details.venue
            row[requirements] = details.requirements
            row[capacity] = details.capacity
            row[startsAt] = details.startsAt
            row[deadline] = details.deadline
            if (status == EventStatus.REJECTED) {
                row[Events.status] = EventStatus.PENDING
                row[submittedAt] = now()
                row[reviewReason] = null
            }
        }
        if (status == EventStatus.APPROVED && details != old) {
            informParticipants(eventId, "The organizer updated this event. Check the latest time, venue and registration details.")
        }
    }

    fun cancelEvent(organizerId: String, eventId: Int) = transaction(db) {
        val current = ownedEvent(organizerId, eventId)
        if (current[Events.status] == EventStatus.CANCELLED) throw FormProblem("This event is already cancelled.")
        Events.update({ Events.id eq eventId }) { it[status] = EventStatus.CANCELLED }
        informParticipants(eventId, "The organizer cancelled this event.")
    }

    fun isRegistered(studentId: String, eventId: Int): Boolean = transaction(db) {
        registration(studentId, eventId)?.get(Registrations.active) ?: false
    }

    // Lock the activity before reading its capacity so two requests cannot claim the last place.
    fun register(studentId: String, eventId: Int, meetsRequirements: Boolean) = transaction(db) {
        val event = lockEvent(eventId)
        if (event[Events.status] != EventStatus.APPROVED) throw FormProblem("This event is not open for registration.")
        val earlier = registration(studentId, eventId)
        if (earlier?.get(Registrations.active) == true) throw FormProblem("You are already registered.")
        if (!now().isBefore(event[Events.deadline])) throw FormProblem("Registration has closed.")
        if (activeCount(eventId) >= event[Events.capacity]) throw FormProblem("This event is full.")
        if (!meetsRequirements) throw FormProblem("Confirm that you meet the participant requirements.")
        if (earlier == null) {
            Registrations.insert {
                it[student] = studentId
                it[Registrations.event] = event[Events.id]
            }
        } else {
            Registrations.update({ (Registrations.student eq studentId) and (Registrations.event eq eventId) }) {
                it[active] = true
            }
        }
    }

    fun withdraw(studentId: String, eventId: Int) = transaction(db) {
        val event = lockEvent(eventId)
        if (event[Events.status] != EventStatus.APPROVED || !now().isBefore(event[Events.deadline])) {
            throw FormProblem("This registration can no longer be withdrawn.")
        }
        if (registration(studentId, eventId)?.get(Registrations.active) != true) {
            throw FormProblem("You do not have an active registration for this event.")
        }
        Registrations.update({ (Registrations.student eq studentId) and (Registrations.event eq eventId) }) {
            it[active] = false
            it[reminderMinutes] = null
        }
    }

    fun setReminder(studentId: String, eventId: Int, minutes: Int?) = transaction(db) {
        val event = lockEvent(eventId)
        if (event[Events.status] != EventStatus.APPROVED || !now().isBefore(event[Events.startsAt]) ||
            registration(studentId, eventId)?.get(Registrations.active) != true
        ) {
            throw FormProblem("A reminder requires an active registration for an upcoming event.")
        }
        if (minutes != null && minutes !in REMINDER_OPTIONS) throw FormProblem("Choose a reminder from the list.")
        Registrations.update({ (Registrations.student eq studentId) and (Registrations.event eq eventId) }) {
            it[reminderMinutes] = minutes
        }
    }

    fun registrations(studentId: String): List<Registration> = transaction(db) {
        ((Registrations innerJoin Events) innerJoin Clubs).selectAll()
            .where { Registrations.student eq studentId }
            .orderBy(Events.startsAt).map {
                Registration(it.toEvent(), it[Registrations.active], it[Registrations.reminderMinutes])
            }
    }

    // The time window is calculated when a student opens a page, with no background scheduler.
    fun dueReminders(studentId: String): List<Registration> {
        val time = now()
        return registrations(studentId).filter {
            val minutes = it.reminderMinutes
            val start = it.event.details.startsAt
            it.active && it.event.status == EventStatus.APPROVED && minutes != null &&
                time.isBefore(start) && !time.isBefore(start.minusMinutes(minutes.toLong()))
        }
    }

    fun messages(studentId: String): List<StudentMessage> = transaction(db) {
        (Messages innerJoin Events).selectAll().where { Messages.student eq studentId }
            .orderBy(Messages.sentAt, SortOrder.DESC).map {
                StudentMessage(it[Events.title], it[Messages.message], it[Messages.sentAt])
            }
    }

    fun announcements(): List<Announcement> = transaction(db) {
        (Announcements innerJoin Clubs).selectAll().orderBy(Announcements.postedAt, SortOrder.DESC).map {
            Announcement(it[Announcements.title], it[Announcements.body], it[Clubs.name], it[Announcements.postedAt])
        }
    }

    fun postAnnouncement(organizer: User, title: String, body: String) = transaction(db) {
        val clubId = organizer.clubId ?: throw FormProblem("This account has no club.")
        if (title.length !in 1..120 || body.length !in 1..3000) {
            throw FormProblem("Enter a title (up to 120 characters) and announcement text (up to 3,000 characters).")
        }
        insertAnnouncement(organizer.id, clubId, title, body)
    }

    private fun validateEvent(details: EventDetails, previousDeadline: LocalDateTime? = null) {
        when {
            details.title.length !in 1..120 -> throw FormProblem("Enter an activity title (up to 120 characters).", "title")
            details.description.length !in 1..3000 -> throw FormProblem("Enter a description (up to 3,000 characters).", "description")
            details.category !in CATEGORIES -> throw FormProblem("Choose an activity type.", "category")
            details.venue.length !in 1..150 -> throw FormProblem("Enter an activity venue (up to 150 characters).", "venue")
            details.requirements.length !in 1..500 -> throw FormProblem("Describe who can attend (up to 500 characters).", "requirements")
            details.capacity <= 0 -> throw FormProblem("The maximum number of participants must be positive.", "capacity")
            !details.startsAt.isAfter(now()) -> throw FormProblem("The activity start time must be in the future.", "start")
            details.deadline != previousDeadline && !details.deadline.isAfter(now()) ->
                throw FormProblem("The registration deadline must be in the future.", "deadline")
            !details.deadline.isBefore(details.startsAt) ->
                throw FormProblem("The registration deadline must be before the start of the activity.", "deadline")
        }
    }

    private fun validateAccount(id: String, password: String) {
        if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}"))) {
            throw FormProblem("Use up to 32 letters, numbers, dots, underscores or hyphens. Start with a letter or number.", "account")
        }
        if (password.isBlank() || password.length !in 12..128) {
            throw FormProblem("Enter a password with 12 to 128 characters.", "password")
        }
    }

    private fun validateManagedAccount(account: User): User {
        if (account.name.length !in 1..100) throw FormProblem("Enter a name (up to 100 characters).", "name")
        if (account.role == Role.ADMINISTRATOR) throw FormProblem("Choose a role from the list.", "role")
        if (account.role != Role.ORGANIZER) return account.copy(clubId = null)
        val clubId = account.clubId ?: throw FormProblem("Select a club for the organizer.", "club")
        if (Clubs.selectAll().where { Clubs.id eq clubId }.empty()) {
            throw FormProblem("Select an existing club.", "club")
        }
        return account
    }

    private fun findUser(id: String) = Users.selectAll().where { Users.accountId eq id }.singleOrNull()

    private fun lockAccount(id: String): ResultRow? =
        Users.selectAll().where { Users.accountId eq id }.forUpdate().singleOrNull()

    private fun lockManagedAccount(id: String): ResultRow? =
        lockAccount(id)?.takeIf { it[Users.role] != Role.ADMINISTRATOR }

    // The salted password hash gives each recreated account a different version.
    private fun ResultRow.accountVersion(): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(this[Users.passwordHash].toByteArray())
    )

    private fun deleteEvents(events: Query) {
        val ids = events.orderBy(Events.id).forUpdate().map { it[Events.id] }
        if (ids.isEmpty()) return
        Registrations.deleteWhere { event inList ids }
        Messages.deleteWhere { event inList ids }
        Events.deleteWhere { Events.id inList ids }
    }

    private fun lockEvent(id: Int) = Events.selectAll().where { Events.id eq id }.forUpdate().singleOrNull()
        ?: throw FormProblem("Activity not found.")

    private fun ownedEvent(organizerId: String, id: Int): ResultRow {
        val event = lockEvent(id)
        if (event[Events.organizer] != organizerId) throw FormProblem("Activity not found.")
        return event
    }

    private fun registration(studentId: String, eventId: Int) = Registrations.selectAll()
        .where { (Registrations.student eq studentId) and (Registrations.event eq eventId) }.singleOrNull()

    private fun activeCount(eventId: Int) = Registrations.selectAll()
        .where { (Registrations.event eq eventId) and (Registrations.active eq true) }.count().toInt()

    private fun informParticipants(eventId: Int, text: String) {
        val studentIds = Registrations.selectAll()
            .where { (Registrations.event eq eventId) and (Registrations.active eq true) }
            .map { it[Registrations.student] }
        for (studentId in studentIds) {
            Messages.insert {
                it[event] = eventId
                it[student] = studentId
                it[message] = text
                it[sentAt] = now()
            }
        }
    }

    private fun ResultRow.toUser() = User(this[Users.accountId], this[Users.name], this[Users.role], this[Users.club]?.value)

    private fun ResultRow.eventDetails() = EventDetails(
        this[Events.title], this[Events.description], this[Events.category], this[Events.venue],
        this[Events.requirements], this[Events.capacity], this[Events.startsAt], this[Events.deadline]
    )

    private fun ResultRow.toEvent(): ClubEvent {
        val id = this[Events.id].value
        return ClubEvent(id, eventDetails(), this[Clubs.name], this[Events.status], this[Events.reviewReason],
            this[Events.submittedAt], activeCount(id), this[Clubs.coverImage])
    }

    private fun insertEvent(owner: String, clubId: Int, details: EventDetails, state: EventStatus) =
        Events.insertAndGetId {
            it[organizer] = owner
            it[club] = clubId
            it[title] = details.title
            it[description] = details.description
            it[category] = details.category
            it[venue] = details.venue
            it[requirements] = details.requirements
            it[capacity] = details.capacity
            it[startsAt] = details.startsAt
            it[deadline] = details.deadline
            it[status] = state
            it[submittedAt] = now()
        }.value

    private fun insertAnnouncement(owner: String, clubId: Int, heading: String, text: String) {
        Announcements.insert {
            it[organizer] = owner
            it[club] = clubId
            it[title] = heading
            it[body] = text
            it[postedAt] = now()
        }
    }

    private fun insertUser(user: User, password: String) {
        val hash = Password.hash(password).addRandomSalt(8).withScrypt().result
        Users.insert {
            it[accountId] = user.id
            it[name] = user.name
            it[passwordHash] = hash
            it[role] = user.role
            it[club] = user.clubId
        }
    }

    private fun initializeClubCovers() {
        val originalCovers = mapOf(
            "Guitar Society" to "guitar-cover.jpg",
            "Basketball Club" to "basketball-cover.jpg",
            "Chess Club" to "chess-cover.jpg"
        )
        for ((clubName, image) in originalCovers) {
            Clubs.update({ (Clubs.name eq clubName) and (Clubs.coverImage eq "") }) { it[coverImage] = image }
        }
        Clubs.update({ Clubs.coverImage eq "" }) { it[coverImage] = null }
    }

    private fun seedDemoData() {
        val guitar = Clubs.insertAndGetId { it[name] = "Guitar Society" }
        val sports = Clubs.insertAndGetId { it[name] = "Basketball Club" }
        val chess = Clubs.insertAndGetId { it[name] = "Chess Club" }
        val demoUsers = listOf(
            User("20260001", "Lin Yue", Role.STUDENT, null),
            User("20260002", "Chen Rui", Role.STUDENT, null),
            User("organizer", "Huang Jie", Role.ORGANIZER, guitar.value),
            User("sports", "Tian Yu", Role.ORGANIZER, sports.value),
            User("chess", "Zhou Ning", Role.ORGANIZER, chess.value),
            User("teacher", "Liu Min", Role.TEACHER, null)
        )
        for (user in demoUsers) insertUser(user, "CampusDemo26!")
        val start = now().plusDays(4).withHour(18).withMinute(30).withSecond(0).withNano(0)
        insertEvent("organizer", guitar.value, EventDetails(
            "Guitar practice for beginners", "Try a few basic chords with members of the Guitar Society.",
            "Music", "Student Activity Centre, Room 204", "Open to all students. Guitars are available to borrow.",
            12, start, start.minusHours(4)
        ), EventStatus.APPROVED)
        insertEvent("sports", sports.value, EventDetails(
            "Weekend basketball practice", "A short warm-up followed by friendly half-court games.",
            "Sports", "West Basketball Courts", "Bring trainers and a water bottle.",
            20, start.plusDays(2), start.plusDays(2).minusHours(4)
        ), EventStatus.APPROVED)
        insertAnnouncement("organizer", guitar.value, "New members welcome",
            "Visit our beginner session to meet the club and try a guitar.")
        val chessStart = start.plusDays(1)
        insertEvent("chess", chess.value, EventDetails(
            "Chess night for beginners", "Learn the basics and play a friendly game with the Chess Club.",
            "Board games", "Student Activity Centre, Room 205", "Open to all students. Boards are provided.",
            16, chessStart, chessStart.minusHours(4)
        ), EventStatus.APPROVED)
    }
}
