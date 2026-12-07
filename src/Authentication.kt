import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.uri
import io.ktor.server.response.respondRedirect
import io.ktor.server.sessions.*
import kotlinx.serialization.Serializable

@Serializable
data class UserSession(val userId: String, val accountVersion: String, val adminFormToken: String? = null)

fun Application.configureAuthentication(database: ClubDatabase) {
    install(Sessions) {
        cookie<UserSession>("club_session", SessionStorageMemory()) {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.maxAgeInSeconds = 7 * 24 * 60 * 60L
            cookie.extensions["SameSite"] = "Lax"
        }
    }

    install(Authentication) {
        form("login-form") {
            userParamName = "account"
            passwordParamName = "password"
            validate { credentials ->
                database.authenticate(credentials.name.trim(), credentials.password)
            }
            challenge {
                call.showPage("login", values = mapOf(
                    "error" to "Account ID or password is incorrect.",
                    "next" to eventLink(call.request.queryParameters["next"])
                ), status = HttpStatusCode.Unauthorized)
            }
        }

        session<UserSession>("signed-in") {
            validate { session -> session.takeIf { database.sessionUser(it.userId, it.accountVersion) != null } }
            challenge {
                val next = eventLink(call.request.uri)
                call.respondRedirect(if (next == null) "/login" else "/login?next=$next")
            }
        }
    }
}

// Only event URLs produced by this application can be used as login destinations.
fun eventLink(value: String?): String? = value?.takeIf { it.matches(Regex("/events/[1-9][0-9]*")) }
