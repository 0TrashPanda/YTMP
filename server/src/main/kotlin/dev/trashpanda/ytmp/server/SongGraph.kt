package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.core.GraphGroups
import dev.trashpanda.ytmp.core.GraphLinks
import dev.trashpanda.ytmp.core.GraphRank
import dev.trashpanda.ytmp.core.RadioLinks
import dev.trashpanda.ytmp.core.SongMatch
import dev.trashpanda.ytmp.protocol.EdgeKind
import dev.trashpanda.ytmp.protocol.GraphBuildStatus
import dev.trashpanda.ytmp.protocol.GraphEdge
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphRows
import dev.trashpanda.ytmp.protocol.GraphFullNode
import dev.trashpanda.ytmp.protocol.GraphFullRadio
import dev.trashpanda.ytmp.protocol.GraphMap
import dev.trashpanda.ytmp.protocol.GraphMapGroup
import dev.trashpanda.ytmp.protocol.GraphMapNode
import dev.trashpanda.ytmp.protocol.GraphNode
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.GraphView
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.PlayReport
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.RadioHints
import dev.trashpanda.ytmp.protocol.RadioOptions
import dev.trashpanda.ytmp.protocol.RadioWay
import dev.trashpanda.ytmp.protocol.Song
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.lang.ref.SoftReference
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * The song graph (docs/features/music/history-and-recommendations.md#song-graph): which songs are
 * played after which, learned from the accounts' listening history (also imported from Google
 * Takeout), and which songs YouTube Music's radios put together. What it learns from is kept raw
 * (the `plays`, and every radio fetched in `radio_fetches`: when, how, as whom); the edges are
 * built from that and keep counts, and their weight is worked out when the graph is read, with
 * the account's [GraphTuning]. So the graph can be weighed and built again without fetching
 * anything ([rebuild]). See docs/implementation/storage.md#song-graph.
 */
class SongGraph(private val db: Database, private val clock: () -> Long = System::currentTimeMillis) {
    /** Rebuilds and learning from radios, off the caller's thread, one at a time. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "song-graph").apply { isDaemon = true } }
    private val rebuildPending = AtomicBoolean(false)

    /** A rebuild under way: what it does now, and how far it got in all (0–1). */
    private class Building(val startedAt: Long) {
        @Volatile var step = "Reading your listening"
        @Volatile var fraction = 0.0
    }
    @Volatile private var building: Building? = null
    @Volatile private var builtAt: Long? = null

    /** Whether the graph is being built again (or will be soon), and how far it got: the pages' progress bar. */
    fun buildStatus(): GraphBuildStatus {
        val b = building
        return GraphBuildStatus(building = b != null, waiting = rebuildPending.get(), step = b?.step, fraction = b?.fraction ?: 0.0, startedAt = b?.startedAt, builtAt = builtAt)
    }
    /** Radios learned lately (seed and account → when): a radio asked again isn't written again. */
    private val learnedRadios = ConcurrentHashMap<String, Long>()

    /** One song heard by an account, as far as the graph cares. */
    private class Heard(val song: Song, val playedAt: Long, val heardMs: Long, val skipped: Boolean, val roomCode: String, val shared: Boolean, val imported: Boolean)

    // --- learning from listening ----------------------------------------------------------

    /**
     * [accountId] heard [report], just added to their history: the song before it (in the same
     * room, not long before) gets an edge to it, in their graph and, once per play in a room
     * (several people hear it), in the server's.
     */
    @Synchronized
    fun played(accountId: String, report: PlayReport) = db.transaction { c ->
        kindNumbers.clear()
        val current = Heard(report.song, report.playedAt, report.heardMs, report.skipped, report.roomCode, report.shared, imported = false)
        // The songs before it, newest first: the one right before, and for "soon after" the two before that.
        val earlier = c.prepareStatement(
            "SELECT song, played_at, heard_ms, skipped, room_code, shared, import_id FROM plays WHERE account_id = ? AND played_at < ? ORDER BY played_at DESC LIMIT $NEAR_LISTEN",
        ).use {
            it.setString(1, accountId)
            it.setLong(2, report.playedAt)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toHeard()) } }
        }
        val chain = ArrayList<Heard>()
        for (h in earlier) if (inSession(h, chain.lastOrNull() ?: current)) chain += h else break
        val soon = soonAfter(chain.reversed(), current)
        for ((h, distance) in soon) {
            val from = node(c, h.song)
            val to = node(c, current.song)
            if (from != to) addNearEdge(c, Edge(from, to, if (current.imported) IMPORTED_NEAR else PERSONAL_NEAR, accountId), NearCounts.of(current, distance))
        }
        // Heard twice soon after each other now: that may confirm a one-off Takeout link.
        confirm(c, accountId, soon.map { (h, _) -> node(c, h.song) to node(c, current.song) })
        val before = earlier.firstOrNull() ?: return@transaction
        if (!follows(before, current)) return@transaction
        val othersHeardIt = c.prepareStatement("SELECT COUNT(*) FROM plays WHERE room_code = ? AND played_at = ? AND song_id = ? AND account_id <> ?").use {
            it.setString(1, report.roomCode.take(16))
            it.setLong(2, report.playedAt)
            it.setString(3, report.song.id.take(256))
            it.setString(4, accountId)
            it.executeQuery().use { rows -> rows.next() && rows.getInt(1) > 0 }
        }
        val from = node(c, before.song)
        val to = node(c, current.song)
        if (from == to) return@transaction
        val counts = counts(current)
        addEdge(c, Edge(from, to, PERSONAL, accountId), counts, current.playedAt)
        if (!othersHeardIt) addEdge(c, Edge(from, to, SERVER, ""), counts, current.playedAt)
    }

    /**
     * Builds the graph again from what it learned from (not the radios from before they were kept
     * raw): after deleting from the history, an import, or when the graph is new.
     */
    @Synchronized
    fun rebuild() {
        val b = Building(clock())
        building = b
        try {
            rebuild(b)
        } finally {
            building = null
            builtAt = clock()
            // Worked out again when next asked for; radios keep the groups from before till then.
            // Groups and maps made before are old now (MadeFrom.rebuilds); the maps go at once (deleted plays).
            madeFromNow = null
            maps.clear()
        }
    }

    /**
     * A link a rebuild found while reading the plays, by song (an index into [Found.songs]): made
     * into an edge between nodes when saving. [counted]: the play, for the server's edge (once per play in a room).
     */
    private class FoundLink(val from: Int, val to: Int, val account: String, val imported: Boolean, val counts: Counts, val counted: String?)
    private class FoundNear(val from: Int, val to: Int, val account: String, val imported: Boolean, val counts: NearCounts)

    /** What reading the plays found: the links, in the order they came, and the songs, each the first time it came. */
    private class Found {
        var plays = 0
        val songs = ArrayList<Song>()
        val index = HashMap<String, Int>()
        /** In the order they came: a [FoundLink] or a [FoundNear]. */
        val links = ArrayList<Any>()
        /** The nodes the songs already have (read with the plays). */
        val nodes = HashMap<Int, Int>()

        fun song(s: Song): Int = index.getOrPut(s.id) { songs.add(s); songs.size - 1 }
    }

    /**
     * Two parts. Reading every play and working out the links is most of the time: it reads on a
     * connection of its own ([Database.reading]), so logins, Home and radios go on meanwhile.
     * Only saving the links (the old ones go first) holds the database. New plays wait for the
     * whole rebuild ([recordPlay][AccountService.recordPlay] holds this graph), so none are missed.
     */
    private fun rebuild(b: Building) {
        val started = System.currentTimeMillis()
        val found = db.reading { r -> readLinks(r, b) }
        db.transaction { c -> saveLinks(c, b, found, started, saving = System.currentTimeMillis()) }
    }

    private fun readLinks(c: Connection, b: Building): Found {
        val total = c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM plays").use { if (it.next()) it.getInt(1) else 0 } }
        var plays = 0
        val f = Found()
        c.prepareStatement("SELECT account_id, song, played_at, heard_ms, skipped, room_code, shared, import_id FROM plays ORDER BY account_id, played_at").use { statement ->
            statement.executeQuery().use { rows ->
                var account: String? = null
                var before: Heard? = null
                // The last few songs of this listening session, oldest first.
                val chain = ArrayDeque<Heard>()
                while (rows.next()) {
                    plays++
                    // Reading the plays is the first third or so.
                    if (plays % PROGRESS_EVERY == 0) b.fraction = READ_SHARE * plays / total.coerceAtLeast(1)
                    val id = rows.getString("account_id")
                    val current = rows.toHeard()
                    if (id != account) {
                        account = id
                        before = null
                        chain.clear()
                    }
                    if (chain.isNotEmpty() && !inSession(chain.last(), current)) chain.clear()
                    for ((h, distance) in soonAfter(chain, current)) {
                        f.links += FoundNear(f.song(h.song), f.song(current.song), id, current.imported, NearCounts.of(current, distance))
                    }
                    chain.addLast(current)
                    if (chain.size > NEAR_LISTEN) chain.removeFirst()
                    val previous = before
                    before = current
                    if (previous == null || !follows(previous, current)) continue
                    val counted = if (current.imported) null else "${current.roomCode}|${current.playedAt}|${current.song.id}"
                    f.links += FoundLink(f.song(previous.song), f.song(current.song), id, current.imported, counts(current), counted)
                }
            }
        }
        // The nodes the songs have already (nearly all of them: each play made its song's).
        for ((i, song) in f.songs.withIndex()) nodeOf(c, song.id.take(256))?.let { f.nodes[i] = it }
        f.plays = plays
        return f
    }

    private fun saveLinks(c: Connection, b: Building, found: Found, started: Long, saving: Long) {
        kindNumbers.clear()
        c.prepareStatement("INSERT INTO settings (name, value) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET value = excluded.value").use {
            it.setString(1, REBUILDS_SETTING)
            it.setString(2, (rebuilds(c) + 1).toString())
            it.executeUpdate()
        }
        val radios = radios(c)
        forgetLinks(c, radios)
        b.step = "Saving what goes together"
        // Nodes made in the same order as before reading and saving were apart: the same numbers.
        val nodes = HashMap<Int, Int>()
        fun node(song: Int) = nodes.getOrPut(song) { found.nodes[song] ?: node(c, found.songs[song], update = false) }
        val edges = HashMap<Edge, Counts>()
        val near = HashMap<Edge, NearCounts>()
        // A play several accounts heard (same room, same start, same song) counts once for the server.
        val counted = HashSet<String>()
        for (link in found.links) {
            when (link) {
                is FoundNear -> {
                    val from = node(link.from)
                    val to = node(link.to)
                    if (from != to) near.merge(Edge(from, to, if (link.imported) IMPORTED_NEAR else PERSONAL_NEAR, link.account), link.counts, NearCounts::plus)
                }
                is FoundLink -> {
                    val from = node(link.from)
                    val to = node(link.to)
                    if (from == to) continue
                    edges.merge(Edge(from, to, if (link.imported) IMPORTED else PERSONAL, link.account), link.counts, Counts::plus)
                    // Everyone's imported links are each account's, added up when read (see [edges]).
                    if (link.counted != null && counted.add(link.counted)) edges.merge(Edge(from, to, SERVER, ""), link.counts, Counts::plus)
                }
            }
        }
        val toSave = (edges.size + near.size).coerceAtLeast(1)
        var saved = 0
        fun savedOne() {
            if (++saved % PROGRESS_EVERY == 0) b.fraction = READ_SHARE + SAVE_SHARE * saved / toSave
        }
        // One statement each, sent in batches: most of the time the database is held, otherwise.
        c.prepareStatement(ADD_EDGE).use { statement ->
            for ((edge, counts) in edges) {
                setEdge(c, statement, edge, counts, counts.lastAt)
                statement.addBatch()
                savedOne()
                if (saved % SAVE_BATCH == 0) statement.executeBatch()
            }
            statement.executeBatch()
        }
        c.prepareStatement(ADD_NEAR_EDGE).use { statement ->
            for ((edge, counts) in near) {
                setNearEdge(c, statement, edge, counts)
                statement.addBatch()
                savedOne()
                if (saved % SAVE_BATCH == 0) statement.executeBatch()
            }
            statement.executeBatch()
        }
        b.step = "Comparing with YouTube Music's radios"
        b.fraction = READ_SHARE + SAVE_SHARE
        confirmAll(c, radios)
        val now = System.currentTimeMillis()
        log.info("Song graph built from {} plays: {} edges and {} soon after, in {} ms (the database waited {} ms of it)", found.plays, edges.size, near.size, now - started, now - saving)
    }

    /** Before building them again: all links go, but those from radios from before they were kept, that none of [radios] made since. */
    private fun forgetLinks(c: Connection, radios: RadioLinks) {
        val kinds = kinds(c)
        c.createStatement().use { s ->
            s.executeUpdate("DELETE FROM song_edges WHERE kind NOT IN (${kinds.numbers { it.scope == YTM || it.scope == YTM_ACCOUNT }}) OR seen > 0")
            val again = s.executeQuery("SELECT from_song, to_song, kind FROM song_edges").use { rows ->
                buildList { while (rows.next()) if (radios.has(rows.getInt(1), rows.getInt(2), false, kinds.getValue(rows.getInt(3)).account)) add(Triple(rows.getInt(1), rows.getInt(2), rows.getInt(3))) }
            }
            for ((from, to, kind) in again) s.executeUpdate("DELETE FROM song_edges WHERE from_song = $from AND to_song = $to AND kind = $kind")
        }
    }

    /**
     * Takeout links that happened once are only "confirmed" (count fully) when a YouTube Music
     * radio also puts the two songs together, or they were heard soon after each other twice: a
     * one-off from metal to lo-fi rarely is. This does it for all of them.
     */
    private fun confirmAll(c: Connection, radios: RadioLinks) {
        val kinds = kinds(c)
        c.createStatement().use { s ->
            for ((imported, kind) in kinds) if (kind.scope == IMPORTED) s.executeUpdate(confirmSql(kinds, kind.account, "kind = $imported", "song_edges.from_song", "song_edges.to_song"))
            val together = s.executeQuery("SELECT from_song, to_song, kind FROM song_edges WHERE confirmed = 0 AND kind IN (${kinds.numbers { it.scope == IMPORTED }})").use { rows ->
                buildList { while (rows.next()) if (radios.together(rows.getInt(1), rows.getInt(2))) add(Triple(rows.getInt(1), rows.getInt(2), rows.getInt(3))) }
            }
            c.prepareStatement("UPDATE song_edges SET confirmed = 1 WHERE from_song = ? AND to_song = ? AND kind = ?").use {
                for ((from, to, kind) in together) {
                    it.setInt(1, from)
                    it.setInt(2, to)
                    it.setInt(3, kind)
                    it.executeUpdate()
                }
            }
        }
    }

    /** The same for [pairs] of songs just heard soon after each other by [account]. */
    private fun confirm(c: Connection, account: String, pairs: Collection<Pair<Int, Int>>) {
        if (pairs.isEmpty()) return
        val kinds = kinds(c)
        val imported = kinds.numbers { it.scope == IMPORTED && it.account == account }
        c.createStatement().use { s ->
            for ((a, b) in pairs) for ((from, to) in listOf(a to b, b to a)) {
                s.executeUpdate(confirmSql(kinds, account, "from_song = $from AND to_song = $to AND kind IN ($imported)", "$from", "$to"))
            }
        }
    }

    /** Confirms [account]'s Takeout links [which], from [from] to [to], that an older radio (no longer kept) or listening puts together too. */
    private fun confirmSql(kinds: Map<Int, Kind>, account: String, which: String, from: String, to: String): String {
        val radios = kinds.numbers { it.scope == YTM || it.scope == YTM_ACCOUNT || it.scope == RADIO_NEAR }
        val near = kinds.numbers { (it.scope == PERSONAL_NEAR || it.scope == IMPORTED_NEAR) && it.account == account }
        return """UPDATE song_edges SET confirmed = 1 WHERE confirmed = 0 AND $which AND EXISTS (
            SELECT 1 FROM song_edges r WHERE (r.kind IN ($radios) OR (r.kind IN ($near) AND r.seen >= 2))
            AND ((r.from_song = $from AND r.to_song = $to) OR (r.from_song = $to AND r.to_song = $from)))"""
    }

    /** [rebuild], soon and off this thread (deleting a lot from the history at once asks just once). */
    fun rebuildSoon() {
        if (rebuildPending.compareAndSet(false, true)) {
            worker.execute {
                rebuildPending.set(false)
                runCatching { rebuild() }.onFailure { log.warn("Couldn't rebuild the song graph", it) }
            }
        }
    }

    /** Builds the graph from the history when it's new (or its format changed), off this thread. */
    fun buildIfNeeded(accounts: Accounts) {
        worker.execute {
            if (accounts.setting(VERSION_SETTING) == VERSION.toString()) return@execute
            runCatching {
                rebuild()
                accounts.setSetting(VERSION_SETTING, VERSION.toString())
            }.onFailure { log.warn("Couldn't build the song graph", it) }
        }
    }

    // --- learning from YouTube Music ------------------------------------------------------

    /**
     * A radio YouTube Music made from [seedSongId] (it may start with the seed), as [accountId]
     * (their sign-in; null: without an account), fetched [way]: kept as it is, and edges from the
     * seed to its songs, ranked by their place in it. [reportedBy]: the account whose phone sent
     * it (null: this server fetched it). Written off this thread.
     */
    fun learnRadio(seedSongId: String, songs: List<Song>, accountId: String? = null, way: RadioWay = RadioWay.ROOM, reportedBy: String? = null) {
        val now = clock()
        val key = "$seedSongId|${accountId.orEmpty()}"
        val last = learnedRadios[key]
        // The radio crawl always keeps what it fetched: it asks again only when it's time to.
        if (way != RadioWay.CRAWL && last != null && now - last < RADIO_RELEARN_MS) return
        if (learnedRadios.size > 5_000) learnedRadios.clear()
        learnedRadios[key] = now
        val music = songs.filter { it.podcast == null && it.id != seedSongId }.take(MAX_RADIO_SONGS)
        if (music.isEmpty()) return
        worker.execute {
            runCatching {
                synchronized(this) {
                    db.transaction { c ->
                        kindNumbers.clear()
                        // A seed the graph doesn't know yet (only its ID): the radio is kept, its edges come once it does.
                        val seed = songs.firstOrNull { it.id == seedSongId }?.let { node(c, it) } ?: nodeOf(c, seedSongId)
                        val sourceIds = music.map { song -> song.id.take(256).also { node(c, song) } }
                        c.prepareStatement("INSERT INTO radio_fetches (id, seed, fetched_at, way, account_id, reported_by, songs) VALUES (?, ?, ?, ?, ?, ?, ?)").use {
                            it.setString(1, Ids.random(16))
                            it.setString(2, seedSongId.take(256))
                            it.setLong(3, now)
                            it.setString(4, way.name.lowercase())
                            it.setString(5, accountId.orEmpty())
                            it.setString(6, reportedBy.orEmpty())
                            it.setBytes(7, RadioSongs.pack(sourceIds) { id -> number(c, id) })
                            it.executeUpdate()
                        }
                        // Its links are worked out from the radio when asked for (KeptRadios).
                        confirmTogether(c, RadioLinks.pairs(RadioLinks.Radio(seed ?: -1, accountId.orEmpty(), now, IntArray(music.size) { nodeOf(c, music[it].id) ?: -1 })))
                    }
                }
            }.onFailure { log.warn("Couldn't learn from a radio: {}", it.message) }
        }
    }

    /** Confirms everyone's Takeout links between [pairs] of songs a new radio puts together (see [confirmAll]). */
    private fun confirmTogether(c: Connection, pairs: Collection<Pair<Int, Int>>) {
        val imported = kinds(c).numbers { it.scope == IMPORTED }
        c.prepareStatement("UPDATE song_edges SET confirmed = 1 WHERE confirmed = 0 AND kind IN ($imported) AND from_song = ? AND to_song = ?").use {
            for ((a, b) in pairs) for ((from, to) in listOf(a to b, b to a)) {
                it.setInt(1, from)
                it.setInt(2, to)
                it.executeUpdate()
            }
        }
    }

    /** When each of [seeds] last had a radio fetched without an account (the radio crawl). */
    fun lastFetched(seeds: Collection<String>): Map<String, Long> = db.use { c ->
        val out = HashMap<String, Long>()
        c.prepareStatement("SELECT seed, MAX(fetched_at) FROM radio_fetches WHERE account_id = '' GROUP BY seed").use {
            it.executeQuery().use { rows -> while (rows.next()) out[rows.getString(1)] = rows.getLong(2) }
        }
        out.filterKeys { it in seeds }
    }

    /** Waits until what's queued off the caller's thread ([learnRadio], [rebuildSoon]) is done. For tests. */
    internal fun awaitIdle() {
        worker.submit {}.get()
    }

    // --- reading --------------------------------------------------------------------------

    /**
     * Songs that go with [seedSongId], best first: its neighbours in the graph of [accountId]
     * (null: only the server's and YouTube Music's), as far as [use] allows, weighed with
     * [tuning], and their neighbours (weaker). Each in the seed's source when the graph knows it
     * there (a local file stays local).
     */
    fun similar(
        seedSongId: String,
        accountId: String?,
        use: HistoryRadio = HistoryRadio.ALL,
        limit: Int = SIMILAR_LIMIT,
        tuning: GraphTuning = GraphTuning(),
    ): List<Song> = db.use { c -> similar(c, seedSongId, accountId, use, limit, tuning) }

    private fun similar(c: Connection, seedSongId: String, accountId: String?, use: HistoryRadio, limit: Int, tuning: GraphTuning): List<Song> {
        val seed = nodeOf(c, seedSongId) ?: return emptyList()
        val ranked = ranked(c, seed, accountId, use, tuning).take(limit * 2)
        return songs(c, ranked, prefer = seedSongId.substringBefore(':')).filter { it.id != seedSongId }.take(limit)
    }

    /**
     * The whole graph as [accountId] sees it (their own links, everyone's, YouTube Music's), for a
     * phone's copy ([GraphFull]): every song with its versions, title-and-artist key and length.
     * With YouTube Music's radios rather than the links they make ([GraphLinks] adds those).
     */
    fun full(accountId: String?, use: HistoryRadio, tuning: GraphTuning): GraphFull = synchronized(copies) {
        // One at a time, and asked again soon it's the same one: making it takes seconds and a lot of memory.
        val key = "${accountId.orEmpty()}|${variant(use, tuning)}"
        val now = System.currentTimeMillis()
        copies[key]?.let { (at, kept) -> kept.get()?.takeIf { now - at < COPY_KEPT_MS && copyStillGood(it.version, use, tuning) } }?.let { return it }
        val groupOf = groupsNow(accountId, use, tuning)
        val made = db.use { c -> full(c, accountId, use, tuning, groupOf) }
        if (copies.size >= MAX_KEPT_COPIES) copies.clear()
        copies[key] = now to SoftReference(made)
        return made
    }

    /** The last copies made for phones and computers, by account and variant (when; let go when memory runs out). */
    private val copies = HashMap<String, Pair<Long, SoftReference<GraphFull>>>()

    /** The phone's copy's [GraphFull.version]: what the graph is made from, and how it's weighed. */
    fun copyVersion(use: HistoryRadio, tuning: GraphTuning) = "${madeFrom()}/${variant(use, tuning)}"

    /** Whether a phone's copy of [known] version is still about the same as the graph now. */
    fun copyStillGood(known: String, use: HistoryRadio, tuning: GraphTuning): Boolean {
        val (made, variant) = known.split('/', limit = 2).takeIf { it.size == 2 } ?: return false
        return variant == variant(use, tuning) && MadeFrom.parse(made)?.stillFor(madeFrom()) == true
    }

    private fun full(c: Connection, accountId: String?, use: HistoryRadio, tuning: GraphTuning, groupOf: Map<Int, Int>): GraphFull {
        val edges = edges(c, null, accountId, use, both = false, radios = false)
        val radios = radios(c).radios.filter { it.account.isEmpty() || it.account == accountId }
        val used = BitSet()
        for (e in edges) {
            used.set(e.from)
            used.set(e.to)
        }
        for (r in radios) for ((a, b) in RadioLinks.pairs(r)) {
            used.set(a)
            used.set(b)
        }
        // The order links are in ([edges]).
        if (!used.isEmpty) name(c, used.length() - 1)
        val place = names.place
        val sources = HashMap<Int, MutableList<String>>()
        c.createStatement().use { s -> s.executeQuery("SELECT source_id, song FROM song_sources").use { rows -> while (rows.next()) if (used[rows.getInt(2)]) sources.getOrPut(rows.getInt(2)) { mutableListOf() } += rows.getString(1) } }
        val nodes = ArrayList<GraphFullNode>()
        val index = IntArray(used.length()) { -1 }
        c.createStatement().use { s ->
            s.executeQuery("SELECT n, match_key, duration_ms FROM songs ORDER BY n").use { rows ->
                while (rows.next()) {
                    val id = rows.getInt(1)
                    if (!used[id]) continue
                    index[id] = nodes.size
                    nodes += GraphFullNode(sources[id].orEmpty(), rows.getString(2), rows.getLong(3))
                }
            }
        }
        val kinds = EdgeKind.entries
        val groups = IntArray(nodes.size) { -1 }.also { g -> index.forEachIndexed { id, i -> if (i >= 0) g[i] = groupOf[id] ?: -1 } }
        fun indexOf(song: Int) = if (song in index.indices) index[song] else -1
        val order = IntArray(nodes.size)
        index.indices.filter { index[it] >= 0 }.sortedBy { place[it] }.forEachIndexed { i, song -> order[index[song]] = i }
        return GraphFull(
            now = clock(),
            tuning = tuning,
            use = use,
            nodes = nodes,
            groups = groups.toList(),
            version = copyVersion(use, tuning),
            radios = radios.map { r -> GraphFullRadio(indexOf(r.seed), r.account.isNotEmpty(), r.at, r.placed.map(::indexOf)) },
            order = order.toList(),
            edges = GraphRows().also { rows ->
                for (e in edges) {
                    val from = index[e.from]
                    val to = index[e.to]
                    if (from < 0 || to < 0) continue
                    rows.add(
                        longArrayOf(
                            from.toLong(), to.toLong(), kinds.indexOf(kindOf(e.scope)).toLong(), e.solo.toLong(), e.shared.toLong(), e.skips.toLong(),
                            e.seen.toLong(), (e.ytmRank ?: -1).toLong(), e.rankSum.toLong(), e.updatedAt, if (e.confirmed) 1L else 0L,
                        ),
                    )
                }
            },
        )
    }

    /** The nodes that go with [seed], best first ([GraphRank.rank]: a walk from it, its group first). */
    private fun ranked(c: Connection, seed: Int, accountId: String?, use: HistoryRadio, tuning: GraphTuning): List<Int> {
        // The walk knows songs by their IDs.
        val numbers = hashMapOf(name(c, seed) to seed)
        fun named(song: Int) = name(c, song).also { numbers[it] = song }
        val group = groupsFor(accountId, use, tuning)
        return GraphRank.rank(
            name(c, seed),
            { songs -> edges(c, songs.map(numbers::getValue), accountId, use, both = true).map { it.toGraphEdge(named(it.from), named(it.to)) } },
            use, tuning, clock(), group?.let { of -> { id: String -> of(numbers.getValue(id)) } },
        ).map(numbers::getValue)
    }

    /**
     * What the graph says about a radio from [seed] for [accountId]: its songs, and of those and
     * [candidates] (YouTube Music's radio) which they heard and which to leave out ([RadioOptions]).
     */
    fun hints(seed: String, accountId: String?, candidates: List<String>, options: RadioOptions, use: HistoryRadio, tuning: GraphTuning, limit: Int): RadioHints = db.use { c ->
        val similar = similar(c, seed, accountId?.takeIf { options.myTaste && use != HistoryRadio.OFF }, use, limit, tuning)
        if (accountId == null) return@use RadioHints(similar)
        val ids = (candidates + similar.map { it.id }).distinct().take(MAX_HINT_SONGS)
        val stats = playStats(c, accountId, ids)
        val now = clock()
        val avoid = stats.filter { (_, s) ->
            (options.leaveOutSkipped && s.skips >= 2 && s.skips > s.plays - s.skips) ||
                (options.recentHours > 0 && now - s.lastAt < options.recentHours * 3_600_000L)
        }.keys
        RadioHints(similar, heard = stats.filterValues { it.plays > it.skips }.keys.toList(), avoid = avoid.toList())
    }

    private class PlayStats(var plays: Int = 0, var skips: Int = 0, var lastAt: Long = 0)

    /** How often [accountId] played and skipped each of [songIds] (also as the same song from another source). */
    private fun playStats(c: Connection, accountId: String, songIds: List<String>): Map<String, PlayStats> {
        if (songIds.isEmpty()) return emptyMap()
        // The sources of the same songs: a local file heard counts for its YouTube Music song too.
        val nodeOfSource = HashMap<String, Int>()
        inList(c, "SELECT source_id, song FROM song_sources WHERE source_id", songIds) { nodeOfSource[it.getString(1)] = it.getInt(2) }
        val sourcesOfNode = HashMap<Int, MutableList<String>>()
        inList(c, "SELECT source_id, song FROM song_sources WHERE song", nodeOfSource.values.distinct()) {
            sourcesOfNode.getOrPut(it.getInt(2)) { mutableListOf() } += it.getString(1)
        }
        val all = (songIds + sourcesOfNode.values.flatten()).distinct()
        val bySource = HashMap<String, PlayStats>()
        c.prepareStatement(
            "SELECT song_id, COUNT(*), SUM(CASE WHEN skipped THEN 1 ELSE 0 END), MAX(played_at) FROM plays WHERE account_id = ? AND song_id IN (${all.joinToString(", ") { "?" }}) GROUP BY song_id",
        ).use {
            it.setString(1, accountId)
            all.forEachIndexed { i, id -> it.setString(i + 2, id) }
            it.executeQuery().use { rows -> while (rows.next()) bySource[rows.getString(1)] = PlayStats(rows.getInt(2), rows.getInt(3), rows.getLong(4)) }
        }
        return songIds.mapNotNull { id ->
            val versions = nodeOfSource[id]?.let { sourcesOfNode[it] } ?: listOf(id)
            val stats = versions.mapNotNull(bySource::get)
            if (stats.isEmpty()) null
            else id to PlayStats(stats.sumOf { it.plays }, stats.sumOf { it.skips }, stats.maxOf { it.lastAt })
        }.toMap()
    }

    /**
     * The graph as [accountId] sees it, for the graph view: around [seedSongId] (its neighbours
     * and theirs), or without one their most played songs and the edges between them. Raw counts:
     * the page weighs them with the sliders.
     */
    fun view(accountId: String, seedSongId: String?, tuning: GraphTuning, use: HistoryRadio = HistoryRadio.ALL): GraphView = db.use { c ->
        val now = clock()
        val seed = seedSongId?.let { nodeOf(c, it) }
        val nodes: List<Int>
        val edges: List<StoredEdge>
        if (seed != null) {
            val first = edges(c, listOf(seed), accountId, use, both = true)
            val score = HashMap<Int, Double>()
            for (e in first) score.merge(if (e.from == seed) e.to else e.from, weight(e, use, tuning, now), Double::plus)
            val near = score.entries.sortedByDescending { it.value }.take(VIEW_NEIGHBOURS).map { it.key }
            val second = edges(c, near.take(VIEW_SECOND_FROM), accountId, use, both = false)
            val score2 = HashMap<Int, Double>()
            for (e in second) if (e.to != seed && e.to !in near) score2.merge(e.to, weight(e, use, tuning, now), Double::plus)
            val far = score2.entries.sortedByDescending { it.value }.take(VIEW_SECOND).map { it.key }
            nodes = listOf(seed) + near + far
            val keep = nodes.toSet()
            edges = (first + second).filter { it.from in keep && it.to in keep }
        } else {
            val top = mostPlayed(c, accountId, VIEW_TOP)
            nodes = top
            val keep = top.toSet()
            edges = edges(c, top, accountId, use, both = false).filter { it.to in keep }
        }
        val songs = nodeSongs(c, nodes)
        val plays = nodePlays(c, accountId, nodes)
        val group = groupsFor(accountId, use, tuning)
        GraphView(
            seed = seed?.let { name(c, it) },
            nodes = nodes.mapNotNull { n -> songs[n]?.let { (song, sources) -> GraphNode(name(c, n), song, plays[n] ?: 0, sources.any { it.startsWith("local:") }, sources, group?.invoke(n)) } },
            edges = edges.distinctBy { listOf(it.from, it.to, it.scope) }.map { it.toGraphEdge(name(c, it.from), name(c, it.to)) },
            tuning = tuning,
            now = now,
        )
    }

    /** [accountId]'s most played songs (nodes), most first. */
    private fun mostPlayed(c: Connection, accountId: String, limit: Int): List<Int> {
        val counts = HashMap<String, Int>()
        c.prepareStatement("SELECT song_id, COUNT(*) FROM plays WHERE account_id = ? AND skipped = ? GROUP BY song_id").use {
            it.setString(1, accountId)
            it.setBoolean(2, false)
            it.executeQuery().use { rows -> while (rows.next()) counts[rows.getString(1)] = rows.getInt(2) }
        }
        val byNode = HashMap<Int, Int>()
        val top = counts.entries.sortedByDescending { it.value }.take(limit * 3)
        val nodes = HashMap<String, Int>()
        inList(c, "SELECT source_id, song FROM song_sources WHERE source_id", top.map { it.key }) { nodes[it.getString(1)] = it.getInt(2) }
        for ((source, n) in top) nodes[source]?.let { byNode.merge(it, n, Int::plus) }
        return byNode.entries.sortedByDescending { it.value }.take(limit).map { it.key }
    }

    /** How often [accountId] heard each of [nodes] (any of its sources). */
    private fun nodePlays(c: Connection, accountId: String, nodes: List<Int>): Map<Int, Int> {
        val sources = HashMap<String, Int>()
        inList(c, "SELECT source_id, song FROM song_sources WHERE song", nodes) { sources[it.getString(1)] = it.getInt(2) }
        if (sources.isEmpty()) return emptyMap()
        val out = HashMap<Int, Int>()
        c.prepareStatement("SELECT song_id, COUNT(*) FROM plays WHERE account_id = ? AND song_id IN (${sources.keys.joinToString(", ") { "?" }}) GROUP BY song_id").use {
            it.setString(1, accountId)
            sources.keys.forEachIndexed { i, s -> it.setString(i + 2, s) }
            it.executeQuery().use { rows -> while (rows.next()) sources[rows.getString(1)]?.let { n -> out.merge(n, rows.getInt(2), Int::plus) } }
        }
        return out
    }

    /** A song for each node (YouTube Music's version with a cover first), and all its versions' IDs. */
    private fun nodeSongs(c: Connection, nodes: List<Int>): Map<Int, Pair<Song, List<String>>> {
        val versions = HashMap<Int, MutableList<Song>>()
        inList(c, "SELECT song, source_id, data FROM song_sources WHERE song", nodes) { rows ->
            runCatching { packed.unpack(c, rows.getString(2), rows.getBytes(3)) }.getOrNull()
                ?.let { versions.getOrPut(rows.getInt(1)) { mutableListOf() } += it }
        }
        return versions.mapValues { (_, songs) ->
            val best = songs.firstOrNull { it.id.startsWith("ytm:") && it.thumbnails.isNotEmpty() }
                ?: songs.firstOrNull { it.thumbnails.isNotEmpty() } ?: songs.firstOrNull { it.id.startsWith("ytm:") } ?: songs.first()
            best to songs.map { it.id }
        }
    }

    // --- groups and the whole-graph view ---------------------------------------------------

    /**
     * The whole graph as [accountId] sees it, one link per pair of songs (nodes in order), with
     * how much it counts from each part: their own listening ([mine], as [use] allows), everyone
     * else's own ([others]: not the server's links, which hold [accountId]'s plays again) and
     * YouTube Music's radios. Old plays count as much as new ones: it's all your music.
     */
    private class PartLinks(val nodes: List<Int>, val from: IntArray, val to: IntArray, val mine: DoubleArray, val others: DoubleArray, val radios: DoubleArray) {
        val total = DoubleArray(from.size) { mine[it] + others[it] + radios[it] }
    }

    private fun partLinks(c: Connection, accountId: String?, use: HistoryRadio, tuning: GraphTuning): PartLinks {
        val now = clock()
        val t = tuning.copy(halfLifeDays = 0.0)
        val own = setOf(PERSONAL, PERSONAL_NEAR, IMPORTED, IMPORTED_NEAR)
        val sums = HashMap<Pair<Int, Int>, DoubleArray>()
        eachLink(c, null, false, listOfNotNull("", accountId), { it.scope != SERVER }) { e, account ->
            val part = when {
                e.scope in own -> if (account != accountId) 1 else if (use != HistoryRadio.OFF) 0 else return@eachLink
                account.isEmpty() || account == accountId -> 2
                else -> return@eachLink
            }
            if (e.from != e.to) sums.getOrPut(if (name(c, e.from) < name(c, e.to)) e.from to e.to else e.to to e.from) { DoubleArray(3) }[part] += weight(e, use, t, now)
        }
        // A part that counts less than nothing (skipped more than heard) adds nothing.
        sums.values.forEach { w -> for (k in 0 until 3) if (w[k] < 0) w[k] = 0.0 }
        sums.values.removeIf { it.sum() <= 0 }
        val nodes = sums.keys.flatMap { listOf(it.first, it.second) }.distinct().sortedBy { name(c, it) }
        val index = nodes.withIndex().associate { it.value to it.index }
        val list = sums.entries.sortedWith(compareBy({ index.getValue(it.key.first) }, { index.getValue(it.key.second) }))
        return PartLinks(
            nodes,
            IntArray(list.size) { index.getValue(list[it].key.first) },
            IntArray(list.size) { index.getValue(list[it].key.second) },
            DoubleArray(list.size) { list[it].value[0] },
            DoubleArray(list.size) { list[it].value[1] },
            DoubleArray(list.size) { list[it].value[2] },
        )
    }

    /** Each node's group (0: the biggest), from all of [accountId]'s graph ([partLinks]): the same as the whole-graph view's. */
    private fun findGroups(c: Connection, accountId: String?, use: HistoryRadio, tuning: GraphTuning): Map<Int, Int> {
        val links = partLinks(c, accountId, use, tuning)
        val group = GraphGroups.find(links.nodes.size, links.from, links.to, links.total)
        return links.nodes.withIndex().associate { it.value to group[it.index] }
    }

    /**
     * What the graph is made from: how many full rebuilds it had, and how many plays and radios
     * it learned from. Groups and maps made from about the same ([stillFor]) are still good.
     */
    data class MadeFrom(val rebuilds: Int, val learned: Long) {
        /** Nothing rebuilt since, and at most 2% (or 50) more plays and radios: still the same graph, as far as groups go. */
        fun stillFor(now: MadeFrom) = now.rebuilds == rebuilds && now.learned >= learned && now.learned <= learned + max(MIN_CHANGE, learned / CHANGE_SHARE)

        override fun toString() = "$rebuilds:$learned"

        companion object {
            fun parse(text: String): MadeFrom? {
                val (r, l) = text.split(':').takeIf { it.size == 2 } ?: return null
                return MadeFrom(r.toIntOrNull() ?: return null, l.toLongOrNull() ?: return null)
            }
        }
    }

    private fun rebuilds(c: Connection): Int =
        c.prepareStatement("SELECT value FROM settings WHERE name = ?").use {
            it.setString(1, REBUILDS_SETTING)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1).toIntOrNull() ?: 0 else 0 }
        }

    /** Counted at most every few minutes (radios ask often). */
    @Volatile private var madeFromNow: Pair<Long, MadeFrom>? = null

    /** What the graph is made from now. */
    fun madeFrom(c: Connection? = null): MadeFrom {
        madeFromNow?.takeIf { System.currentTimeMillis() - it.first < MADE_FROM_RECOUNT_MS }?.let { return it.second }
        fun count(c: Connection) = MadeFrom(
            rebuilds(c),
            c.createStatement().use { st -> st.executeQuery("SELECT (SELECT COUNT(*) FROM plays) + (SELECT COUNT(*) FROM radio_fetches)").use { if (it.next()) it.getLong(1) else 0 } },
        )
        val made = if (c != null) count(c) else db.use(::count)
        madeFromNow = System.currentTimeMillis() to made
        return made
    }

    private class Groups(val madeFrom: MadeFrom, val of: Map<Int, Int>)
    private val groups = ConcurrentHashMap<String, Groups>()
    private val groupsPending = ConcurrentHashMap.newKeySet<String>()

    /** Groups differ by how they're found ([GraphGroups.VERSION]) and how the graph is weighed: the history setting and the tuning (not how fast plays fade: groups don't). */
    private fun variant(use: HistoryRadio, tuning: GraphTuning) = "${GraphGroups.VERSION}|${use.name}|${tuning.copy(halfLifeDays = 0.0).hashCode()}"

    /**
     * The groups radios use for [accountId] (null: everyone's and YouTube Music's graph only).
     * Kept in the database; when the graph changed since ([MadeFrom.stillFor]) they're worked
     * out again off this thread, and till then the ones from before count (or none).
     */
    private fun groupsFor(accountId: String?, use: HistoryRadio, tuning: GraphTuning, c: Connection? = null): ((Int) -> Int?)? {
        val account = accountId.orEmpty()
        val variant = variant(use, tuning)
        val key = "$account|$variant"
        val have = groups[key] ?: (if (c != null) loadGroups(c, account, variant) else db.use { loadGroups(it, account, variant) })?.also { groups[key] = it }
        if ((have == null || !have.madeFrom.stillFor(madeFrom(c))) && groupsPending.add(key)) {
            worker.execute {
                try {
                    makeGroups(accountId, use, tuning)
                } catch (e: Exception) {
                    log.warn("Couldn't find the song graph's groups", e)
                } finally {
                    groupsPending.remove(key)
                }
            }
        }
        return have?.of?.let { m -> { song: Int -> m[song] } }
    }

    /** Works out [accountId]'s groups and keeps them (also in the database). */
    private fun makeGroups(accountId: String?, use: HistoryRadio, tuning: GraphTuning): Groups {
        val started = System.currentTimeMillis()
        val account = accountId.orEmpty()
        val variant = variant(use, tuning)
        val made = db.use { c ->
            val from = madeFrom(c)
            val found = findGroups(c, accountId, use, tuning)
            saveGroups(account, variant, from, found)
            Groups(from, found)
        }
        groups["$account|$variant"] = made
        log.info("Song graph groups for {}: {} songs, {} groups, in {} ms", accountId ?: "everyone", made.of.size, made.of.values.distinct().size, System.currentTimeMillis() - started)
        return made
    }

    private fun loadGroups(c: Connection, account: String, variant: String): Groups? =
        c.prepareStatement("SELECT made_from, song_groups FROM graph_groups WHERE account_id = ? AND variant = ?").use {
            it.setString(1, account)
            it.setString(2, variant)
            it.executeQuery().use { rows ->
                val from = (if (rows.next()) MadeFrom.parse(rows.getString(1)) else null) ?: return null
                val of = HashMap<Int, Int>()
                rows.getString(2).splitToSequence(',').forEachIndexed { i, group -> group.toIntOrNull()?.takeIf { g -> g >= 0 }?.let { g -> of[i + 1] = g } }
                Groups(from, of)
            }
        }

    /** Keeps [groups] as [account]'s only ones (the ones of another way of weighing go): each song's in order, from the first, -1 for none. */
    private fun saveGroups(account: String, variant: String, from: MadeFrom, groups: Map<Int, Int>) = db.use { c ->
        c.prepareStatement(
            """INSERT INTO graph_groups (account_id, variant, made_from, made_at, song_groups) VALUES (?, ?, ?, ?, ?)
               ON CONFLICT (account_id) DO UPDATE SET variant = excluded.variant, made_from = excluded.made_from, made_at = excluded.made_at, song_groups = excluded.song_groups""",
        ).use {
            it.setString(1, account)
            it.setString(2, variant)
            it.setString(3, from.toString())
            it.setLong(4, clock())
            it.setString(5, (1..(groups.keys.maxOrNull() ?: 0)).joinToString(",") { song -> (groups[song] ?: -1).toString() })
            it.executeUpdate()
        }
    }

    /** Works out the radios' groups for [accountId] now, also when nothing changed (tests). */
    fun findGroupsNow(accountId: String?, use: HistoryRadio = HistoryRadio.ALL, tuning: GraphTuning = GraphTuning()) {
        madeFromNow = null
        makeGroups(accountId, use, tuning)
    }

    /** [accountId]'s groups as they are now: kept ones still good, else worked out now (the phone's copy, once a day). */
    fun groupsNow(accountId: String?, use: HistoryRadio, tuning: GraphTuning): Map<Int, Int> {
        val key = "${accountId.orEmpty()}|${variant(use, tuning)}"
        val have = groups[key] ?: db.use { loadGroups(it, accountId.orEmpty(), variant(use, tuning)) }
        if (have != null && have.madeFrom.stillFor(madeFrom())) return have.of.also { groups[key] = have }
        return makeGroups(accountId, use, tuning).of
    }

    /** The parts of the whole graph a map can be laid out and grouped by. */
    enum class MapPart { MINE, OTHERS, RADIOS }

    /** Softly held: maps are big, and when memory runs out they go first (made again when asked for). */
    private class Kept(map: GraphMap, val madeFrom: MadeFrom) {
        private val ref = SoftReference(map)
        val map: GraphMap? get() = ref.get()
    }
    private val maps = ConcurrentHashMap<String, Kept>()
    private val mapLock = Any()

    /** Where each account's songs were on its last map (by node): a new map starts from there, so it doesn't jump around. */
    private val places = ConcurrentHashMap<String, Map<Int, Pair<Double, Double>>>()

    /**
     * The whole graph as [accountId] sees it ([partLinks]), laid out and in groups ([GraphLayout],
     * [GraphGroups]). Made when asked for, and kept as long as the graph is about the same
     * ([MadeFrom.stillFor]): it's seldom looked at, and laying out 10,000 songs takes seconds.
     */
    fun map(accountId: String, tuning: GraphTuning, use: HistoryRadio = HistoryRadio.ALL, by: Set<MapPart> = MapPart.entries.toSet()): GraphMap {
        val key = "$accountId|${variant(use, tuning)}|${by.sorted()}"
        fun kept() = maps[key]?.takeIf { it.madeFrom.stillFor(madeFrom()) }?.map
        kept()?.let { return it }
        synchronized(mapLock) {
            kept()?.let { return it }
            val started = System.currentTimeMillis()
            val from = madeFrom()
            val made = makeMap(accountId, tuning, use, by)
            if (maps.size >= MAX_KEPT_MAPS) maps.clear()
            maps[key] = Kept(made, from)
            log.info("Whole song graph for {} (by {}): {} songs, {} links, {} groups, in {} ms", accountId, by.joinToString(), made.nodes.size, made.from.size, made.groups.size, System.currentTimeMillis() - started)
            return made
        }
    }

    private fun makeMap(accountId: String, tuning: GraphTuning, use: HistoryRadio, by: Set<MapPart>): GraphMap {
        val started = System.currentTimeMillis()
        val (links, songs, plays) = db.use { c ->
            val links = partLinks(c, accountId, use, tuning)
            Triple(links, nodeSongs(c, links.nodes), firstPlays(c, accountId, links.nodes))
        }
        val n = links.nodes.size
        val read = System.currentTimeMillis()
        // Placed and grouped by the links of [by] only (the songs and links sent are all of them).
        val all = by.size == MapPart.entries.size
        val counted = DoubleArray(links.from.size) {
            (if (MapPart.MINE in by) links.mine[it] else 0.0) + (if (MapPart.OTHERS in by) links.others[it] else 0.0) + (if (MapPart.RADIOS in by) links.radios[it] else 0.0)
        }
        val keep = counted.indices.filter { counted[it] > 0 }
        // Only songs with such a link are placed and grouped: the others would push the rest
        // around without anything to pull them; they stay where they were, in one group of no-ones.
        val active = BooleanArray(n)
        for (k in keep) {
            active[links.from[k]] = true
            active[links.to[k]] = true
        }
        val sub = IntArray(n) { -1 }
        var m = 0
        for (i in 0 until n) if (active[i]) sub[i] = m++
        val from = IntArray(keep.size) { sub[links.from[keep[it]]] }
        val to = IntArray(keep.size) { sub[links.to[keep[it]]] }
        val weight = DoubleArray(keep.size) { counted[keep[it]] }
        val subGroup = GraphGroups.find(m, from, to, weight)
        val grouped = System.currentTimeMillis()
        // The songs start where they were on the map by all links (when there is one): a map by
        // fewer links is that one, moved, and the same each time.
        val before = places[accountId].orEmpty()
        val startX = DoubleArray(n) { before[links.nodes[it]]?.first ?: Double.NaN }
        val startY = DoubleArray(n) { before[links.nodes[it]]?.second ?: Double.NaN }
        val subIndex = (0 until n).filter { active[it] }
        // The layout starts from coarser groups (modularity's usual resolution): about a dozen big
        // areas come apart fast, and the finer groups find their place inside them.
        val subCoarse = GraphGroups.find(m, from, to, weight, resolution = 1.0)
        // By fewer links, songs have far to go from there: all the steps (twice what half of is taken when most start in place).
        val steps = if (all) GraphLayout.ITERATIONS else 2 * GraphLayout.ITERATIONS
        val (sx, sy) = GraphLayout.place(
            m, from, to, weight, subCoarse, steps,
            startX = DoubleArray(m) { startX[subIndex[it]] }, startY = DoubleArray(m) { startY[subIndex[it]] },
        )
        // Fewer songs make a smaller round: as big as these songs were on the map by all links, so it fills the same view.
        run {
            fun spread(xs: DoubleArray, ys: DoubleArray, of: List<Int>): Double =
                if (of.isEmpty()) 0.0 else kotlin.math.sqrt(of.sumOf { xs[it] * xs[it] + ys[it] * ys[it] } / of.size)
            val placedBefore = (0 until m).filter { !startX[subIndex[it]].isNaN() }
            val was = spread(DoubleArray(m) { startX[subIndex[it]] }, DoubleArray(m) { startY[subIndex[it]] }, placedBefore)
            val now = spread(sx, sy, placedBefore)
            if (!all && was > 0 && now > 0) for (i in 0 until m) {
                sx[i] *= was / now
                sy[i] *= was / now
            }
        }
        val none = (subGroup.maxOrNull() ?: -1) + 1
        val noneCoarse = (subCoarse.maxOrNull() ?: -1) + 1
        val group = IntArray(n) { if (active[it]) subGroup[sub[it]] else none }
        val coarse = IntArray(n) { if (active[it]) subCoarse[sub[it]] else noneCoarse }
        // The others: where they were, or (no map by all links yet) on a ring around the rest.
        val ring = 1.1 * (0 until m).maxOfOrNull { kotlin.math.hypot(sx[it], sy[it]) }.let { it ?: 100.0 }
        val x = DoubleArray(n) { if (active[it]) sx[sub[it]] else startX[it].takeUnless(Double::isNaN) ?: (ring * kotlin.math.cos(it * 2.399963)) }
        val y = DoubleArray(n) { if (active[it]) sy[sub[it]] else startY[it].takeUnless(Double::isNaN) ?: (ring * kotlin.math.sin(it * 2.399963)) }
        if (all) places[accountId] = links.nodes.withIndex().associate { (i, node) -> node to (x[i] to y[i]) }
        log.debug("Whole song graph: read in {} ms, groups in {} ms, laid out {} of {} songs in {} ms", read - started, grouped - read, m, n, System.currentTimeMillis() - grouped)
        val nodes = links.nodes.mapIndexed { i, node ->
            val song = songs[node]?.first
            val (count, first) = plays[node] ?: (0 to null)
            GraphMapNode(
                song?.id ?: node.toString(), song?.title.orEmpty(), song?.artists?.joinToString(", ") { it.name }.orEmpty(),
                count, first, (x[i] * 10).roundToLong() / 10.0, (y[i] * 10).roundToLong() / 10.0, group[i], coarse[i],
            )
        }
        // A group is named after its most played artists (or, played by no one here, its biggest).
        fun named(by: (GraphMapNode) -> Int, unlinked: Int) = nodes.groupBy(by).toSortedMap().map { (g, members) ->
            val byArtist = HashMap<String, Int>()
            for (m in members) m.artist.split(", ").first().takeIf { it.isNotBlank() }?.let { byArtist.merge(it, 1000 * m.plays + 1, Int::plus) }
            GraphMapGroup(members.size, if (g == unlinked) emptyList() else byArtist.entries.sortedByDescending { it.value }.take(3).map { it.key }, unlinked = g == unlinked)
        }
        fun DoubleArray.rounded() = map { (it * 100).roundToLong() / 100.0 }
        return GraphMap(
            nodes, links.from.toList(), links.to.toList(), links.mine.rounded(), links.others.rounded(), links.radios.rounded(),
            groups = named({ it.group }, none), areas = named({ it.area }, noneCoarse), madeAt = clock(),
        )
    }

    /** How often [accountId] played each of [nodes] (not skipped, any version), and when first. */
    private fun firstPlays(c: Connection, accountId: String, nodes: List<Int>): Map<Int, Pair<Int, Long>> {
        val nodeOfSource = HashMap<String, Int>()
        inList(c, "SELECT source_id, song FROM song_sources WHERE song", nodes) { nodeOfSource[it.getString(1)] = it.getInt(2) }
        val out = HashMap<Int, Pair<Int, Long>>()
        c.prepareStatement("SELECT song_id, COUNT(*), MIN(played_at) FROM plays WHERE account_id = ? AND skipped = ? GROUP BY song_id").use {
            it.setString(1, accountId)
            it.setBoolean(2, false)
            it.executeQuery().use { rows ->
                while (rows.next()) {
                    val node = nodeOfSource[rows.getString(1)] ?: continue
                    out.merge(node, rows.getInt(2) to rows.getLong(3)) { a, b -> (a.first + b.first) to min(a.second, b.second) }
                }
            }
        }
        return out
    }

    /** A version of a song as it's kept, for [eachSource]. */
    internal class Source(val id: String, val node: Int, val key: String, val durationMs: Long, val song: Song, val updatedAt: Long)

    /** Every version of every song (tools/graph-bench compares what the graph holds before and after a change). */
    internal fun eachSource(row: (Source) -> Unit) = db.use { c ->
        c.createStatement().use { s ->
            s.executeQuery("SELECT source_id, song, match_key, duration_ms, data, updated_at FROM song_sources JOIN songs ON songs.n = song").use { rows ->
                while (rows.next()) row(Source(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getLong(4), packed.unpack(c, rows.getString(1), rows.getBytes(5)), rows.getLong(6)))
            }
        }
    }

    /** A radio as it was fetched, for [eachFetch]. */
    internal data class Fetch(val id: String, val seed: String, val at: Long, val way: String, val account: String, val reportedBy: String, val songs: List<String>)

    /** Every radio kept (tools/graph-bench). */
    internal fun eachFetch(row: (Fetch) -> Unit) = db.use { c ->
        val names = HashMap<Int, String>()
        c.createStatement().use { s -> s.executeQuery("SELECT n, source_id FROM song_sources").use { while (it.next()) names[it.getInt(1)] = it.getString(2) } }
        c.createStatement().use { s ->
            s.executeQuery("SELECT id, seed, fetched_at, way, account_id, reported_by, songs FROM radio_fetches").use { rows ->
                while (rows.next()) row(Fetch(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4), rows.getString(5), rows.getString(6), RadioSongs.unpack(rows.getBytes(7), names::getValue) { it }))
            }
        }
    }

    // --- nodes and edges ------------------------------------------------------------------

    private data class Edge(val from: Int, val to: Int, val scope: String, val account: String)

    /** "Soon after" links: how often alone and in a party, the distances added up. */
    private data class NearCounts(val solo: Int, val shared: Int, val distance: Int, val lastAt: Long) {
        operator fun plus(other: NearCounts) = NearCounts(solo + other.solo, shared + other.shared, distance + other.distance, max(lastAt, other.lastAt))

        companion object {
            fun of(h: Heard, distance: Int) = if (h.shared) NearCounts(0, 1, distance, h.playedAt) else NearCounts(1, 0, distance, h.playedAt)
        }
    }

    private data class Counts(val solo: Int, val shared: Int, val skips: Int, val lastAt: Long) {
        operator fun plus(other: Counts) = Counts(solo + other.solo, shared + other.shared, skips + other.skips, max(lastAt, other.lastAt))
    }

    private data class StoredEdge(
        val from: Int, val to: Int, val scope: String, val solo: Int, val shared: Int, val skips: Int,
        val ytmRank: Int?, val seen: Int, val rankSum: Int, val updatedAt: Long, val confirmed: Boolean,
    ) {
        /** With the songs' IDs (how much it counts doesn't need them). */
        fun toGraphEdge(from: String = "", to: String = "") = GraphEdge(from, to, kindOf(scope), solo, shared, skips, seen, ytmRank, rankSum, updatedAt, confirmed)
    }

    /** A kind of link in `song_edge_kinds`: which, and whose ('' everyone's). */
    private data class Kind(val scope: String, val account: String)

    /** The kinds of links by their number: a few per account. */
    private fun kinds(c: Connection): Map<Int, Kind> = c.createStatement().use { s ->
        s.executeQuery("SELECT n, scope, account_id FROM song_edge_kinds ORDER BY n").use { rows -> buildMap { while (rows.next()) put(rows.getInt(1), Kind(rows.getString(2), rows.getString(3))) } }
    }

    /** The numbers of the kinds [which] wants, for `kind IN (…)`; none: 0, which is no kind (with NULL, `NOT IN` would never be true). */
    private fun Map<Int, Kind>.numbers(which: (Kind) -> Boolean) = filterValues(which).keys.joinToString(", ").ifEmpty { "0" }

    /** The kinds' numbers while something is learned: read again each time (an account may be gone since). */
    private val kindNumbers = HashMap<Kind, Int>()

    /** The number of [edge]'s kind; a new kind is added. */
    private fun kindNumber(c: Connection, edge: Edge): Int {
        if (kindNumbers.isEmpty()) kinds(c).forEach { (n, kind) -> kindNumbers[kind] = n }
        return kindNumbers.getOrPut(Kind(edge.scope, edge.account)) {
            ((kindNumbers.values.maxOrNull() ?: 0) + 1).also { n ->
                c.prepareStatement("INSERT INTO song_edge_kinds (n, scope, account_id) VALUES (?, ?, ?)").use {
                    it.setInt(1, n)
                    it.setString(2, edge.scope)
                    it.setString(3, edge.account)
                    it.executeUpdate()
                }
            }
        }
    }

    /** The songs' IDs by number, and each one's place when the IDs are sorted. */
    private class Names(val id: Array<String?>) {
        val place = IntArray(id.size).also { p -> id.indices.filter { id[it] != null }.sortedBy { id[it] }.forEachIndexed { i, song -> p[song] = i } }
    }

    /** They stay the same, so they're read once (and again for new songs). */
    @Volatile private var names = Names(emptyArray())

    /** The ID of [song]: what the graph view and the walk ([GraphRank]) call it. */
    private fun name(c: Connection, song: Int): String {
        names.id.getOrNull(song)?.let { return it }
        val all = ArrayList<Pair<Int, String>>()
        c.createStatement().use { s -> s.executeQuery("SELECT n, id FROM songs").use { rows -> while (rows.next()) all += rows.getInt(1) to rows.getString(2) } }
        val read = arrayOfNulls<String>((all.maxOfOrNull { it.first } ?: 0) + 1)
        for ((n, id) in all) read[n] = id
        names = Names(read)
        return read.getOrNull(song) ?: error("The graph has no song $song")
    }

    /** What [e] counts, the way [tuning] says. Kept the same as the graph view's (frontend/src/lib/graph.ts). */
    private fun weight(e: StoredEdge, use: HistoryRadio, t: GraphTuning, now: Long) = GraphRank.weight(e.toGraphEdge(), use, t, now)

    /** In the same listening session: the same room, [current] not long after [before] ended, no podcast episodes. */
    private fun inSession(before: Heard, current: Heard): Boolean =
        before.roomCode == current.roomCode &&
            current.playedAt > before.playedAt &&
            current.playedAt - (before.playedAt + before.heardMs) <= GAP_MS &&
            before.song.podcast == null && current.song.podcast == null

    /**
     * The songs of [chain] (this session's last few, oldest first, ending right before
     * [current]) that [current] came "soon after": 2 or 3 songs later, with how far. Not
     * when either was skipped right away: that says nothing about how they go together.
     */
    private fun soonAfter(chain: List<Heard>, current: Heard): List<Pair<Heard, Int>> {
        if (current.skipped && current.heardMs < max(EARLY_SKIP_MS, current.song.durationMs / 2)) return emptyList()
        return chain.withIndex().mapNotNull { (i, h) ->
            val distance = chain.size - i
            (h to distance).takeIf { distance in 2..NEAR_LISTEN && !(h.skipped && h.heardMs < EARLY_SKIP_MS) }
        }
    }

    /** Was [current] played right after [before]: same room, not long after, and [before] not skipped right away. */
    private fun follows(before: Heard, current: Heard): Boolean =
        before.roomCode == current.roomCode &&
            current.playedAt > before.playedAt &&
            current.playedAt - (before.playedAt + before.heardMs) <= GAP_MS &&
            !(before.skipped && before.heardMs < EARLY_SKIP_MS) &&
            before.song.podcast == null && current.song.podcast == null

    /** A song skipped before half of it (or 30 s) was heard counts against the edge to it; otherwise it's a play. */
    private fun counts(h: Heard): Counts = when {
        h.skipped && h.heardMs < max(EARLY_SKIP_MS, h.song.durationMs / 2) -> Counts(0, 0, 1, h.playedAt)
        h.shared -> Counts(0, 1, 0, h.playedAt)
        else -> Counts(1, 0, 0, h.playedAt)
    }

    private fun java.sql.ResultSet.toHeard() = Heard(
        ProtocolJson.decodeFromString(Song.serializer(), getString("song")),
        getLong("played_at"), getLong("heard_ms"), getBoolean("skipped"), getString("room_code"), getBoolean("shared"),
        imported = getString("import_id").isNotEmpty(),
    )

    private fun nodeOf(c: Connection, sourceId: String): Int? =
        c.prepareStatement("SELECT song FROM song_sources WHERE source_id = ?").use {
            it.setString(1, sourceId.take(256))
            it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }
        }

    /**
     * The node of [song]: the one it's a source of, or the same song from another source
     * ([SongMatch]), or a new one. [update]: keep the song's latest title, art, … for this source.
     */
    private fun node(c: Connection, song: Song, update: Boolean = true): Int {
        val sourceId = song.id.take(256)
        val data by lazy { packed.pack(c, sourceId, song) }
        nodeOf(c, sourceId)?.let { id ->
            if (update) {
                c.prepareStatement("UPDATE song_sources SET data = ?, updated_at = ? WHERE source_id = ?").use {
                    it.setBytes(1, data)
                    it.setLong(2, clock())
                    it.setString(3, sourceId)
                    it.executeUpdate()
                }
            }
            return id
        }
        val key = SongMatch.key(song).take(600)
        val same = c.prepareStatement("SELECT n, duration_ms FROM songs WHERE substr(match_key, 1, 10) = substr(?, 1, 10) AND match_key = ? ORDER BY n").use {
            it.setString(1, key)
            it.setString(2, key)
            it.executeQuery().use { rows ->
                var found: Int? = null
                while (found == null && rows.next()) if (SongMatch.sameLength(rows.getLong(2), song.durationMs)) found = rows.getInt(1)
                found
            }
        }
        val id = same ?: c.createStatement().use { s -> s.executeQuery("SELECT COALESCE(MAX(n), 0) + 1 FROM songs").use { it.next(); it.getInt(1) } }.also { n ->
            c.prepareStatement("INSERT INTO songs (n, id, match_key, duration_ms) VALUES (?, ?, ?, ?)").use {
                it.setInt(1, n)
                it.setString(2, Ids.random(12))
                it.setString(3, key)
                it.setLong(4, song.durationMs)
                it.executeUpdate()
            }
        }
        c.prepareStatement("INSERT INTO song_sources (source_id, song, data, updated_at, n) VALUES (?, ?, ?, ?, (SELECT COALESCE(MAX(n), 0) + 1 FROM song_sources))").use {
            it.setString(1, sourceId)
            it.setInt(2, id)
            it.setBytes(3, data)
            it.setLong(4, clock())
            it.executeUpdate()
        }
        return id
    }

    /** The number of the version [sourceId] (`song_sources.n`). */
    private fun number(c: Connection, sourceId: String): Int? = c.prepareStatement("SELECT n FROM song_sources WHERE source_id = ?").use {
        it.setString(1, sourceId)
        it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }
    }

    private fun addEdge(c: Connection, edge: Edge, counts: Counts, at: Long) {
        c.prepareStatement(ADD_EDGE).use {
            setEdge(c, it, edge, counts, at)
            it.executeUpdate()
        }
    }

    private fun setEdge(c: Connection, it: java.sql.PreparedStatement, edge: Edge, counts: Counts, at: Long) {
        it.setInt(1, edge.from)
        it.setInt(2, edge.to)
        it.setInt(3, kindNumber(c, edge))
        it.setInt(4, counts.solo)
        it.setInt(5, counts.shared)
        it.setInt(6, counts.skips)
        it.setLong(7, at)
    }

    /** A "soon after" edge: [counts] more (seen: how often in all; rank_sum: the distances). */
    private fun addNearEdge(c: Connection, edge: Edge, counts: NearCounts) {
        c.prepareStatement(ADD_NEAR_EDGE).use {
            setNearEdge(c, it, edge, counts)
            it.executeUpdate()
        }
    }

    private fun setNearEdge(c: Connection, it: java.sql.PreparedStatement, edge: Edge, counts: NearCounts) {
        it.setInt(1, edge.from)
        it.setInt(2, edge.to)
        it.setInt(3, kindNumber(c, edge))
        it.setInt(4, counts.solo)
        it.setInt(5, counts.shared)
        it.setInt(6, counts.solo + counts.shared)
        it.setInt(7, counts.distance)
        it.setLong(8, counts.lastAt)
    }

    /**
     * Edges from [nodes] (and, with [both], to them): the server's and YouTube Music's, and
     * [account]'s own (their listening as far as [use] allows, and their account's radios). Without
     * [radios]: not the links the kept radios make.
     */
    private fun edges(c: Connection, nodes: List<Int>?, account: String?, use: HistoryRadio, both: Boolean, radios: Boolean = true): List<StoredEdge> {
        // Null: all of them (the phone's copy).
        if (nodes != null && nodes.isEmpty()) return emptyList()
        val out = ArrayList<StoredEdge>()
        val everyoneImported = HashMap<Pair<Int, Int>, StoredEdge>()
        fun wanted(kind: Kind) = when (kind.scope) {
            // Every account's imported links: they're everyone's too (and the account's own, when it may).
            IMPORTED -> true
            PERSONAL, PERSONAL_NEAR, IMPORTED_NEAR -> kind.account == account && use != HistoryRadio.OFF
            else -> kind.account.isEmpty() || kind.account == account
        }
        eachLink(c, nodes, both, if (radios) listOfNotNull("", account) else emptyList(), ::wanted) { e, whose ->
            if (e.scope != IMPORTED || (account != null && use != HistoryRadio.OFF && whose == account)) out += e
            if (e.scope == IMPORTED) everyoneImported.merge(e.from to e.to, e.copy(scope = SERVER_IMPORTED)) { a, b ->
                a.copy(solo = a.solo + b.solo, skips = a.skips + b.skips, updatedAt = max(a.updatedAt, b.updatedAt), confirmed = a.confirmed || b.confirmed)
            }
        }
        // By the songs' IDs: what counts the same comes out in the order it's added up in, so a radio
        // keeps its order whatever the songs' numbers are.
        for (e in out + everyoneImported.values) {
            name(c, e.from)
            name(c, e.to)
        }
        val place = names.place
        val asked = nodes?.toHashSet()
        out.sortWith { a, b ->
            val onwards = asked == null || a.from in asked
            if (onwards != (asked == null || b.from in asked)) return@sortWith if (onwards) -1 else 1
            // Links from the songs asked, then links to them, the way the key and the index have them.
            if (onwards) compareValuesBy(a, b, { place[it.from] }, { place[it.to] }, { it.scope }) else compareValuesBy(a, b, { place[it.to] }, { it.scope }, { place[it.from] })
        }
        return out + everyoneImported.values.sortedWith(compareBy({ place[it.from] }, { place[it.to] }))
    }

    /**
     * Every link from [nodes] (null: all; with [both] also to them) of a kind that's [wanted], and
     * whose it is: those stored, and those made by the kept radios of [radiosOf] (accounts, '' none).
     */
    private fun eachLink(c: Connection, nodes: List<Int>?, both: Boolean, radiosOf: List<String>, wanted: (Kind) -> Boolean, link: (StoredEdge, String) -> Unit) {
        val kinds = kinds(c)
        val radios = radios(c)
        val list = nodes.orEmpty().joinToString(", ")
        val where = when {
            nodes == null -> "1 = 1"
            both -> "(from_song IN ($list) OR to_song IN ($list))"
            else -> "from_song IN ($list)"
        }
        // Links from before radios were kept, that a kept one made too: added up.
        val older = HashMap<Edge, StoredEdge>()
        c.createStatement().use { s ->
            s.executeQuery(
                """SELECT from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, seen, rank_sum, updated_at, confirmed FROM song_edges
                   WHERE $where AND kind IN (${kinds.numbers(wanted)})""",
            ).use { rows ->
                while (rows.next()) {
                    val rank = rows.getInt("ytm_rank").takeUnless { rows.wasNull() }
                    val (scope, whose) = kinds.getValue(rows.getInt("kind"))
                    val e = StoredEdge(
                        rows.getInt("from_song"), rows.getInt("to_song"), scope,
                        rows.getInt("solo_plays"), rows.getInt("shared_plays"), rows.getInt("skips"), rank,
                        rows.getInt("seen"), rows.getInt("rank_sum"), rows.getLong("updated_at"), rows.getInt("confirmed") != 0,
                    )
                    val ofRadio = scope == YTM || scope == YTM_ACCOUNT || scope == RADIO_NEAR
                    if (ofRadio && whose in radiosOf && radios.has(e.from, e.to, scope == RADIO_NEAR, whose)) older[Edge(e.from, e.to, scope, whose)] = e else link(e, whose)
                }
            }
        }
        radios.links(nodes, both, radiosOf) { l ->
            val scope = if (l.near) RADIO_NEAR else if (l.account.isEmpty()) YTM else YTM_ACCOUNT
            val old = if (older.isEmpty()) null else older[Edge(l.from, l.to, scope, l.account)]
            val best = min(l.best, old?.ytmRank ?: Int.MAX_VALUE)
            link(StoredEdge(l.from, l.to, scope, 0, 0, 0, best, l.seen + (old?.seen ?: 0), l.rankSum + (old?.rankSum ?: 0), max(l.at, old?.updatedAt ?: 0), false), l.account)
        }
    }

    /** The radios kept, as they were last read: read again (or only the new ones) when there are others. */
    @Volatile private var keptRadios: KeptRadios? = null
    private val packed = PackedSongs()

    private fun radios(c: Connection): RadioLinks = KeptRadios.read(c, keptRadios).also { keptRadios = it }.links

    /** A song for each of [nodes], in order: from the [prefer]red source (`ytm`, `local`, …) when there is one, else YouTube Music's. */
    private fun songs(c: Connection, nodes: List<Int>, prefer: String): List<Song> {
        if (nodes.isEmpty()) return emptyList()
        val sources = HashMap<Int, MutableList<Song>>()
        inList(c, "SELECT song, source_id, data FROM song_sources WHERE song", nodes) { rows ->
            runCatching { packed.unpack(c, rows.getString("source_id"), rows.getBytes("data")) }.getOrNull()
                ?.let { sources.getOrPut(rows.getInt("song")) { mutableListOf() } += it }
        }
        return nodes.mapNotNull { node ->
            val versions = sources[node] ?: return@mapNotNull null
            versions.firstOrNull { it.id.startsWith("$prefer:") } ?: versions.firstOrNull { it.id.startsWith("ytm:") } ?: versions.first()
        }.filter { it.podcast == null }
    }

    /** Runs "[select] IN (…)" for [values], a few hundred at a time, calling [row] for each row. */
    private fun inList(c: Connection, select: String, values: List<Any>, row: (java.sql.ResultSet) -> Unit) {
        for (chunk in values.distinct().chunked(500)) {
            if (chunk.isEmpty()) continue
            c.prepareStatement("$select IN (${chunk.joinToString(", ") { "?" }})").use {
                chunk.forEachIndexed { i, v -> it.setObject(i + 1, v) }
                it.executeQuery().use { rows -> while (rows.next()) row(rows) }
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(SongGraph::class.java)

        /** Bump to build the graph from the history again on the next start (a new way of learning). */
        const val VERSION = 5
        private const val VERSION_SETTING = "song_graph_version"

        // Edge scopes (`song_edges.scope`). account_id is '' for the server's and YouTube Music's without an account.
        const val PERSONAL = "personal"
        const val SERVER = "server"
        const val IMPORTED = "imported"
        const val SERVER_IMPORTED = "server_imported"
        const val YTM = "ytm"
        const val YTM_ACCOUNT = "ytm_account"
        /** Two songs close together in a YouTube Music radio (account_id: whose account made it, '' none). */
        const val RADIO_NEAR = "radio_near"
        /** A song 2 or 3 songs after another in your listening in YTMP, or imported from Takeout. */
        const val PERSONAL_NEAR = "personal_near"
        const val IMPORTED_NEAR = "imported_near"

        fun kindOf(scope: String) = when (scope) {
            PERSONAL -> EdgeKind.PERSONAL
            SERVER -> EdgeKind.SERVER
            IMPORTED -> EdgeKind.IMPORTED
            SERVER_IMPORTED -> EdgeKind.SERVER_IMPORTED
            YTM_ACCOUNT -> EdgeKind.YTM_ACCOUNT
            RADIO_NEAR -> EdgeKind.RADIO_NEAR
            PERSONAL_NEAR -> EdgeKind.PERSONAL_NEAR
            IMPORTED_NEAR -> EdgeKind.IMPORTED_NEAR
            else -> EdgeKind.YTM
        }

        /** How many full rebuilds the graph had (for [MadeFrom]). */
        private const val REBUILDS_SETTING = "song_graph_rebuilds"
        /** Groups and maps are made again after this share more plays and radios (1/50: 2%), or at least this many. */
        private const val CHANGE_SHARE = 50
        private const val MIN_CHANGE = 50L
        private const val MADE_FROM_RECOUNT_MS = 5 * 60_000L
        private const val MAX_KEPT_MAPS = 8
        private const val MAX_KEPT_COPIES = 4
        private const val COPY_KEPT_MS = 10 * 60_000L

        /** A song started this long after the one before ended still follows it. */
        private const val GAP_MS = 30 * 60_000L
        /** A song skipped within this long says nothing about what comes after it. */
        private const val EARLY_SKIP_MS = 30_000L
        /** The same radio (seed and account) is written at most this often. */
        private const val RADIO_RELEARN_MS = 6 * 3_600_000L
        /** A YouTube Music radio's first this many songs are kept (all it sends at once). */
        const val MAX_RADIO_SONGS = 50
        /** In listening, a song goes with the ones up to this many songs after it ("soon after": 2 and 3). */
        const val NEAR_LISTEN = 3
        // The progress bar: how much of a rebuild reading the plays and saving the links take.
        private const val SAVE_BATCH = 1000
        private const val ADD_EDGE = """INSERT INTO song_edges (from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, NULL, ?)
               ON CONFLICT (from_song, to_song, kind) DO UPDATE SET
                 solo_plays = song_edges.solo_plays + excluded.solo_plays,
                 shared_plays = song_edges.shared_plays + excluded.shared_plays,
                 skips = song_edges.skips + excluded.skips,
                 updated_at = CASE WHEN excluded.updated_at > song_edges.updated_at THEN excluded.updated_at ELSE song_edges.updated_at END"""
        private const val ADD_NEAR_EDGE = """INSERT INTO song_edges (from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, seen, rank_sum, updated_at)
               VALUES (?, ?, ?, ?, ?, 0, NULL, ?, ?, ?)
               ON CONFLICT (from_song, to_song, kind) DO UPDATE SET
                 solo_plays = song_edges.solo_plays + excluded.solo_plays,
                 shared_plays = song_edges.shared_plays + excluded.shared_plays,
                 seen = song_edges.seen + excluded.seen,
                 rank_sum = song_edges.rank_sum + excluded.rank_sum,
                 updated_at = CASE WHEN excluded.updated_at > song_edges.updated_at THEN excluded.updated_at ELSE song_edges.updated_at END"""
        private const val READ_SHARE = 0.35
        private const val SAVE_SHARE = 0.5
        private const val PROGRESS_EVERY = 500
        private const val MAX_HINT_SONGS = 200
        const val SIMILAR_LIMIT = 50
        private const val VIEW_NEIGHBOURS = 24
        private const val VIEW_SECOND_FROM = 8
        private const val VIEW_SECOND = 24
        private const val VIEW_TOP = 60
    }
}
