import io.ktor.server.application.*
import io.ktor.server.http.content.staticResources
import io.ktor.server.pebble.Pebble
import io.ktor.server.routing.routing
import io.pebbletemplates.pebble.loader.ClasspathLoader
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) = io.ktor.server.netty.EngineMain.main(args)

fun Application.module() {
    val directory = Path.of("data").toAbsolutePath()
    Files.createDirectories(directory)
    val database = ClubDatabase("jdbc:h2:" + directory.resolve("clubs"))
    val baseUrl = System.getenv("CLUB_BASE_URL")?.trimEnd('/') ?: "http://localhost:8080"
    configureClubSite(database, baseUrl)
}

fun Application.configureClubSite(database: ClubDatabase, baseUrl: String) {
    database.initialize()
    configureAuthentication(database)
    install(Pebble) {
        loader(ClasspathLoader().apply { prefix = "templates" })
    }
    routing {
        staticResources("/static", "static")
        clubRoutes(database, baseUrl)
    }
}
