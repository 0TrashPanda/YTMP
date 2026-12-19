package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.AlbumRef
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.Thumbnail
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackedSongTest {
    private val song = Song(
        "ytm:dQw4w9WgXcQ", "Never Gonna Give You Up", listOf(ArtistRef("UCuAXFkgsw1L7xaCfnd5JJOw", "Rick Astley")), AlbumRef("MPREb_abcdefghijk", "Whenever"), 213_000,
        listOf(60, 120, 544).map { Thumbnail("https://lh3.googleusercontent.com/abcdefghijklmnopqrstuvwxyz=w$it-h$it-l90-rj", it, it) },
    )

    @Test
    fun `any song comes back the same, and takes much less space`() {
        val others = listOf(
            song.copy(id = "local:music:song:x", title = "夜に駆ける \"é\" \n", artists = emptyList(), album = null, thumbnails = emptyList(), explicit = true, genre = "Metal"),
            song.copy(title = "x".repeat(20_000), podcast = PodcastRef("p", "Podcast")),
        )
        for (s in others + song) assertEquals(s, PackedSong.unpack(PackedSong.pack(s)))
        assertTrue(PackedSong.pack(song).size < 150)
    }

    /** As this version wrote it: it must stay readable (the words known beforehand never change). */
    @Test
    fun `a song kept by the first version is still read`() {
        assertEquals(song, PackedSong.unpack(Base64.getDecoder().decode("AUOKwpTAcpNyy/D0iORApNj0Sy1LLVJwz8/LS1RwB2Zrhcj8UoXQAuyRXOoY4ZadXlxu6GNekeiclpdi6uXlX46IwaDM5GwFx2KgyZU44zsxKRmYUNMzMrOyERrDM1LzQA7BSAKGxpQkASS7cnLz8gsKi4pLSsvKKyqraJA48FlGk2SDz0KaJSgA")))
    }
}
