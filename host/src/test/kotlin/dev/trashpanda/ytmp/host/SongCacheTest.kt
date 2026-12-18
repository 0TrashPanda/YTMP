package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.core.ResolvedStream
import dev.trashpanda.ytmp.core.RoomManager
import dev.trashpanda.ytmp.core.StreamResolver
import dev.trashpanda.ytmp.protocol.AlbumRef
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.HostKind
import dev.trashpanda.ytmp.protocol.LocalLibraryKind
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.Thumbnail
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeFalse
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SongCacheTest {
    private val dir = createTempDirectory("song-cache").toFile().apply { deleteOnExit() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_000_000_000_000L

    private fun song(id: String, durationMs: Long = 200_000) =
        Song("ytm:$id", "Song $id", listOf(ArtistRef("a1", "Artist")), AlbumRef("b1", "Album"), durationMs, emptyList())

    /** A song's audio: an .m4a's first bytes, then [size] in all. */
    private fun bytesOf(id: String, size: Int = 50_000) = ByteArray(size) { i ->
        if (i in 4..7) "ftyp"[i - 4].code.toByte() else (i * 31 + id.hashCode()).toByte()
    }

    /** YouTube, as far as the cache is concerned: lookups and whole songs, both counted. */
    private inner class FakeYoutube(private val pieceDelayMs: Long = 0, private val lengths: Map<String, Long> = emptyMap()) : StreamResolver, AudioFiles {
        val lookups = CopyOnWriteArrayList<String>()
        val downloads = CopyOnWriteArrayList<String>()

        override suspend fun resolveStream(songId: String) = resolve(songId).url

        override suspend fun resolve(songId: String): ResolvedStream {
            lookups += songId
            return ResolvedStream("https://youtube.example/$songId", lengths[songId])
        }

        override suspend fun download(songId: String, to: File, started: (type: String, size: Long?) -> Unit): String {
            downloads += songId
            val bytes = bytesOf(songId.removePrefix("ytm:"))
            started(SongFiles.MP4, bytes.size.toLong())
            to.outputStream().use { out ->
                for (piece in bytes.toList().chunked(10_000)) {
                    out.write(piece.toByteArray())
                    out.flush()
                    if (pieceDelayMs > 0) delay(pieceDelayMs)
                }
            }
            return SongFiles.MP4
        }
    }

    private fun cache(youtube: FakeYoutube = FakeYoutube(), maxBytes: Long = 10_000_000, fetchDelayMs: Long = 0, at: File = dir) =
        SongCache(at, maxBytes, youtube, youtube, scope, coverOf = { null }, clock = { now }, fetchDelayMs = fetchDelayMs)

    /** What the phone's player reads of a song, kept as it plays: [pieces] as (from, to) in this order. */
    private fun play(cache: SongCache, song: Song, pieces: List<Pair<Int, Int>>, size: Int = 50_000) {
        val bytes = bytesOf(song.id.removePrefix("ytm:"), size)
        val copy = cache.copy(song)!!
        for ((from, to) in pieces) {
            copy.open(from.toLong(), (size - from).toLong())
            copy.write(bytes, from, to - from)
            copy.close()
        }
    }

    private suspend fun eventually(check: suspend () -> Boolean) = withTimeout(10_000) {
        while (!check()) delay(20)
    }

    @Test
    fun `a song copied from another of the owner's devices is kept, and listed for copying on`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val song = song("a")
        assertTrue(cache.take(song) { it.writeBytes(bytesOf("a")) })
        assertTrue(cache.has(song.id))
        assertEquals(listOf(CachedSongFile(song, bytesOf("a").size.toLong(), SongFiles.MP4, local = false)), cache.copyable())
        // Downloads and the phone's own music files that are a YouTube Music song come too (they aren't cached).
        val withDownloads = SongCache(File(dir, "dl"), 10_000_000, youtube, youtube, scope, coverOf = { null }, clock = { now }, downloads = object : DownloadedSongs {
            override fun find(songId: String) = if (songId == "ytm:d") DownloadedSong(song("d"), "content://d", local = true) else null
            override suspend fun all() = listOf(DownloadedSong(song("d"), "content://d", local = true))
            override suspend fun respond(call: io.ktor.server.application.ApplicationCall, download: DownloadedSong, range: String?) = Unit
        })
        assertEquals(listOf(CachedSongFile(song("d"), null, null, local = true)), withDownloads.copyable())
        // Cached and local too: listed once, as both.
        assertTrue(withDownloads.take(song("d")) { it.writeBytes(bytesOf("d")) })
        assertEquals(listOf(CachedSongFile(song("d"), bytesOf("d").size.toLong(), SongFiles.MP4, local = true)), withDownloads.copyable())
        assertContentEquals(bytesOf("a"), cache.fileOf(song.id)!!.first.readBytes())
        // Here already, or not audio: not taken.
        assertFalse(cache.take(song) { it.writeBytes(bytesOf("a")) })
        assertFalse(cache.take(song("b")) { it.writeText("<html>not a song</html>") })
        assertFalse(cache.has("ytm:b"))
        assertEquals(emptyList(), youtube.lookups)
        // A phone's own music files come as MP3, FLAC or Ogg.
        assertTrue(cache.take(song("m")) { it.writeBytes(ByteArray(500).also { b -> "ID3".toByteArray().copyInto(b) }) })
        assertTrue(cache.take(song("f")) { it.writeBytes(ByteArray(500).also { b -> "fLaC".toByteArray().copyInto(b) }) })
        assertEquals("audio/flac", cache.fileOf("ytm:f")!!.second)
        // The cache off: nothing is taken.
        assertFalse(cache(maxBytes = 0, at = File(dir, "off")).take(song("c")) { it.writeBytes(bytesOf("c")) })
    }

    @Test
    fun `cached songs get their genre once, kept in the index and shown in Cached on this phone`() = runBlocking {
        val youtube = FakeYoutube()
        val asked = CopyOnWriteArrayList<String>()
        val at = File(dir, "genres")
        fun make() = SongCache(at, 10_000_000, youtube, youtube, scope, coverOf = { null }, clock = { now }, genreLookup = { s -> asked += s.id; if (s.id == "ytm:a") "Pop" else "" })
        val cache = make()
        assertTrue(cache.take(song("a")) { it.writeBytes(bytesOf("a")) })
        assertTrue(cache.take(song("b")) { it.writeBytes(bytesOf("b")) })
        assertEquals("Pop", cache.genre(song("a")))
        assertNull(cache.genre(song("b")))
        assertEquals("Pop", cache.genre(song("a")))
        assertEquals(listOf("ytm:a", "ytm:b"), asked)
        // Room lists: known ones at once, without waiting for the others.
        assertEquals("Pop", cache.genreSoon(song("a")))
        assertNull(cache.genreSoon(song("c")))
        val local = LocalMusic().apply { add(cache.library { "http://phone" }) }
        assertEquals(listOf("Pop"), local.page(SongCache.LIBRARY_ID)!!.genres.map { it.name })
        cache.saveNow()
        assertEquals("Pop", make().genre(song("a")))
        assertEquals(2, asked.size)
    }

    @Test
    fun `genres come from the server's list first, and what was looked up here goes to it`() = runBlocking {
        val youtube = FakeYoutube()
        val asked = CopyOnWriteArrayList<String>()
        val serverList = java.util.concurrent.ConcurrentHashMap(mapOf("ytm:a" to "Pop"))
        val wantedByPhone = CopyOnWriteArrayList<List<String>>()
        val cache = SongCache(
            File(dir, "shared"), 10_000_000, youtube, youtube, scope, coverOf = { null }, clock = { now },
            genreLookup = { s -> asked += s.id; "Rock" }, genreStartMs = 0, genreGapMs = 0,
        )
        cache.genreShare = GenreShare { found, wanted ->
            wantedByPhone += wanted
            serverList.putAll(found)
            wanted.mapNotNull { id -> serverList[id]?.let { id to it } }.toMap()
        }
        assertTrue(cache.take(song("a")) { it.writeBytes(bytesOf("a")) })
        assertTrue(cache.take(song("b")) { it.writeBytes(bytesOf("b")) })
        eventually { serverList["ytm:b"] == "Rock" }
        // a came from the server's list; only b was looked up here, and the list has it now.
        assertEquals(listOf("ytm:b"), asked)
        assertEquals("Pop", cache.genreSoon(song("a")))
        assertEquals("Rock", cache.genreSoon(song("b")))
        assertEquals(setOf("ytm:a", "ytm:b"), wantedByPhone.flatten().toSet())
        // The server's side: it keeps what a device found, without overwriting what it has.
        cache.addGenres(mapOf("ytm:a" to "Dance", "ytm:z" to "Jazz", "local:x:s:1" to "Rock"))
        assertEquals(mapOf("ytm:a" to "Pop", "ytm:z" to "Jazz"), cache.knownGenres(listOf("ytm:a", "ytm:z", "local:x:s:1", "ytm:q")))
    }

    @Test
    fun `a song the player read all of is kept, and then needs no lookup`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val song = song("a")
        assertEquals("https://youtube.example/ytm:a", cache.streams.resolve(song.id).url)

        // Read out of order (a seek back to the start), in pieces.
        play(cache, song, listOf(0 to 1_000, 20_000 to 50_000, 1_000 to 20_000))

        assertTrue(cache.has(song.id))
        val stream = cache.streams.resolve(song.id)
        assertEquals("/api/audio/ytm%3Aa", stream.url)
        assertEquals(200_000, stream.durationMs)
        assertEquals(listOf("ytm:a"), youtube.lookups)
        assertContentEquals(bytesOf("a"), File(cache.localUri(song.id)!!.removePrefix("file:")).readBytes())
    }

    @Test
    fun `a song fetched ahead of its first play wasn't here before, one played before was`() = runBlocking {
        val cache = cache()
        val next = song("n")
        // Next in the room: fetched while the song before plays.
        cache.know(next)
        assertTrue(cache.take(next) { it.writeBytes(bytesOf("n")) })
        assertTrue(cache.has(next.id))
        assertFalse(cache.hadBefore(next.id))
        cache.started(next)
        // Played once: here from then on, also when it comes up next again.
        cache.know(next)
        assertTrue(cache.hadBefore(next.id))
        assertFalse(cache.hadBefore("ytm:other"))
    }

    @Test
    fun `the next song is fetched whole ahead of its first play, also before its 2nd play, but not an episode`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val next = song("n")
        assertTrue(cache.fetchNext(next))
        assertTrue(cache.has(next.id))
        // It wasn't here before it came up next: its first play still says so.
        assertFalse(cache.hadBefore(next.id))
        assertEquals(listOf("ytm:n"), youtube.downloads)
        // Here already: not again.
        assertFalse(cache.fetchNext(next))
        val episode = song("e").copy(podcast = PodcastRef("p1", "A podcast"))
        assertFalse(cache.fetchNext(episode))
        assertEquals(listOf("ytm:n"), youtube.downloads)
    }

    @Test
    fun `the next song is only fetched when the keep setting keeps it after this play`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        cache.setKeepRule(plays = 2, days = 30)
        val next = song("n")
        assertFalse(cache.fetchNext(next))
        cache.started(next)
        cache.finished(next, counts = true)
        // Its 2nd play is the coming one: kept after it, so fetched now.
        assertTrue(cache.fetchNext(next))
        assertEquals(listOf("ytm:n"), youtube.downloads)
    }

    @Test
    fun `a song kept without its length gets it from YouTube once`() = runBlocking {
        // A listing left out the length of an hour-long DJ set: played from the cache without
        // one, the room had nothing to end it by (and seeks went back to 0 s).
        val youtube = FakeYoutube(lengths = mapOf("ytm:set" to 3_700_000L))
        val cache = cache(youtube)
        val song = song("set", durationMs = 0)
        play(cache, song, listOf(0 to 50_000))
        assertTrue(cache.has(song.id))

        val stream = cache.streams.resolve(song.id)
        assertEquals("/api/audio/ytm%3Aset", stream.url)
        assertEquals(3_700_000L, stream.durationMs)
        assertEquals(3_700_000L, cache.streams.resolve(song.id).durationMs)
        assertEquals(listOf("ytm:set"), youtube.lookups)
    }

    @Test
    fun `a song only partly played is dropped when it moves on`() {
        val cache = cache()
        val song = song("b")
        play(cache, song, listOf(0 to 10_000))
        cache.leave(song.id)
        assertFalse(cache.has(song.id))
        assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("ytm_b") })
    }

    @Test
    fun `podcast episodes and local music aren't kept`() {
        val cache = cache()
        assertNull(cache.copy(song("c").copy(podcast = PodcastRef("p1", "A podcast"))))
        assertNull(cache.copy(song("d").copy(id = "local:phone:s:12")))
        assertNull(cache.copy(song("e", durationMs = 3 * 3600_000L)))
    }

    @Test
    fun `from the second play a song is fetched, one-off songs aren't`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val once = song("once")
        val twice = song("twice")
        cache.started(once)
        cache.started(twice)
        delay(200)
        assertTrue(youtube.downloads.isEmpty())

        now += 24 * 3600_000L
        cache.started(twice)
        eventually { cache.has(twice.id) }
        assertEquals(listOf(twice.id), youtube.downloads.toList())
        assertFalse(cache.has(once.id))
    }

    @Test
    fun `a play skipped within 30 s doesn't count`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube, fetchDelayMs = 300)
        val song = song("skip")
        cache.started(song)
        cache.finished(song, counts = false)
        cache.started(song)
        cache.finished(song, counts = false)
        delay(600)
        assertTrue(youtube.downloads.isEmpty())
        assertFalse(cache.worth(song.id))
    }

    @Test
    fun `over its size the least played songs go first, and the playing one stays`() = runBlocking {
        val cache = cache(maxBytes = 180_000)
        val old = song("old")
        val often = song("often")
        val recent = song("recent")
        val playing = song("playing")
        // Played often a while ago: a week more recent for each play.
        repeat(4) {
            cache.started(often)
            now += 3600_000L
        }
        play(cache, often, listOf(0 to 50_000))
        cache.started(old)
        play(cache, old, listOf(0 to 50_000))
        now += 5 * 24 * 3600_000L
        cache.started(recent)
        play(cache, recent, listOf(0 to 50_000))
        cache.playingHere = old.id
        now += 24 * 3600_000L
        cache.started(playing)
        play(cache, playing, listOf(0 to 50_000))

        // 200 KB > 180 KB: down to under 162 KB, so one goes: the recent one played once
        // (the old one plays now, the often played one counts as weeks more recent).
        eventually { cache.totalBytes <= 162_000 }
        assertFalse(cache.has(recent.id))
        assertTrue(cache.has(old.id))
        assertTrue(cache.has(often.id))
        assertTrue(cache.has(playing.id))
    }

    @Test
    fun `clear cache and a smaller size`() = runBlocking {
        val cache = cache()
        for (id in listOf("x", "y", "z")) play(cache, song(id), listOf(0 to 50_000))
        assertEquals(3, cache.songCount)
        cache.setMaxBytes(100_000)
        assertTrue(cache.totalBytes <= 90_000)
        cache.clear()
        assertEquals(0, cache.songCount)
        cache.setMaxBytes(0)
        assertNull(cache.copy(song("w")))
    }

    @Test
    fun `what's cached is there again after a restart, other files in the folder stay`() = runBlocking {
        val other = File(dir, "notes.txt").apply { writeText("mine") }
        val first = cache()
        play(first, song("kept"), listOf(0 to 50_000))
        File(dir, "ytm_cut.part").writeBytes(ByteArray(10))
        first.saveNow()

        val again = cache()
        assertTrue(again.has("ytm:kept"))
        assertEquals("/api/audio/ytm%3Akept", again.streams.resolve("ytm:kept").url)
        assertFalse(File(dir, "ytm_cut.part").exists())
        assertTrue(other.exists())
    }

    @Test
    fun `moving it takes the songs along`() = runBlocking {
        val cache = cache()
        play(cache, song("m"), listOf(0 to 50_000))
        val to = File(dir, "elsewhere")
        cache.moveTo(to)!!.join()
        assertEquals(to, cache.dir)
        assertTrue(cache.has("ytm:m"))
        assertTrue(File(to, "ytm_m.m4a").isFile)
        assertTrue(cache(at = to).has("ytm:m"))
    }

    @Test
    fun `the audio route keeps what it streams, and answers from the file after`() = testApplication {
        // Keeping it renames the file while it's still being read, which Windows refuses
        // (the server and the phone don't run there).
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val youtube = FakeYoutube(pieceDelayMs = 30)
        val cache = cache(youtube)
        val inner = AudioProxy { call, _, _ -> call.respondText("from youtube") }
        application {
            val rooms = RoomManager(cache.streams, CoroutineScope(SupervisorJob()))
            ytmpModule(rooms, HostSources(search = { _, _ -> error("no search") }, audio = cache.audio(inner), cache = cache), HostOptions(kind = HostKind.SERVER))
        }
        val song = song("s")
        // Unknown to the rooms: streamed as before, not kept.
        assertEquals("from youtube", String(client.get("/api/audio/ytm:s").bodyAsBytes()))

        cache.started(song)
        // A range while it's still coming in, and the whole file at the same time.
        val part = client.get("/api/audio/ytm:s") { header(HttpHeaders.Range, "bytes=30000-39999") }
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertEquals("bytes 30000-39999/50000", part.headers[HttpHeaders.ContentRange])
        assertContentEquals(bytesOf("s").copyOfRange(30_000, 40_000), part.bodyAsBytes())
        assertContentEquals(bytesOf("s"), client.get("/api/audio/ytm:s").bodyAsBytes())

        eventually { cache.has(song.id) }
        assertContentEquals(bytesOf("s").copyOfRange(100, 200), client.get("/api/audio/ytm:s") { header(HttpHeaders.Range, "bytes=100-199") }.bodyAsBytes())
        assertEquals(listOf(song.id), youtube.downloads.toList())
    }

    @Test
    fun `with the setting, a song is only kept from its 2nd play, also what the audio route streams`() = testApplication {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        cache.setKeepRule(plays = 2, days = 90)
        val inner = AudioProxy { call, _, _ -> call.respondText("from youtube") }
        application {
            val rooms = RoomManager(cache.streams, CoroutineScope(SupervisorJob()))
            ytmpModule(rooms, HostSources(search = { _, _ -> error("no search") }, audio = cache.audio(inner), cache = cache), HostOptions(kind = HostKind.SERVER))
        }
        val song = song("k")
        // Next in the room (fetched ahead) and then its first play: it streams, but isn't kept.
        cache.know(song)
        assertContentEquals(bytesOf("k"), client.get("/api/audio/ytm:k").bodyAsBytes())
        cache.started(song)
        assertContentEquals(bytesOf("k"), client.get("/api/audio/ytm:k").bodyAsBytes())
        delay(200)
        assertFalse(cache.has(song.id))
        assertEquals(0, cache.status().songs)

        // Its 2nd play: kept now, from the file it streamed from (no second download).
        now += 24 * 3600_000L
        cache.started(song)
        eventually { cache.has(song.id) }
        assertEquals(listOf(song.id), youtube.downloads.toList())

        // What the phone's player plays: the same rule.
        val other = song("p")
        cache.started(other)
        play(cache, other, listOf(0 to 50_000))
        assertFalse(cache.has(other.id))
        now += 3600_000L
        cache.started(other)
        play(cache, other, listOf(0 to 50_000))
        assertTrue(cache.has(other.id))
    }

    @Test
    fun `a device that may not stream through the host gets YouTube's link for a cached song`() = testApplication {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        play(cache, song("r"), listOf(0 to 50_000))
        application {
            val rooms = RoomManager(cache.streams, CoroutineScope(SupervisorJob()))
            ytmpModule(
                rooms,
                HostSources(search = { _, _ -> error("no search") }, audio = cache.audio(null), cache = cache),
                HostOptions(kind = HostKind.SERVER, mayProxyAudio = { it.request.headers["X-Test-Lan"] == "1" }),
            )
        }
        val outside = createClient { followRedirects = false }
        val answer = outside.get("/api/audio/ytm:r")
        assertEquals(HttpStatusCode.Found, answer.status)
        assertEquals("https://youtube.example/ytm:r", answer.headers[HttpHeaders.Location])
        assertContentEquals(bytesOf("r"), client.get("/api/audio/ytm:r") { header("X-Test-Lan", "1") }.bodyAsBytes())
        // Not cached: refused as before.
        assertEquals(HttpStatusCode.Forbidden, outside.get("/api/audio/ytm:other").status)
    }

    @Test
    fun `cached on this phone lists the songs with their own IDs`() = runBlocking {
        val cache = cache()
        play(cache, song("l1"), listOf(0 to 50_000))
        play(cache, song("l2"), listOf(0 to 50_000))
        val local = LocalMusic()
        local.add(cache.library { "http://phone" })
        val page = local.page(SongCache.LIBRARY_ID)!!
        assertEquals(LocalLibraryKind.CACHE, page.kind)
        assertEquals(setOf("ytm:l1", "ytm:l2"), page.songs.map { it.id }.toSet())
        assertEquals("http://phone/api/local/art/ytm%3Al1?size=120", page.songs.first { it.id == "ytm:l1" }.thumbnails.first().url)
        // One album, though its songs are in the folder Cached; its page works without YouTube.
        assertEquals(1, page.albums.size)
        assertEquals(listOf(SongCache.CACHED), page.folders.map { it.name })
        val album = (page.albums.single() as dev.trashpanda.ytmp.protocol.SearchItem.AlbumResult).album
        assertEquals(2, local.album(album.id)!!.songs.size)
        assertEquals(1, local.summaries().libraries.size)
    }

    @Test
    fun `an empty cache isn't a library in the Local tab`() = runBlocking {
        val local = LocalMusic()
        local.add(cache().library { "http://phone" })
        assertTrue(local.summaries().libraries.isEmpty())
    }

    @Test
    fun `a kept song whose cover didn't come in gets it later, else YouTube's own`() = testApplication {
        var online = false
        val covers = CopyOnWriteArrayList<String>()
        val youtube = FakeYoutube()
        val cache = SongCache(dir, 10_000_000, youtube, youtube, scope, coverOf = { covers += it.id; if (online) byteArrayOf(1, 2, 3) else null }, clock = { now })
        application {
            ytmpModule(RoomManager(cache.streams, CoroutineScope(SupervisorJob())), HostSources(search = { _, _ -> error("no search") }, cache = cache), HostOptions(kind = HostKind.SERVER))
        }
        val art = listOf(Thumbnail("https://lh3.googleusercontent.com/x=w120-h120", 120, 120))
        val song = song("c").copy(thumbnails = art)
        assertTrue(cache.take(song) { it.writeBytes(bytesOf("c")) })
        eventually { covers.isNotEmpty() }
        val outside = createClient { followRedirects = false }
        // Still no internet: YouTube's picture, asked once in a while only.
        val first = outside.get("/api/local/art/ytm:c?size=120")
        assertEquals(HttpStatusCode.Found, first.status)
        assertEquals("https://lh3.googleusercontent.com/x=w120-h120", first.headers[HttpHeaders.Location])
        outside.get("/api/local/art/ytm:c?size=120")
        assertEquals(2, covers.size)
        // Later, with internet: fetched and kept.
        now += 11 * 60_000L
        online = true
        assertContentEquals(byteArrayOf(1, 2, 3), outside.get("/api/local/art/ytm:c?size=120").bodyAsBytes())
        assertEquals(3, covers.size)
        assertContentEquals(byteArrayOf(1, 2, 3), outside.get("/api/local/art/ytm:c?size=544").bodyAsBytes())
        assertEquals(3, covers.size)
    }

    @Test
    fun `a music file without a cover shows the one of the YouTube Music song it is`() = testApplication {
        val cache = cache()
        val local = LocalMusic()
        local.add(object : LocalLibrary {
            override val id = "phone"
            override val name = "Phone"
            override val kind = LocalLibraryKind.PHONE
            override suspend fun tracks() = listOf(LocalTrack("7", "Dream On", "Aerosmith", "Aerosmith", "", null, null, null, 267_000))
            override fun fileUrl(key: String) = "http://phone/$key"
            override fun artUrl(key: String, size: Int) = "http://phone/api/local/art/local%3Aphone%3As%3A$key?size=$size"
            override suspend fun respond(call: io.ktor.server.application.ApplicationCall, key: String, range: String?) = Unit
        })
        application {
            ytmpModule(RoomManager(cache.streams, CoroutineScope(SupervisorJob())), HostSources(search = { _, _ -> error("no search") }, cache = cache, local = local), HostOptions(kind = HostKind.SERVER))
        }
        val outside = createClient { followRedirects = false }
        assertEquals(HttpStatusCode.NotFound, outside.get("/api/local/art/local:phone:s:7").status)
        val ytm = song("d").copy(thumbnails = listOf(Thumbnail("https://lh3.googleusercontent.com/d=w544-h544", 544, 544)))
        cache.setLocalMatch("7", LocalMatch("sig", ytm))
        val answer = outside.get("/api/local/art/local:phone:s:7?size=544")
        assertEquals(HttpStatusCode.Found, answer.status)
        assertEquals("https://lh3.googleusercontent.com/d=w544-h544", answer.headers[HttpHeaders.Location])
    }
}
