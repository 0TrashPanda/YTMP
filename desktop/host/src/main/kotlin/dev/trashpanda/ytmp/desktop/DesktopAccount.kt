package dev.trashpanda.ytmp.desktop

import dev.trashpanda.ytmp.host.GraphCopyAnswer
import dev.trashpanda.ytmp.protocol.GenreAnswer
import dev.trashpanda.ytmp.protocol.GenreExchange
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.ProtocolJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Your YTMP account on your server, for what this computer keeps of it like the phone does: a
 * copy of your song graph (`/api/auth/graph`) and the genres your devices share
 * (`/api/auth/genres`). The window passes a host token for the server's own address
 * (`PUT /api/desktop/account`) when it's logged in there; kept in this app's own folder.
 */
class DesktopAccount(private val file: File, private val http: HttpClient) {
    @Serializable
    private data class Saved(val server: String, val token: String, val expiresAt: Long)

    @Volatile private var saved: Saved? = runCatching { json.decodeFromString<Saved>(file.readText()) }.getOrNull()

    private fun current(): Saved? = saved?.takeIf { it.expiresAt > System.currentTimeMillis() }

    val linked: Boolean get() = current() != null

    /** The host token for your server, while it lasts. */
    fun token(): String? = current()?.token

    /** A new login (null: logged out there); true when it changed. */
    @Synchronized
    fun set(server: String?, token: String?, expiresAt: Long): Boolean {
        val wanted = if (server.isNullOrBlank() || token.isNullOrBlank()) null else Saved(server.trimEnd('/'), token, expiresAt)
        if (wanted == saved) return false
        saved = wanted
        file.parentFile?.mkdirs()
        if (wanted == null) file.delete() else file.writeText(json.encodeToString(Saved.serializer(), wanted))
        return true
    }

    /** The song graph as you see it, unless [known] is still about the same; null without a login or a server. */
    suspend fun graph(known: String?): GraphCopyAnswer? {
        val me = current() ?: return null
        return runCatching {
            val response = http.get("${me.server}/api/auth/graph") {
                header(HttpHeaders.Authorization, "Bearer ${me.token}")
                known?.let { parameter("known", it) }
                timeout { requestTimeoutMillis = 120_000; socketTimeoutMillis = 120_000 }
            }
            when (response.status) {
                HttpStatusCode.NotModified -> GraphCopyAnswer.Unchanged
                HttpStatusCode.OK -> GraphCopyAnswer.New(ProtocolJson.decodeFromString(GraphFull.serializer(), response.bodyAsText()))
                else -> throw IllegalStateException("${me.server} answered ${response.status.value}")
            }
        }.onFailure { log.info("No copy of the song graph: {}", it.message) }.getOrNull()
    }

    /** Tells the server's list the genres looked up here, and gets those [GenreExchange.wanted]; null when it can't be asked. */
    suspend fun genres(exchange: GenreExchange): Map<String, String>? {
        val me = current() ?: return null
        return runCatching {
            val response = http.post("${me.server}/api/auth/genres") {
                header(HttpHeaders.Authorization, "Bearer ${me.token}")
                contentType(ContentType.Application.Json)
                setBody(ProtocolJson.encodeToString(GenreExchange.serializer(), exchange))
            }
            if (response.status != HttpStatusCode.OK) throw IllegalStateException("${me.server} answered ${response.status.value}")
            ProtocolJson.decodeFromString(GenreAnswer.serializer(), response.bodyAsText()).genres
        }.onFailure { log.info("No genres from the server: {}", it.message) }.getOrNull()
    }

    private companion object {
        val log = LoggerFactory.getLogger(DesktopAccount::class.java)
        val json = Json { ignoreUnknownKeys = true }
    }
}
