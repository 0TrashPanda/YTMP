package dev.trashpanda.ytmp.desktop

import dev.trashpanda.ytmp.core.FinishedPlay
import dev.trashpanda.ytmp.core.RoomManager
import dev.trashpanda.ytmp.protocol.PlayReport
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.RoomClone
import dev.trashpanda.ytmp.protocol.RoomTakeBackRequest
import dev.trashpanda.ytmp.protocol.RoomVisibility
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Rooms of your server that carry on here while it can't be reached (the desktop app offline,
 * docs/implementation/apps/desktop-app.md#carrying-on-offline-). The window's page on your
 * server hands one over ([takeIn]: its copy of the room, the same code); this computer plays
 * it; when your server answers again it gets the room back as it went on here ([giveBack]),
 * unless someone else changed it there meanwhile. Plays here are sent to your history then.
 */
class DesktopAway(
    private val rooms: RoomManager,
    private val http: HttpClient,
    private val account: DesktopAccount,
    private val scope: CoroutineScope,
) {
    private val log = LoggerFactory.getLogger(DesktopAway::class.java)

    /** A room that came from [server], away since [since] (the server's time), with what played here. */
    private class Away(
        val server: String,
        val since: Long,
        val participantId: String?,
        val serverOwnerToken: String?,
        val plays: MutableList<PlayReport> = mutableListOf(),
    )

    private val away = ConcurrentHashMap<String, Away>()

    @Serializable
    data class TakeIn(
        val code: String,
        val name: String,
        val server: String,
        val clone: RoomClone,
        val since: Long,
        val participantId: String? = null,
        val serverOwnerToken: String? = null,
        /** It plays on here at once (the next song at the end of one); false: paused where it was. */
        val playing: Boolean = true,
    )

    @Serializable
    data class Taken(val code: String, val ownerToken: String)

    /** What the room's page here hears: where it came from, whether that answers again. */
    @Serializable
    data class AwayState(val away: Boolean, val server: String? = null, val serverBack: Boolean = false)

    /** How giving it back went: `back` (the server has it, at [url]), `changed` (someone used it there; it stays here as your own), `unreachable`. */
    @Serializable
    data class GiveBack(val result: String, val url: String? = null)

    /** Plays it here from now on, as it was on the server (paused at the end of the song that played). */
    suspend fun takeIn(request: TakeIn): Taken {
        // An earlier one with this code that never went back (the app closed, say) makes way.
        rooms[request.code]?.let { rooms.close(it.code) }
        val room = rooms.create(request.name, RoomVisibility.PRIVATE, clone = request.clone, chosenCode = request.code)
        if (request.playing) room.takeBack(request.clone, playing = true)
        away[room.code] = Away(request.server.trimEnd('/'), request.since, request.participantId, request.serverOwnerToken)
        log.info("Room {} carries on here while {} can't be reached", room.code, request.server)
        return Taken(room.code, room.ownerToken)
    }

    /** A song finished here: kept for your history at the server, if the room is one of the server's. */
    fun played(play: FinishedPlay) {
        val it = away[play.roomCode] ?: return
        synchronized(it.plays) {
            it.plays += PlayReport(
                song = play.item.song, playedAt = play.startedAt, heardMs = play.heardMs, skipped = play.skipped,
                roomCode = play.roomCode, roomName = play.roomName, addedByMe = true, addedByName = play.item.addedByName,
                listenedWith = emptyList(), shared = false,
            )
        }
    }

    private val reachable = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    /** Whether [server] answers now (asked at most every 10 s). */
    private suspend fun answers(server: String): Boolean {
        val now = System.currentTimeMillis()
        reachable[server]?.let { (at, ok) -> if (now - at < CHECK_MS) return ok }
        val ok = runCatching {
            http.get("$server/api/host") { timeout { requestTimeoutMillis = 5_000; connectTimeoutMillis = 5_000 } }.status == HttpStatusCode.OK
        }.getOrDefault(false)
        reachable[server] = now to ok
        return ok
    }

    suspend fun state(code: String): AwayState {
        val it = away[code.uppercase()] ?: return AwayState(false)
        return AwayState(true, it.server, answers(it.server))
    }

    /** The server answers again: it takes the room back as it is here (and the plays), unless someone changed it there. */
    suspend fun giveBack(code: String): GiveBack {
        val key = code.uppercase()
        val it = away[key] ?: return GiveBack("changed")
        val room = rooms[key] ?: return GiveBack("changed").also { away.remove(key) }
        val (clone, playing) = room.asClone()
        val response = runCatching {
            http.post("${it.server}/api/rooms/$key/take-back") {
                account.token()?.let { token -> header(HttpHeaders.Authorization, "Bearer $token") }
                it.serverOwnerToken?.let { token -> header(OWNER_HEADER, token) }
                contentType(ContentType.Application.Json)
                setBody(ProtocolJson.encodeToString(RoomTakeBackRequest.serializer(), RoomTakeBackRequest(clone, playing, it.since, it.participantId)))
            }
        }.getOrElse { e ->
            log.info("Room {}: {} still can't be reached: {}", key, it.server, e.message)
            return GiveBack("unreachable")
        }
        return when (response.status) {
            HttpStatusCode.NoContent, HttpStatusCode.OK -> {
                away.remove(key)
                sendPlays(it)
                // The window goes there first; then this one closes.
                scope.launch {
                    delay(CLOSE_DELAY_MS)
                    rooms.close(key)
                }
                log.info("Room {} went back to {}", key, it.server)
                GiveBack("back", "${it.server}/room/$key")
            }
            HttpStatusCode.Conflict, HttpStatusCode.NotFound, HttpStatusCode.Forbidden -> {
                // Someone used it there meanwhile (or it's gone): this one stays here as your own; the plays still count.
                away.remove(key)
                sendPlays(it)
                log.info("Room {}: {} said {}; it stays here", key, it.server, response.status.value)
                GiveBack("changed", "${it.server}/room/$key")
            }
            else -> GiveBack("unreachable")
        }
    }

    private fun sendPlays(it: Away) {
        val plays = synchronized(it.plays) { it.plays.toList().also { _ -> it.plays.clear() } }
        val token = account.token() ?: return
        if (plays.isEmpty()) return
        scope.launch {
            for (play in plays) {
                runCatching {
                    http.post("${it.server}/api/auth/plays") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(ProtocolJson.encodeToString(PlayReport.serializer(), play))
                    }
                }.onFailure { e -> log.info("A play from offline didn't reach the server: {}", e.message) }
            }
        }
    }

    private companion object {
        const val OWNER_HEADER = "X-Ytmp-Owner"
        const val CHECK_MS = 10_000L
        const val CLOSE_DELAY_MS = 30_000L
    }
}
