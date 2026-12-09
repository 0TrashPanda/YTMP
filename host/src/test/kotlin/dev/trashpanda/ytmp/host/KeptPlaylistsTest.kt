package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.core.ResolvedStream
import dev.trashpanda.ytmp.core.StreamResolver
import dev.trashpanda.ytmp.protocol.AlbumRef
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.PlaylistPage
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.SearchItem
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeptPlaylistsTest {
    private val dir = createTempDirectory("song-cache").toFile().apply { deleteOnExit() }
    private val file = createTempDirectory("playlists").toFile().resolve("offline-playlists.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var now = 1_760_000_000_000L

    @AfterTest
    fun stop() = scope.cancel()

    private fun song(id: String) = Song("ytm:$id", "Song $id", listOf(ArtistRef("a1", "Artist")), AlbumRef("b1", "Album"), 200_000, emptyList())

    private class FakeYoutube(private val size: Int = 50_000) : StreamResolver, AudioFiles {
        val downloads = CopyOnWriteArrayList<String>()
        /** Every download asked for, also the ones that failed. */
        val tries = CopyOnWriteArrayList<String>()
        /** Songs YouTube answers with an error, as it words it. */
        val refuse = java.util.concurrent.ConcurrentHashMap<String, Exception>()
        @Volatile
        var offline = false
        /** Runs as each download starts (the owner changing something meanwhile). */
        @Volatile
        var onDownload: (String) -> Unit = {}

        override suspend fun resolveStream(songId: String) = resolve(songId).url

        override suspend fun resolve(songId: String): ResolvedStream {
            refuse[songId]?.let { throw it }
            return ResolvedStream("https://youtube.example/$songId", null)
        }

        override suspend fun download(songId: String, to: File, started: (type: String, size: Long?) -> Unit): String {
            tries += songId
            onDownload(songId)
            if (offline) throw java.io.IOException("No internet")
            refuse[songId]?.let { throw it }
            downloads += songId
            to.writeBytes(ByteArray(size) { i -> if (i in 4..7) "ftyp"[i - 4].code.toByte() else i.toByte() })
            return SongFiles.MP4
        }
    }

    /** The account: its playlists and their songs (in parts of [partSize]). */
    private class FakeAccount(val partSize: Int = 100) {
        val playlists = LinkedHashMap<String, MutableList<Song>>()
        val reads = CopyOnWriteArrayList<String>()
        @Volatile
        var offline = false
        @Volatile
        var signedIn = true

        fun library(): List<SearchItem.PlaylistResult>? {
            if (offline) throw java.io.IOException("No internet")
            if (!signedIn) return null
            return playlists.map { (id, songs) -> SearchItem.PlaylistResult(id, "List $id", null, songs.size, emptyList()) }
        }

        fun part(id: String, more: String?): PlaylistPage {
            if (offline) throw java.io.IOException("No internet")
            reads += id
            val songs = playlists[id] ?: throw SourceException("Couldn't find this playlist")
            val from = more?.toInt() ?: 0
            val to = minOf(songs.size, from + partSize)
            return PlaylistPage(id, if (more == null) "List $id" else "", null, null, emptyList(), songs.subList(from, to).toList(), more = if (to < songs.size) "$to" else null)
        }
    }

    private fun cache(youtube: FakeYoutube, maxBytes: Long = 10_000_000) =
        SongCache(dir, maxBytes, youtube, youtube, scope, coverOf = { null }, clock = { now }, fetchDelayMs = 0)

    private fun kept(cache: SongCache, account: FakeAccount) =
        KeptPlaylists(cache, file, { account.library() }, { id, more -> account.part(id, more) }, scope, clock = { now }, gapMs = 0, readGapMs = 0, changeDelayMs = 0).also {
            cache.kept = it::keptSongs
            cache.playlists = { it.complete() }
        }

    private suspend fun eventually(check: suspend () -> Boolean) = withTimeout(10_000) {
        while (!check()) delay(20)
    }

    @Test
    fun `a playlist kept offline comes in, shows as complete, and keeps up with new songs`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount(partSize = 2)
        account.playlists["PL1"] = mutableListOf(song("a"), song("b"), song("c"))
        account.playlists["PL2"] = mutableListOf(song("x"))
        val playlists = kept(cache, account)
        playlists.round()
        // Read, but nothing kept yet: no songs fetched, nothing complete.
        assertTrue(youtube.downloads.isEmpty())
        assertTrue(playlists.complete().isEmpty())

        playlists.keep("PL1", true)
        playlists.round()
        assertEquals(listOf("ytm:a", "ytm:b", "ytm:c"), youtube.downloads.toList())
        assertEquals(listOf("PL1"), playlists.complete().map { it.id })
        assertEquals(listOf("ytm:a", "ytm:b", "ytm:c"), playlists.complete().single().keys)
        val status = playlists.status().single()
        assertTrue(status.kept)
        assertEquals(3 to 3, status.songs to status.here)

        // A song added (in the app, or elsewhere: the library's count changes): not complete until it's here too.
        account.playlists.getValue("PL1") += song("d")
        youtube.offline = true
        playlists.round()
        assertTrue(playlists.complete().isEmpty())
        assertEquals(3 to 4, playlists.status().single().let { it.here to it.songs })
        youtube.offline = false
        playlists.round()
        assertEquals(listOf("PL1"), playlists.complete().map { it.id })
    }

    @Test
    fun `a playlist no longer kept stops coming in, also during a round`() = runBlocking {
        // Seen on the emulator: stopped after its first song, the round still fetched all 20.
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        account.playlists["PL1"] = mutableListOf(song("a"), song("b"), song("c"))
        account.playlists["PL2"] = mutableListOf(song("x"), song("y"))
        val playlists = kept(cache, account)
        playlists.keep("PL1", true)
        playlists.keep("PL2", true)
        youtube.onDownload = { if (it == "ytm:a") playlists.keep("PL1", false) }
        playlists.round()
        // PL2 is still kept: it comes in.
        assertEquals(listOf("ytm:a", "ytm:x", "ytm:y"), youtube.tries.toList())
    }

    @Test
    fun `offline it keeps what it read, also after a restart`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        account.playlists["PL1"] = mutableListOf(song("a"), song("b"))
        kept(cache, account).apply { keep("PL1", true); round() }
        account.offline = true
        val again = kept(cache, account)
        assertFailsWith<java.io.IOException> { again.round() }
        assertEquals(listOf("PL1"), again.complete().map { it.id })
        assertTrue(again.isKept("PL1"))
    }

    @Test
    fun `a playlist whose songs are all here anyway shows, one that's almost there doesn't`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        account.playlists["full"] = mutableListOf(song("a"), song("b"))
        account.playlists["almost"] = mutableListOf(song("a"), song("c"))
        val playlists = kept(cache, account)
        // Played (and so cached) without any playlist kept.
        cache.fetch(song("a"))
        cache.fetch(song("b"))
        playlists.round()
        assertEquals(listOf("full"), playlists.complete().map { it.id })
        val local = LocalMusic().apply { add(cache.library { "http://phone" }) }
        val page = local.page(SongCache.LIBRARY_ID)!!
        val list = page.playlists.single()
        assertEquals("List full", list.title)
        assertEquals(listOf("ytm:a", "ytm:b"), list.songs.map { page.songs[it].id })
    }

    @Test
    fun `Local lists every playlist it knows, the songs not here as missing in their places`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        account.playlists["full"] = mutableListOf(song("a"), song("b"))
        account.playlists["almost"] = mutableListOf(song("c"), song("a"), song("d"))
        account.playlists["none"] = mutableListOf(song("x"))
        val playlists = kept(cache, account)
        cache.playlists = { playlists.known() }
        cache.fetch(song("a"))
        cache.fetch(song("b"))
        playlists.round()
        val local = LocalMusic().apply { add(cache.library { "http://phone" }) }
        val page = local.page(SongCache.LIBRARY_ID)!!
        assertEquals(listOf("List almost", "List full", "List none"), page.playlists.map { it.title })
        val almost = page.playlists.first()
        assertEquals(listOf("ytm:a"), almost.songs.map { page.songs[it].id })
        assertEquals(listOf("ytm:c", "ytm:d"), almost.missing.map { it.id })
        assertEquals(listOf(0, 2), almost.missingAt)
        assertTrue(page.playlists[1].missing.isEmpty())
        assertEquals(listOf("ytm:x"), page.playlists[2].missing.map { it.id })
        // Offline, after a restart: still all there.
        account.offline = true
        val again = kept(cache, account)
        cache.playlists = { again.known() }
        assertEquals(setOf("full", "almost", "none"), again.known().map { it.id }.toSet())
    }

    @Test
    fun `songs of kept playlists go last when room is needed, and Clear cache leaves them`() = runBlocking {
        // 3 MB songs, 10 MB: three fit under 90 %.
        val youtube = FakeYoutube(size = 3_000_000)
        val cache = cache(youtube, maxBytes = 10_000_000)
        val account = FakeAccount()
        account.playlists["PL1"] = mutableListOf(song("a"), song("b"))
        val playlists = kept(cache, account)
        playlists.keep("PL1", true)
        playlists.round()
        cache.fetch(song("other1"))
        cache.fetch(song("other2"))
        eventually { cache.songCount == 3 }
        assertTrue(cache.has("ytm:a") && cache.has("ytm:b"))
        cache.clear()
        assertEquals(setOf("ytm:a", "ytm:b"), cache.songIds().toSet())
        // No longer kept: they're ordinary cached songs, going like the others.
        playlists.keep("PL1", false)
        cache.clear()
        assertEquals(0, cache.songCount)
    }

    @Test
    fun `a kept playlist that doesn't fit says so`() = runBlocking {
        val youtube = FakeYoutube(size = 3_000_000)
        val cache = cache(youtube, maxBytes = 10_000_000)
        val account = FakeAccount()
        account.playlists["big"] = (1..6).map { song("s$it") }.toMutableList()
        val playlists = kept(cache, account)
        playlists.keep("big", true)
        playlists.round()
        assertEquals("full", playlists.waiting)
        assertEquals("List big", playlists.full)
        assertEquals(3, youtube.downloads.size)
    }

    @Test
    fun `the most played playlists are kept, not Liked music, only ones that fit`() = runBlocking {
        val youtube = FakeYoutube(size = 1_000_000)
        val cache = cache(youtube, maxBytes = 10_000_000)
        // So a song here is known to be about 1 MB.
        cache.fetch(song("seed"))
        val account = FakeAccount()
        account.playlists["LM"] = (1..3).map { song("liked$it") }.toMutableList()
        account.playlists["often"] = mutableListOf(song("o1"), song("o2"))
        account.playlists["sometimes"] = mutableListOf(song("s1"))
        account.playlists["never"] = mutableListOf(song("n1"))
        account.playlists["huge"] = (1..20).map { song("h$it") }.toMutableList()
        fun played(id: String, times: Int) = repeat(times) { cache.importPlays(listOf(song(id) to now - it * 86_400_000L)) }
        played("liked1", 9)
        played("h1", 8)
        played("o1", 5)
        played("o2", 2)
        played("s1", 3)
        val playlists = kept(cache, account)
        playlists.set(2)
        playlists.round()
        // "huge" is played more but doesn't fit; Liked music has its own setting.
        assertEquals(setOf("often", "sometimes"), playlists.status().filter { it.mostPlayed }.map { it.id }.toSet())
        assertEquals(setOf("ytm:seed", "ytm:o1", "ytm:o2", "ytm:s1"), youtube.downloads.toSet())
        assertEquals(setOf("often", "sometimes"), playlists.complete().map { it.id }.toSet())
        playlists.set(1)
        playlists.round()
        assertEquals(listOf("often"), playlists.status().filter { it.mostPlayed }.map { it.id })
        // Off the list: its song stays cached like any other song (and the playlist is still all here).
        assertTrue(cache.has("ytm:s1"))
    }

    @Test
    fun `podcast episodes can't be kept in the cache, so such a playlist isn't complete`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        val episode = song("ep").copy(podcast = PodcastRef("p1", "A podcast"))
        account.playlists["mixed"] = mutableListOf(song("a"), episode)
        val playlists = kept(cache, account)
        playlists.keep("mixed", true)
        playlists.round()
        assertEquals(listOf("ytm:a"), youtube.downloads.toList())
        val status = playlists.status().single()
        assertEquals(1, status.here)
        assertEquals(1, status.notKept)
        assertTrue(playlists.complete().isEmpty())
    }

    @Test
    fun `a playlist the app shows whole or changes is up to date at once`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        account.playlists["PL1"] = mutableListOf(song("a"))
        val playlists = kept(cache, account)
        playlists.keep("PL1", true)
        playlists.round()
        assertEquals(listOf("PL1"), playlists.complete().map { it.id })
        // The page shows it with a new song: known at once (not complete now).
        playlists.seen(PlaylistPage("PL1", "List PL1", null, null, emptyList(), listOf(song("a"), song("b"))))
        assertTrue(playlists.complete().isEmpty())
        // A song removed in the app: read again (the library's count is the same as before).
        account.playlists["PL1"] = mutableListOf(song("a"))
        playlists.changed("PL1")
        val reads = account.reads.size
        playlists.round()
        assertTrue(account.reads.size > reads)
        assertEquals(listOf("PL1"), playlists.complete().map { it.id })
    }

    // The phone's logs: the same age-restricted song tried 9 times in a week, every round.
    @Test
    fun `songs YouTube won't give aren't tried again every round, also after a restart`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        // As yt-dlp words it (the module's message, or the phone's own Python's).
        youtube.refuse["ytm:age"] = SourceException("Sign in to confirm your age. This video may be inappropriate for some users. Use --cookies-from-browser or --cookies for the authentication.")
        youtube.refuse["ytm:signin"] = SourceException("Please sign in. This helps protect our community. Use --cookies-from-browser or --cookies for the authentication.")
        youtube.refuse["ytm:gone"] = RemoteSourceModule.ModuleException("unavailable", "Video unavailable. This video is not available")
        account.playlists["PL1"] = mutableListOf(song("a"), song("age"), song("signin"), song("gone"), song("b"))
        val playlists = kept(cache, account)
        playlists.keep("PL1", true)
        // Three in a row that YouTube won't give don't stop the playlist (they aren't "no internet").
        playlists.round()
        assertEquals(listOf("ytm:a", "ytm:age", "ytm:signin", "ytm:gone", "ytm:b"), youtube.tries.toList())
        assertTrue(cache.has("ytm:a") && cache.has("ytm:b"))

        // The next round leaves them.
        playlists.round()
        assertEquals(5, youtube.tries.size)

        // So does the app after a restart.
        cache.saveNow()
        val cache2 = cache(youtube)
        val again = kept(cache2, account)
        again.round()
        assertEquals(5, youtube.tries.size)
        assertTrue(cache2.gaveUp("ytm:age"))

        // A month on they're tried again (the owner may have signed in, the song may be back).
        now += SongCache.GIVE_UP_MS
        youtube.refuse.remove("ytm:gone")
        again.round()
        assertEquals(listOf("ytm:age", "ytm:signin", "ytm:gone"), youtube.tries.drop(5))
        assertTrue(cache2.has("ytm:gone"))
        assertFalse(cache2.gaveUp("ytm:gone"))
    }

    @Test
    fun `no internet and YouTube's bot check are tried again next round`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        val account = FakeAccount()
        youtube.refuse["ytm:bot"] = SourceBlockedException("Sign in to confirm you're not a bot. This helps protect our community.")
        youtube.refuse["ytm:net"] = java.io.IOException("Connection reset by peer")
        youtube.refuse["ytm:odd"] = SourceException("Failed to extract any player response; please report this issue")
        account.playlists["PL1"] = mutableListOf(song("bot"), song("net"), song("odd"))
        val playlists = kept(cache, account)
        playlists.keep("PL1", true)
        // Three in a row: no internet, or the bot check: the round stops (later, as before).
        assertFailsWith<IllegalStateException> { playlists.round() }
        assertEquals(listOf("ytm:bot", "ytm:net", "ytm:odd"), youtube.tries.toList())
        assertFalse(cache.gaveUp("ytm:bot") || cache.gaveUp("ytm:net") || cache.gaveUp("ytm:odd"))

        cache.saveNow()
        val again = kept(cache(youtube), account)
        youtube.refuse.clear()
        again.round()
        assertEquals(listOf("ytm:bot", "ytm:net", "ytm:odd"), youtube.tries.drop(3))
    }

    @Test
    fun `a song YouTube wouldn't give is tried again once it plays`() = runBlocking {
        val youtube = FakeYoutube()
        val cache = cache(youtube)
        youtube.refuse["ytm:age"] = SourceException("Sign in to confirm your age. This video may be inappropriate for some users.")
        assertFalse(cache.fetch(song("age")))
        assertTrue(cache.gaveUp("ytm:age"))
        assertFalse(cache.fetch(song("age")))
        assertEquals(1, youtube.tries.size)
        // Asked for (Download's *keep offline*): tried all the same.
        assertFalse(cache.fetch(song("age"), asked = true))
        assertEquals(2, youtube.tries.size)

        // Signed in now: a room plays it (its stream is looked up through the cache).
        youtube.refuse.clear()
        cache.streams.resolve("ytm:age")
        assertFalse(cache.gaveUp("ytm:age"))
        assertTrue(cache.fetch(song("age")))
    }

    @Test
    fun `what lasts long is told from what doesn't`() {
        val lasts = listOf(
            "Sign in to confirm your age. This video may be inappropriate for some users.",
            "Please sign in. This helps protect our community. Use --cookies-from-browser",
            "Video unavailable. This video is not available",
            "Video unavailable. This video is private",
            "This video has been removed by the uploader",
            "YouTube Music doesn't have that song",
            "Join this channel to get access to members-only content like this video",
        )
        val passes = listOf(
            "Sign in to confirm you\u2019re not a bot. This helps protect our community.",
            "Sign in to confirm you're not a bot",
            "Video unavailable. This content isn't available, try again later.",
            "Failed to extract any player response; please report this issue",
            "No content returned by the server.",
            "YouTube answered 403",
        )
        for (m in lasts) assertTrue(SongCache.lastsLong(SourceException(m)), m)
        for (m in passes) assertFalse(SongCache.lastsLong(SourceException(m)), m)
        assertFalse(SongCache.lastsLong(SourceBlockedException("Video unavailable")))
        assertFalse(SongCache.lastsLong(java.io.IOException("Video unavailable")))
    }
}
