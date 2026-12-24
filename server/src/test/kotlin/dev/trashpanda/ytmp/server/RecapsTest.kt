package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.host.SharedGenres
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.ListenedWith
import dev.trashpanda.ytmp.protocol.PlayReport
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.RecapKind
import dev.trashpanda.ytmp.protocol.Song
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecapsTest {
    private val db = Database.open(DatabaseConfig(path = Files.createTempDirectory("ytmp").resolve("ytmp.db").toString()))
    private val history = History(db)
    private val zone = ZoneId.of("Europe/Brussels")
    private val genres = object : SharedGenres {
        override fun knownGenres(songIds: Collection<String>) = songIds.associateWith { if (it == "ytm:old") "Rock" else "" }
        override fun addGenres(found: Map<String, String>) {}
    }
    private val recaps = history.recaps(genres)

    private fun song(id: String, artist: String = "Artist $id", genre: String? = "Pop", podcast: Boolean = false) =
        Song(id, "Song $id", listOf(ArtistRef(null, artist)), null, 180_000, emptyList(), genre = genre, podcast = if (podcast) PodcastRef("p1", "The Show") else null)

    private fun at(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()

    private fun play(
        song: Song,
        at: Long,
        heardMs: Long = 180_000,
        skipped: Boolean = false,
        room: String = "SOLO",
        shared: Boolean = false,
        addedByMe: Boolean = true,
        with: List<ListenedWith> = emptyList(),
    ) = history.add("me", PlayReport(song, at, heardMs, skipped, room, if (shared) "Party" else "Mine", addedByMe, if (addedByMe) "Me" else "Sam", with, shared))

    private fun year(kind: RecapKind = RecapKind.ALL, imports: Boolean = true) =
        recaps.recap("me", at(2026, 1, 1, 0), at(2027, 1, 1, 0), zone, kind, imports, 30_000)

    @Test
    fun `adds up the year`() {
        val a = song("ytm:a")
        val b = song("ytm:b", artist = "Other")
        // Three days in a row, a twice on the second; b once at 2 in the night.
        play(a, at(2026, 3, 1))
        play(a, at(2026, 3, 2, 9))
        play(a, at(2026, 3, 2, 10))
        play(b, at(2026, 3, 3, 2))
        play(b, at(2026, 3, 5, 2))
        // A skip after 5 s doesn't count as a play, but its time does.
        play(a, at(2026, 3, 6), heardMs = 5_000, skipped = true)
        // Not in the year.
        play(b, at(2025, 12, 31, 23))

        val r = year()
        assertEquals(listOf("ytm:a", "ytm:b"), r.topSongs.map { it.song.id })
        assertEquals(3, r.topSongs[0].plays)
        assertEquals(5, r.plays)
        assertEquals((5 * 180_000L + 5_000) / 60_000, r.minutes)
        assertEquals(3, r.streak?.days)
        assertEquals("2026-03-01", r.streak?.from)
        assertEquals(2, r.obsession?.plays)
        assertEquals("2026-03-02", r.obsession?.day)
        assertEquals("ytm:b", r.nightSong?.song?.id)
        assertEquals("ytm:a", r.firstSong?.id)
        assertEquals(12, r.months.size)
        assertEquals(24, r.hours.size)
        // b was heard in 2025 already: new are a and its artist.
        assertEquals(1, r.newSongs)
        assertEquals(1, r.newArtists)
        assertEquals(at(2025, 12, 31, 23), r.historySince)
        assertEquals(listOf("Artist ytm:a", "Other"), r.topArtists.map { it.name })
        assertEquals("Pop", r.topGenres.single().name)
        assertEquals(1.0 / 6, r.skipRate, 1e-9)
    }

    @Test
    fun `parties, people and songs found through them`() {
        val sam = ListenedWith("sam-id", "Sam")
        val x = song("ytm:x")
        val y = song("ytm:y")
        // z you knew already: Sam adding it doesn't make it found through Sam.
        val z = song("ytm:z")
        play(z, at(2026, 6, 1))
        var t = at(2026, 6, 20, 21)
        for (s in listOf(x, y, x, y)) {
            play(s, t, room = "PRTY", shared = true, addedByMe = s != x, with = listOf(sam))
            t += 180_000
        }
        play(z, t, room = "PRTY", shared = true, addedByMe = false, with = listOf(sam))
        // Then x and z on your own, twice.
        for (d in 22..23) {
            play(x, at(2026, 6, d))
            play(z, at(2026, 6, d, 13))
        }

        val r = year()
        val party = assertNotNull(r.biggestParty)
        assertEquals(3, party.songs.size)
        assertEquals(1, party.people)
        assertEquals("Sam", r.buddies.single().name)
        assertEquals(15, r.buddies.single().minutes)
        assertEquals("ytm:x", r.found.single().song.id)
        assertEquals("Sam", r.found.single().addedByName)
        assertEquals(15, r.partyMinutes)
        assertEquals(15, r.soloMinutes)

        val solo = year(RecapKind.SOLO)
        assertNull(solo.biggestParty)
        assertEquals(listOf("ytm:z", "ytm:x"), solo.topSongs.map { it.song.id })
    }

    @Test
    fun `comeback, podcasts, genres from the server's list and the year before`() {
        val old = song("ytm:old", genre = null)
        // Played a lot in 2025 (enough to compare), then left until October 2026.
        for (i in 0 until 60) play(old, at(2025, 3, 1) + i * 3_600_000L)
        for (d in 1..4) play(old, at(2026, 10, d))
        play(song("ep1", podcast = true), at(2026, 10, 5), heardMs = 3_600_000)

        val r = year()
        val back = assertNotNull(r.comeback)
        assertEquals("ytm:old", back.song.id)
        assertEquals(4, back.plays)
        assertTrue(back.gapDays > 500)
        assertEquals("Rock", r.topGenres.single().name)
        assertEquals("The Show", r.podcasts.single().name)
        assertEquals(60, r.podcastMinutes)
        assertEquals(listOf("ytm:old"), r.topSongs.map { it.song.id })
        assertEquals(at(2025, 3, 1), r.numberOneSince)
        val before = assertNotNull(r.lastPeriod)
        assertEquals(180, before.minutes)
        assertTrue(before.risen.isEmpty())
    }

    @Test
    fun `an empty year`() {
        val r = year()
        assertEquals(0, r.plays)
        assertTrue(r.topSongs.isEmpty())
        assertNull(r.historySince)
    }
}
