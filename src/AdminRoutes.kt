import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.*

fun Route.adminRoutes(database: ClubDatabase) {
    route("/admin") {
        get {
            call.withUser(database, Role.ADMINISTRATOR) { user -> call.showPage("admin", user) }
        }
        adminAccountRoutes(database)
        adminClubRoutes(database)
    }
}

private fun Route.adminAccountRoutes(database: ClubDatabase) {
    route("/users") {
        get {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val notice = when (call.request.queryParameters["notice"]) {
                    "created" -> "Account created."
                    "updated" -> "Account updated."
                    "deleted" -> "Account and related records deleted."
                    else -> null
                }
                call.showPage("admin-users", user, mapOf("accounts" to database.accounts(), "notice" to notice))
            }
        }
        get("/new") {
            call.withUser(database, Role.ADMINISTRATOR) { user -> call.accountForm(database, user, AccountFields()) }
        }
        post("/new") {
            call.withAdminForm(database) { user, form ->
                val fields = AccountFields.read(form)
                try {
                    call.writeAs(database, user.role) { database.createAccount(fields.toUser(), form["password"].orEmpty()) }
                    call.respondRedirect("/admin/users?notice=created")
                } catch (problem: FormProblem) {
                    call.accountForm(database, user, fields, problem = problem)
                }
            }
        }
        get("/{accountId}/edit") {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val account = call.otherAccountId(user)?.let(database::user) ?: return@withUser call.adminNotFound(user, "Account")
                call.accountForm(database, user, AccountFields.from(account), account)
            }
        }
        post("/{accountId}/edit") {
            call.withAdminForm(database) { user, form ->
                val account = call.otherAccountId(user)?.let(database::user)
                    ?: return@withAdminForm call.adminNotFound(user, "Account")
                val fields = AccountFields.read(form, account.id)
                try {
                    call.writeAs(database, user.role) { database.updateAccount(fields.toUser()) }
                    call.respondRedirect("/admin/users?notice=updated")
                } catch (problem: FormProblem) {
                    call.accountForm(database, user, fields, account, problem)
                }
            }
        }
        get("/{accountId}/delete") {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val account = call.otherAccountId(user)?.let(database::accountSnapshot)
                    ?: return@withUser call.adminNotFound(user, "Account")
                call.confirmDeletion(user, account = account)
            }
        }
        post("/{accountId}/delete") {
            call.withAdminForm(database) { user, form ->
                val id = call.otherAccountId(user) ?: return@withAdminForm call.adminNotFound(user, "Account")
                try {
                    val deleted = call.writeAs(database, user.role) {
                        database.deleteAccount(id, form["accountVersion"].orEmpty())
                    }
                    if (!deleted) {
                        return@withAdminForm call.adminNotFound(user, "Account")
                    }
                    call.respondRedirect("/admin/users?notice=deleted")
                } catch (problem: FormProblem) {
                    val account = database.accountSnapshot(id) ?: return@withAdminForm call.adminNotFound(user, "Account")
                    call.confirmDeletion(user, account = account, problem = problem)
                }
            }
        }
    }
}

private fun Route.adminClubRoutes(database: ClubDatabase) {
    route("/clubs") {
        get {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val notice = when (call.request.queryParameters["notice"]) {
                    "created" -> "Club created."
                    "updated" -> "Club renamed."
                    "deleted" -> "Club and related records deleted."
                    else -> null
                }
                call.showPage("admin-clubs", user, mapOf("clubs" to database.clubs(), "notice" to notice))
            }
        }
        get("/new") {
            call.withUser(database, Role.ADMINISTRATOR) { user -> call.clubForm(user, "") }
        }
        post("/new") {
            call.withAdminForm(database) { user, form -> call.saveClub(database, user, form) }
        }
        get("/{id}/edit") {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val club = call.parameters["id"]?.toIntOrNull()?.let(database::club)
                    ?: return@withUser call.adminNotFound(user, "Club")
                call.clubForm(user, club.name, club)
            }
        }
        post("/{id}/edit") {
            call.withAdminForm(database) { user, form ->
                val club = call.parameters["id"]?.toIntOrNull()?.let(database::club)
                    ?: return@withAdminForm call.adminNotFound(user, "Club")
                call.saveClub(database, user, form, club)
            }
        }
        get("/{id}/delete") {
            call.withUser(database, Role.ADMINISTRATOR) { user ->
                val club = call.parameters["id"]?.toIntOrNull()?.let(database::club)
                    ?: return@withUser call.adminNotFound(user, "Club")
                call.confirmDeletion(user, club = club)
            }
        }
        post("/{id}/delete") {
            call.withAdminForm(database) { user, _ ->
                val id = call.parameters["id"]?.toIntOrNull()
                if (id == null || !call.writeAs(database, user.role) { database.deleteClub(id) }) {
                    return@withAdminForm call.adminNotFound(user, "Club")
                }
                call.respondRedirect("/admin/clubs?notice=deleted")
            }
        }
    }
}

private suspend fun RoutingCall.withAdminForm(database: ClubDatabase, action: suspend (User, Parameters) -> Unit) {
    withUser(database, Role.ADMINISTRATOR) { user ->
        val form = receiveParameters()
        val token = principal<UserSession>()?.adminFormToken
        if (token == null || form["csrf"] != token) {
            showPage("error", user, mapOf("title" to "Access denied", "error" to "Open the form again and resubmit."),
                HttpStatusCode.Forbidden)
        } else {
            action(user, form)
        }
    }
}

private fun RoutingCall.otherAccountId(user: User): String? = parameters["accountId"]?.takeUnless { it == user.id }

private suspend fun RoutingCall.adminNotFound(user: User, subject: String) = showPage("error", user,
    mapOf("title" to "$subject not found", "error" to "This ${subject.lowercase()} does not exist or is unavailable."),
    HttpStatusCode.NotFound)

private suspend fun RoutingCall.confirmDeletion(
    user: User, account: AccountSnapshot? = null, club: Club? = null, problem: FormProblem? = null
) {
    showPage("admin-delete", user, mapOf(
        "account" to account?.user, "accountVersion" to account?.version, "club" to club,
        "csrf" to principal<UserSession>()?.adminFormToken, "error" to problem?.message
    ), if (problem == null) HttpStatusCode.OK else HttpStatusCode.Conflict)
}

private suspend fun RoutingCall.saveClub(database: ClubDatabase, user: User, form: Parameters, club: Club? = null) {
    val name = form["name"].orEmpty().trim()
    try {
        writeAs(database, user.role) { database.saveClub(club?.id, name) }
        val notice = if (club == null) "created" else "updated"
        respondRedirect("/admin/clubs?notice=$notice")
    } catch (problem: FormProblem) {
        clubForm(user, name, club, problem)
    }
}

private suspend fun RoutingCall.clubForm(user: User, name: String, club: Club? = null, problem: FormProblem? = null) {
    showPage("admin-club-form", user, mapOf(
        "name" to name, "club" to club, "csrf" to principal<UserSession>()?.adminFormToken,
        "error" to problem?.message, "invalidField" to problem?.field
    ), if (problem == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

private suspend fun RoutingCall.accountForm(
    database: ClubDatabase, user: User, fields: AccountFields, account: User? = null, problem: FormProblem? = null
) {
    showPage("admin-user-form", user, mapOf(
        "fields" to fields, "account" to account, "roles" to Role.entries, "clubs" to database.clubs(),
        "selectedClub" to fields.club.toIntOrNull(), "csrf" to principal<UserSession>()?.adminFormToken,
        "error" to problem?.message, "invalidField" to problem?.field
    ), if (problem == null) HttpStatusCode.OK else HttpStatusCode.BadRequest)
}

internal data class AccountFields(val id: String = "", val name: String = "", val role: String = "", val club: String = "") {
    fun toUser(): User {
        val selectedRole = Role.entries.firstOrNull { it.name == role } ?: throw FormProblem("Choose a role from the list.", "role")
        return User(id, name, selectedRole, club.toIntOrNull())
    }

    companion object {
        fun read(form: Parameters, id: String = form["account"].orEmpty().trim()) = AccountFields(
            id, form["name"].orEmpty().trim(), form["role"].orEmpty(), form["club"].orEmpty()
        )

        fun from(account: User) = AccountFields(account.id, account.name, account.role.name, account.clubId?.toString().orEmpty())
    }
}
