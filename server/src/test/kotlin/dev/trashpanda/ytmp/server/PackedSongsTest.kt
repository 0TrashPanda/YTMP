package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.AlbumRef
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.Thumbnail
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackedSongsTest {
    private val file = File.createTempFile("ytmp", ".db").also { it.delete() }
    private val db = Database.open(DatabaseConfig(path = file.path))
    private val song = Song(
        "ytm:dQw4w9WgXcQ", "Never Gonna Give You Up", listOf(ArtistRef("UCuAXFkgsw1L7xaCfnd5JJOw", "Rick Astley")), AlbumRef("MPREb_abcdefghijk", "Whenever"), 213_000,
        listOf(60, 120, 544).map { Thumbnail("https://lh3.googleusercontent.com/abcdefghijklmnopqrstuvwxyz=w$it-h$it-l90-rj", it, it) },
    )

    @AfterTest
    fun close() {
        db.close()
        file.delete()
    }

    private fun parts() = db.use { c -> c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM song_parts").use { it.next(); it.getInt(1) } } }

    @Test
    fun `any song comes back the same, and what songs share is kept once`() {
        val others = listOf(
            song.copy(id = "local:music:song:x", title = "夜に駆ける \"é\" \n", artists = emptyList(), album = null, thumbnails = emptyList(), explicit = true, genre = "Metal"),
            song.copy(id = "ytm:other", title = "", artists = song.artists + ArtistRef(null, "é")),
            song.copy(title = "x".repeat(20_000), podcast = PodcastRef("p", "Podcast"), artists = List(300) { ArtistRef(null, "$it") }),
            song.copy(thumbnails = listOf(Thumbnail("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", 480, 360))),
        )
        for (s in others + song) {
            val data = db.transaction { c -> PackedSongs().pack(c, s.id, s) }
            assertEquals(s, db.use { c -> PackedSongs().unpack(c, s.id, data) })
        }
        // Kept under another ID than its own (too long a one is cut off): still its own.
        assertEquals(song, db.transaction { c -> PackedSongs().unpack(c, "other", PackedSongs().pack(c, "other", song)) })
        // Two artists, one cover.
        assertEquals(3, parts())
        assertTrue(db.transaction { c -> PackedSongs().pack(c, song.id, song) }.size < 60)
    }

    @Test
    fun `a part that was undone is kept again`() {
        val songs = PackedSongs()
        runCatching { db.transaction { c -> songs.unpack(c, song.id, songs.pack(c, song.id, song)); error("undone") } }
        assertEquals(0, parts())
        val data = db.transaction { c -> songs.pack(c, song.id, song) }
        assertEquals(song, db.use { c -> PackedSongs().unpack(c, song.id, data) })
    }

    /** As this version wrote them: they must stay readable (the words known beforehand never change). */
    @Test
    fun `a song kept by the first version is still read`() {
        fun bytes(text: String) = Base64.getDecoder().decode(text)
        db.use { c ->
            for ((n, data) in KEPT_PARTS) c.prepareStatement("INSERT INTO song_parts (n, data) VALUES (?, ?)").use { it.setLong(1, n); it.setBytes(2, bytes(data)); it.executeUpdate() }
            assertEquals(song, PackedSongs().unpack(c, song.id, bytes(KEPT)))
        }
    }

    private companion object {
        const val KEPT = "AgEB6WXXBKq00XNV7hXCgxvll1qWWqTgnp+Xl6jgDsyICpH5pQqhBeg2GBqTagMA"
        val KEPT_PARTS = mapOf(230293293110722L to "wxq1iUnJwGSVnpGZlY3wQHhGal5qWWoRBbGNZG5Obl5+QWFRcUlpWXlFZRUN0gE+y2iSQvBZSELaAQA=", 256623608375988L to "g7u01DHCLTu9uNzQx7wi0TktL8XUy8u/HOH+oMzkbAXHYqC9lUq1AA==")
    }
}
