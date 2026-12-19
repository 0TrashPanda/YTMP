package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.core.SongMatch
import dev.trashpanda.ytmp.host.TakeoutSong
import dev.trashpanda.ytmp.protocol.AlbumRef
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.Thumbnail
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.util.Base64
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

/** When the made-up listening ends, and the bench's clock. */
const val BENCH_NOW = 1_797_000_000_000L
private const val DAY = 86_400_000L

/** How big a made-up graph is, and what it's made of. */
class Shape(
    val songs: Int, val artists: Int, val kinds: Int,
    /** Imported plays, and plays in YTMP, per account. */
    val imported: List<Int>, val live: List<Int>,
    val radios: Int, val accountRadios: Int,
    /** YouTube Music links from before radios were kept (`seen = 0`): seeds, 50 songs each. */
    val oldSeeds: Int,
)

val SHAPES = mapOf(
    "main" to Shape(50_000, 7_000, 110, listOf(45_000, 18_000, 0, 0), listOf(7_000, 5_000, 2_500, 400), 2_950, 310, 300),
    // The main one at a sixth: rebuilding that one takes a minute.
    "small" to Shape(8_000, 1_200, 40, listOf(7_500, 3_000, 0, 0), listOf(1_200, 800, 400, 70), 490, 50, 50),
    "holdout" to Shape(10_000, 2_200, 45, listOf(38_000), listOf(900), 160, 0, 20),
)

/** A made-up song: its node, its versions' songs. */
private class Made(val song: Song, val kind: Int)

/**
 * A database like a real server's, from a fixed [seed]. Songs, plays and radios are made up and
 * written as the server writes them; the links and groups come from the real code
 * ([SongGraph.rebuild], [SongGraph.findGroupsNow]).
 */
fun makeData(file: File, seed: Int, shape: Shape) {
    val r = Random(seed)
    fun base64(chars: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(r.nextBytes(chars)).take(chars)
    fun <T> pick(list: List<T>) = list[r.nextInt(list.size)]
    val syllables = "ka lo mi ra ten sha vor el in dus ar ne qui bo stra fen ly mor ta ze wil o pha ri gan du he sol ven ix mar pe cha lu no ti sen gra fi ba ro ki wen ja sto ple".split(' ')
    val common = "love night you me the of in my heart fire dance dream world light time down up baby girl back home way feel run life rain sky gold blue star lost again never always one more go all we are".split(' ')
    fun word() = (if (r.nextInt(100) < 55) pick(common) else (1..r.nextInt(2, 4)).joinToString("") { pick(syllables) }).replaceFirstChar(Char::uppercase)
    val accents = listOf("Café", "Señorita", "Für", "Été", "Naïve", "夜に駆ける", "Синяя", "사랑", "Ørsted", "Año")
    fun words(from: Int, to: Int) = (1..r.nextInt(from, to)).joinToString(" ") { if (r.nextInt(60) == 0) pick(accents) else word() }

    class Artist(val name: String, val id: String, val kind: Int, val albums: List<Pair<AlbumRef, String>>)
    fun art() = "https://lh3.googleusercontent.com/" + base64(r.nextInt(64, 121))
    val artists = List(shape.artists) { i ->
        Artist(words(1, 4), "UC" + base64(22), i % shape.kinds, List(r.nextInt(1, 6)) { AlbumRef("MPREb_" + base64(11), words(1, 5)) to art() })
    }
    val artistsOf = artists.groupBy { it.kind }
    fun popular(n: Int) = (exp(r.nextDouble() * ln(n.toDouble() + 1)) - 1).toInt().coerceIn(0, n - 1)

    // Songs: by artist, popular artists have more. In the order they were first met.
    val songs = List(shape.songs) {
        val kind = popular(shape.kinds)
        val artist = artistsOf.getValue(kind).let { it[popular(it.size)] }
        val id = base64(11)
        val by = buildList { add(ArtistRef(artist.id, artist.name)); if (r.nextInt(5) == 0) pick(artistsOf.getValue(kind)).let { add(ArtistRef(it.id, it.name)) } }
        var title = words(1, 6)
        when (r.nextInt(20)) { 0 -> title += " (Official Video)"; 1 -> title += " (feat. ${by.last().name})"; 2 -> title += " (Remastered ${r.nextInt(1995, 2024)})"; 3 -> title += " - Radio Edit" }
        val length = r.nextLong(110_000, 330_000) / 1000 * 1000
        Made(
            if (r.nextInt(100) < 82) {
                val (album, cover) = pick(artist.albums)
                Song("ytm:$id", title, by, album, length, listOf(60, 120, 544).map { Thumbnail("$cover=w$it-h$it-l90-rj", it, it) }, explicit = r.nextInt(8) == 0)
            } else {
                Song("ytm:$id", "${artist.name} - $title", by, null, length, listOf(Thumbnail("https://i.ytimg.com/vi/$id/hqdefault.jpg?sqp=-oaymwEWCMACELQBIAQqCghQEJADGFogjgJIWg&rs=AMzJL3" + base64(29), 400, 225)))
            },
            kind,
        )
    }
    // Where each song is among its kind: radios and listening stay close by.
    val ofKind = Array(shape.kinds) { k -> songs.indices.filter { songs[it].kind == k } }
    val place = IntArray(songs.size).also { p -> ofKind.forEach { list -> list.forEachIndexed { i, s -> p[s] = i } } }
    fun near(song: Int, spread: Int): Int {
        if (r.nextInt(100) < 7) return r.nextInt(songs.size)
        val list = ofKind[songs[song].kind]
        val step = (popular(spread) + 1) * (if (r.nextBoolean()) 1 else -1)
        return list[Math.floorMod(place[song] + step, list.size)]
    }

    // Accounts listen in sessions, each around a song they like.
    val accounts = shape.live.map { base64(16) }
    val likes = accounts.map { List(90) { r.nextInt(songs.size) } }
    fun sessions(account: Int, plays: Int, from: Long, to: Long, play: (at: Long, song: Int, heard: Long, skipped: Boolean, first: Boolean) -> Unit) {
        if (plays == 0) return
        val perSession = 14
        val starts = List(plays / perSession + 1) { r.nextLong(from, to) }.sorted()
        var left = plays
        var last = 0L
        for (start in starts) {
            var at = maxOf(start, last + 45 * 60_000)
            var song = if (r.nextInt(4) == 0) r.nextInt(songs.size) else likes[account][popular(90)]
            repeat(minOf(left, r.nextInt(2, 2 * perSession - 1))) { i ->
                val length = songs[song].song.durationMs
                val skipped = r.nextInt(100) < 12
                val heard = if (skipped) r.nextLong(3_000, 60_000) else length
                play(at, song, heard, skipped, i == 0)
                left--
                at += heard + r.nextLong(0, 2_000)
                song = near(song, 250)
            }
            last = at
        }
    }

    file.parentFile.mkdirs()
    for (end in listOf("", "-wal", "-shm")) File(file.path + end).delete()
    // Written as version 15 had it, the last with every link and all text as it is, and then brought up to date.
    var db = Database.open(DatabaseConfig(path = file.path), 15)
    val history = History(db)
    val rich = BooleanArray(songs.size)
    val heard = BooleanArray(songs.size)
    val strings = ListSerializer(String.serializer())

    accounts.forEachIndexed { a, account ->
        val bySong = HashMap<Int, MutableList<Long>>()
        sessions(a, shape.imported.getOrElse(a) { 0 }, BENCH_NOW - 2900 * DAY, BENCH_NOW - 120 * DAY) { at, song, _, _, _ -> bySong.getOrPut(song) { mutableListOf() } += at; heard[song] = true }
        if (bySong.isNotEmpty()) history.importTakeout(account, bySong.toSortedMap().map { (s, at) -> TakeoutSong(songs[s].song.id.removePrefix("ytm:"), songs[s].song.title, songs[s].song.artists.first().name, at) })
    }
    db.transaction { c ->
        c.prepareStatement(
            """INSERT INTO plays (id, account_id, played_at, song_id, title, artists, song, heard_ms, skipped, room_code, room_name,
               added_by_me, added_by_name, listened_with, shared) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        ).use { insert ->
            accounts.forEachIndexed { a, account ->
                var room = ""
                var with = -1
                sessions(a, shape.live[a], BENCH_NOW - 120 * DAY, BENCH_NOW - DAY) { at, song, ms, skipped, first ->
                    if (first) {
                        room = base64(6).uppercase()
                        with = if (accounts.size > 1 && r.nextInt(6) == 0) (a + 1 + r.nextInt(accounts.size - 1)) % accounts.size else -1
                    }
                    val s = songs[song].song
                    rich[song] = true
                    for (who in listOfNotNull(account, accounts.getOrNull(with))) {
                        insert.setString(1, base64(22)); insert.setString(2, who); insert.setLong(3, at); insert.setString(4, s.id)
                        insert.setString(5, s.title); insert.setString(6, s.artists.joinToString(", ") { it.name }); insert.setString(7, ProtocolJson.encodeToString(Song.serializer(), s))
                        insert.setLong(8, ms); insert.setBoolean(9, skipped); insert.setString(10, room); insert.setString(11, "Room"); insert.setBoolean(12, true)
                        insert.setString(13, "Me"); insert.setString(14, "[]"); insert.setBoolean(15, with >= 0)
                        insert.addBatch()
                    }
                }
                insert.executeBatch()
            }
        }
    }

    // Radios: from songs heard here mostly; some seeds again later, some with an account.
    class Radio(val seed: Int, val songs: List<Int>, val at: Long, val account: String)
    fun radioFrom(seed: Int) = LinkedHashSet<Int>().also { while (it.size < 50) { val s = near(seed, 900); if (s != seed) it += s } }.toList()
    val known = songs.indices.filter { rich[it] || heard[it] }
    val radios = ArrayList<Radio>()
    repeat(shape.radios + shape.accountRadios) { i ->
        val account = if (i >= shape.radios) accounts[r.nextInt(minOf(2, accounts.size))] else ""
        val before = if (radios.size > 50 && r.nextInt(100) < 12) pick(radios) else null
        val seed = before?.seed ?: if (r.nextInt(5) == 0) r.nextInt(songs.size) else pick(known)
        // Asked again, a radio is mostly the same songs, a bit moved.
        val list = before?.songs?.let { old -> (old.filter { r.nextInt(100) < 75 } + radioFrom(seed).take(20)).distinct().take(50).toMutableList().also { l -> repeat(10) { val a = r.nextInt(l.size); val b = r.nextInt(l.size); l[a] = l[b].also { _ -> l[b] = l[a] } } } } ?: radioFrom(seed)
        radios += Radio(seed, list, r.nextLong(BENCH_NOW - 90 * DAY, BENCH_NOW - DAY), account)
        for (s in list) rich[s] = true
    }
    radios.sortBy { it.at }
    val old = List(shape.oldSeeds) { pick(known) }.distinct().map { it to radioFrom(it) }
    old.forEach { (_, l) -> l.forEach { rich[it] = true } }

    val nodes = List(songs.size) { base64(16) }
    db.transaction { c ->
        val nodeOfKey = HashMap<String, MutableList<Int>>()
        val node = IntArray(songs.size)
        val addSong = c.prepareStatement("INSERT INTO songs (id, match_key, duration_ms) VALUES (?, ?, ?)")
        val addSource = c.prepareStatement("INSERT INTO song_sources (source_id, song_id, data, updated_at) VALUES (?, ?, ?, ?)")
        fun source(song: Song, of: Int) {
            addSource.setString(1, song.id); addSource.setString(2, nodes[of]); addSource.setString(3, ProtocolJson.encodeToString(Song.serializer(), song)); addSource.setLong(4, r.nextLong(BENCH_NOW - 90 * DAY, BENCH_NOW)); addSource.addBatch()
        }
        for (i in songs.indices) {
            // Only imported: no length, album or artist IDs, as Takeout has them.
            val full = songs[i].song
            val song = if (rich[i]) full else full.copy(artists = listOf(ArtistRef(null, full.artists.first().name)), album = null, durationMs = 0, explicit = false, thumbnails = listOf(Thumbnail("https://i.ytimg.com/vi/${full.id.removePrefix("ytm:")}/hqdefault.jpg", 480, 360)))
            val key = SongMatch.key(song).take(600)
            val same = nodeOfKey[key]?.firstOrNull { SongMatch.sameLength(songs[it].song.durationMs, song.durationMs) }
            node[i] = same ?: i
            if (same == null) {
                nodeOfKey.getOrPut(key) { mutableListOf() } += i
                addSong.setString(1, nodes[i]); addSong.setString(2, key); addSong.setLong(3, song.durationMs); addSong.addBatch()
            }
            source(song, node[i])
            // Some are also a music file on the server.
            if (r.nextInt(100) < 4) source(song.copy(id = "local:music:song:${base64(22)}", thumbnails = emptyList(), album = song.album?.copy(id = null), artists = song.artists.map { it.copy(id = null) }), node[i])
        }
        addSong.executeBatch()
        addSource.executeBatch()
        c.prepareStatement("INSERT INTO radio_fetches (id, seed, fetched_at, way, account_id, reported_by, songs) VALUES (?, ?, ?, ?, ?, ?, ?)").use {
            for (radio in radios) {
                it.setString(1, base64(22)); it.setString(2, songs[radio.seed].song.id); it.setLong(3, radio.at)
                it.setString(4, if (radio.account.isEmpty() && r.nextInt(10) > 0) "crawl" else "room"); it.setString(5, radio.account)
                it.setString(6, if (r.nextInt(3) == 0) accounts[0] else radio.account); it.setString(7, ProtocolJson.encodeToString(strings, radio.songs.map { s -> songs[s].song.id }))
                it.addBatch()
            }
            it.executeBatch()
        }
        c.prepareStatement(
            """INSERT INTO song_edges (from_song, to_song, scope, account_id, solo_plays, shared_plays, skips, ytm_rank, updated_at, seen, rank_sum)
               VALUES (?, ?, 'ytm', '', 0, 0, 0, ?, ?, 0, 0) ON CONFLICT (from_song, to_song, scope, account_id) DO NOTHING""",
        ).use {
            for ((seedSong, list) in old) list.forEachIndexed { rank, s ->
                if (node[s] != node[seedSong]) { it.setString(1, nodes[node[seedSong]]); it.setString(2, nodes[node[s]]); it.setInt(3, rank); it.setLong(4, BENCH_NOW - 200 * DAY + seedSong); it.addBatch() }
            }
            it.executeBatch()
        }
        addSong.close()
        addSource.close()
    }
    db.close()
    db = Database.open(DatabaseConfig(path = file.path))
    Database.beforeFile(file.path).delete()
    val graph = SongGraph(db) { BENCH_NOW }
    graph.rebuild()
    graph.findGroupsNow(null)
    accounts.forEach { graph.findGroupsNow(it, HistoryRadio.ALL, GraphTuning()) }
    db.close()
}
