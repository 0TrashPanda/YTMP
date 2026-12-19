package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.core.GraphGroups
import dev.trashpanda.ytmp.core.GraphRank
import dev.trashpanda.ytmp.core.SongMatch
import dev.trashpanda.ytmp.protocol.EdgeKind
import dev.trashpanda.ytmp.protocol.GraphEdge
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphRows
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.trashpanda.ytmp.protocol.ErrorCode
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.slf4j.LoggerFactory
import java.io.File

/** What the server said when a phone asked for its copy of the graph. */
sealed interface GraphCopyAnswer {
    data class New(val graph: GraphFull) : GraphCopyAnswer

    /** The copy the phone has is still about the same ([GraphFull.version]). */
    data object Unchanged : GraphCopyAnswer
}

/** The phone's copy of the song graph in the settings (`GET`/`PUT /api/graph-copy`). */
@Serializable
data class GraphCopyStatus(
    val enabled: Boolean,
    /** When it was made (0: not yet). */
    val madeAt: Long = 0,
    val songs: Int = 0,
    val links: Int = 0,
    /** Its size on the phone. */
    val bytes: Long = 0,
)

/**
 * A phone's copy of the whole song graph as its owner sees it, from their server ([fetch]),
 * kept in [file]: radios use it when the server can't be reached. The phone's own songs that
 * play offline ([songs]) are matched to it by their ID, or else by title, artist and length,
 * so a music file never played still finds its song. Ranked like the server ([GraphRank]), with
 * groups found in the copy itself ([GraphGroups]).
 * Refreshed once a day; [enabled] off deletes it. See docs/features/music/history-and-recommendations.md.
 */
class GraphCopyStore(
    private val file: File,
    private val scope: CoroutineScope,
    /** The songs that play here without internet. */
    private val songs: suspend () -> List<Song>,
    /** The graph from the server, unless the copy of that version (null: none) is still good; null when it can't be reached (or no account is linked). */
    private val fetch: suspend (known: String?) -> GraphCopyAnswer?,
    /** Whether to keep it, as the owner set it, and saving that. */
    private val loadEnabled: () -> Boolean = { true },
    private val saveEnabled: (Boolean) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(GraphCopyStore::class.java)

    /** The copy, ready to rank: links by song (both ways round), songs by version and by key. */
    private class Index(val graph: GraphFull, val madeAt: Long) {
        private val rows = GraphRows.of(graph.edges)

        /** The links of node n are [links] from [first] (n) up to [first] (n + 1): numbers, not a list per song (a big graph filled the desktop host). */
        private val first = IntArray(graph.nodes.size + 1)
        private val links: IntArray

        init {
            fun eachEnd(row: Int, end: (Int) -> Unit) {
                val from = rows.value(row, 0).toInt()
                val to = rows.value(row, 1).toInt()
                // A kind or song this version doesn't know: left out.
                if (from !in graph.nodes.indices || to !in graph.nodes.indices || rows.value(row, 2).toInt() !in EdgeKind.entries.indices) return
                end(from)
                if (to != from) end(to)
            }
            for (row in rows.indices) eachEnd(row) { first[it + 1]++ }
            for (n in graph.nodes.indices) first[n + 1] += first[n]
            links = IntArray(first.last())
            val next = first.copyOf()
            for (row in rows.indices) eachEnd(row) { links[next[it]++] = row }
        }

        private fun edge(row: Int): GraphEdge {
            fun n(column: Int) = rows.value(row, column).toInt()
            return GraphEdge(n(0).toString(), n(1).toString(), EdgeKind.entries[n(2)], n(3), n(4), n(5), n(6), n(7).takeIf { it >= 0 }, n(8), rows.value(row, 9), n(10) == 1)
        }

        /** The links of [node], both ways round. */
        fun around(node: String): List<GraphEdge> {
            val n = node.toIntOrNull()?.takeIf { it in graph.nodes.indices } ?: return emptyList()
            return (first[n] until first[n + 1]).map { edge(links[it]) }
        }

        private val bySource: Map<String, Int> = HashMap<String, Int>().also { m -> graph.nodes.forEachIndexed { i, n -> for (id in n.sources) m[id] = i } }
        val byKey: Map<String, List<Int>> = graph.nodes.withIndex().groupBy({ it.value.key }, { it.index })

        /** Each song's group: the server's, or (from an older server) worked out in the copy once, when a radio first needs it. */
        val groups: Map<String, Int> by lazy {
            val n = graph.nodes.size
            if (graph.groups.size == n) return@lazy graph.groups.withIndex().filter { it.value >= 0 }.associate { it.index.toString() to it.value }
            // Each link once: by its first song.
            val known = (0 until n).flatMap { node -> (first[node] until first[node + 1]).map { links[it] }.filter { rows.value(it, 0).toInt() == node } }.toIntArray()
            val group = GraphGroups.find(
                n,
                IntArray(known.size) { rows.value(known[it], 0).toInt() },
                IntArray(known.size) { rows.value(known[it], 1).toInt() },
                DoubleArray(known.size) { GraphRank.weight(edge(known[it]), graph.use, graph.tuning, graph.now) },
            )
            (0 until n).associate { it.toString() to group[it] }
        }

        /** The song (node) [song] is: one of its versions, or the same title, artist and length. */
        fun nodeOf(song: Song): String? = nodeOf(song.id)
            ?: byKey[SongMatch.key(song)]?.firstOrNull { SongMatch.sameLength(graph.nodes[it].durationMs, song.durationMs) }?.toString()

        fun nodeOf(songId: String): String? = bySource[songId]?.toString()
    }

    @Volatile private var index: Index? = null
    @Volatile private var loaded = false
    @Volatile var enabled: Boolean = loadEnabled()
        private set
    private var job: Job? = null

    /**
     * There while the copy is being made: how often since when ("2 1795593000000"). Still there
     * at a start, the app stopped halfway, maybe because of the copy (out of memory): after
     * [MAX_INTERRUPTED] times it isn't tried by itself for a day, so it can't go round and round.
     */
    private val underWay = File(file.path + ".making")

    private fun interrupted(): Pair<Int, Long> {
        val (times, since) = runCatching { underWay.readText().split(' ').let { it[0].toInt() to it[1].toLong() } }.getOrNull() ?: return 0 to clock()
        return if (clock() - since in 0..REFRESH_MS) times to since else 0 to clock()
    }

    /** The phone's songs by node, made again when they change. */
    @Volatile private var mine: Pair<Int, Map<String, List<Song>>> = 0 to emptyMap()

    /** The copy, read from [file] the first time (at [start]); a radio asking meanwhile waits for it rather than getting nothing. */
    @Synchronized
    private fun index(): Index? {
        if (!loaded) {
            index = runCatching {
                val saved = file.inputStream().buffered().use { ProtocolJson.decodeFromStream(Saved.serializer(), it) }
                Index(saved.graph, saved.madeAt)
            }.getOrNull()
            loaded = true
        }
        return index
    }

    @Serializable
    private class Saved(val madeAt: Long, val graph: GraphFull)

    fun status(): GraphCopyStatus {
        val i = if (enabled) index() else null
        return GraphCopyStatus(enabled, i?.madeAt ?: 0, i?.graph?.nodes?.size ?: 0, i?.graph?.edges?.size ?: 0, if (file.isFile) file.length() else 0)
    }

    /** Keep a copy, or not (off: the copy is deleted). */
    fun setEnabled(on: Boolean) {
        enabled = on
        saveEnabled(on)
        if (!on) {
            file.delete()
            index = null
            loaded = true
        } else {
            loaded = false
            scope.launch { runCatching { refresh() } }
        }
    }

    /**
     * Songs on the phone that go with [seed] (a song on the phone, or its ID), best first, from
     * the copy. Empty when it's off, not made yet, or knows nothing about it.
     */
    suspend fun similar(seedSongId: String, limit: Int = 50): List<Song> {
        if (!enabled) return emptyList()
        val i = index() ?: return emptyList()
        val here = songs()
        if (here.size != mine.first || mine.second.isEmpty()) {
            mine = here.size to here.groupBy { i.nodeOf(it) ?: "" }.filterKeys { it.isNotEmpty() }
        }
        val seedSong = here.firstOrNull { it.id == seedSongId }
        val seed = seedSong?.let(i::nodeOf) ?: i.nodeOf(seedSongId) ?: return emptyList()
        val ranked = GraphRank.rank(seed, { nodes -> nodes.flatMap(i::around) }, i.graph.use, i.graph.tuning, clock(), i.groups::get)
        return ranked.asSequence().mapNotNull { mine.second[it]?.firstOrNull() }.filter { it.id != seedSongId }.take(limit).toList()
    }

    /** Refreshes the copy once a day from now on (and now, when it's older). */
    fun start() {
        if (job != null) return
        job = scope.launch {
            while (true) {
                if (enabled && interrupted().first >= MAX_INTERRUPTED) {
                    log.warn("The copy of the song graph stopped the app {} times: not tried again for a day", MAX_INTERRUPTED)
                } else if (enabled && clock() - (index()?.madeAt ?: 0) > REFRESH_MS) {
                    try {
                        refresh()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.info("Couldn't refresh the copy of the song graph: {}", e.message)
                    }
                }
                delay(RECHECK_MS)
            }
        }
    }

    /** The refresh under way: another one asked meanwhile waits for it (a start asks up to three times at once). */
    private var running: Deferred<Result<Boolean>>? = null

    /**
     * Makes the copy again. False when it's off or the server couldn't be asked (the old copy stays).
     * One at a time: asked again while it's being made, this waits for that one.
     */
    suspend fun refresh(): Boolean {
        val refresh = synchronized(this) {
            running?.takeIf { it.isActive } ?: scope.async { runCatching { counted { makeAgain() } } }.also { running = it }
        }
        return refresh.await().getOrThrow()
    }

    /** Does [make], with [underWay] there meanwhile. */
    private suspend fun counted(make: suspend () -> Boolean): Boolean {
        if (!enabled) return false
        val (times, since) = interrupted()
        runCatching { underWay.writeText("${times + 1} $since") }
        try {
            return make()
        } finally {
            underWay.delete()
        }
    }

    private suspend fun makeAgain(): Boolean {
        if (!enabled) return false
        val answer = fetch(index()?.graph?.version?.takeIf { it.isNotEmpty() }) ?: return false
        val graph = when (answer) {
            is GraphCopyAnswer.New -> answer.graph
            // Still the same: kept, as checked now.
            GraphCopyAnswer.Unchanged -> index()?.graph ?: return false
        }
        val saved = Saved(clock(), graph)
        val temp = File(file.path + ".part")
        // Written and read as it goes: as one string it would be in memory once more.
        temp.outputStream().buffered().use { ProtocolJson.encodeToStream(Saved.serializer(), saved, it) }
        if (!enabled || !temp.replace(file)) {
            temp.delete()
            return false
        }
        index = Index(graph, saved.madeAt)
        loaded = true
        mine = 0 to emptyMap()
        if (answer == GraphCopyAnswer.Unchanged) log.info("Copy of the song graph: still the same")
        else log.info("Copy of the song graph: {} songs, {} links, {} KB", graph.nodes.size, graph.edges.size, file.length() / 1024)
        return true
    }

    private companion object {
        const val REFRESH_MS = 24 * 3_600_000L
        const val RECHECK_MS = 3_600_000L
        const val MAX_INTERRUPTED = 3
    }
}

/** The phone's copy of the song graph in its settings, at [path]: `GET`, `PUT` (on or off), `POST …/refresh`. For whoever [allowed] says. */
fun Route.graphCopyRoutes(path: String, store: GraphCopyStore?, allowed: suspend (ApplicationCall) -> Boolean) =
    route(path) {
        suspend fun ApplicationCall.store(): GraphCopyStore {
            if (!allowed(this)) throw ApiException(HttpStatusCode.Forbidden, ErrorCode.PERMISSION_DENIED, "Only the owner can change this")
            return store ?: throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, "Not on this host")
        }
        get { call.respond(call.store().status()) }
        put {
            val store = call.store()
            store.setEnabled(call.receive<GraphCopyStatus>().enabled)
            call.respond(store.status())
        }
        post("/refresh") {
            val store = call.store()
            store.refresh()
            call.respond(store.status())
        }
    }
