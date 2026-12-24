package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.host.SharedGenres
import dev.trashpanda.ytmp.protocol.ListenedWith
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Recap
import dev.trashpanda.ytmp.protocol.RecapBuddy
import dev.trashpanda.ytmp.protocol.RecapComeback
import dev.trashpanda.ytmp.protocol.RecapCompare
import dev.trashpanda.ytmp.protocol.RecapCount
import dev.trashpanda.ytmp.protocol.RecapFound
import dev.trashpanda.ytmp.protocol.RecapKind
import dev.trashpanda.ytmp.protocol.RecapMonth
import dev.trashpanda.ytmp.protocol.RecapObsession
import dev.trashpanda.ytmp.protocol.RecapParty
import dev.trashpanda.ytmp.protocol.RecapRise
import dev.trashpanda.ytmp.protocol.RecapSong
import dev.trashpanda.ytmp.protocol.RecapStreak
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.serialization.builtins.ListSerializer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Recaps (docs/features/music/history-and-recommendations.md#recap): an account's history over
 * a period, added up. Read-only: nothing is stored.
 */
class Recaps(private val db: Database, private val genres: SharedGenres? = null) {
    private val listenedWith = ListSerializer(ListenedWith.serializer())

    fun recap(accountId: String, from: Long, to: Long, zone: ZoneId, kind: RecapKind, imports: Boolean, minHeardMs: Long): Recap = db.use { c ->
        // Everything before the period, light (when each song and artist was heard): for "new to
        // you", the comeback, when you first heard your number one and the period before.
        val earlier = ArrayList<Earlier>()
        c.prepareStatement("SELECT song_id, artists, played_at, heard_ms, skipped, shared, import_id FROM plays WHERE account_id = ? AND played_at < ?").use {
            it.setString(1, accountId)
            it.setLong(2, from)
            it.executeQuery().use { rows ->
                while (rows.next()) {
                    earlier += Earlier(
                        rows.getString(1), primaryArtist(rows.getString(2)), rows.getLong(3), rows.getLong(4),
                        rows.getBoolean(5), rows.getBoolean(6), rows.getString(7).isNotEmpty(),
                    )
                }
            }
        }
        val plays = ArrayList<RecapPlay>()
        c.prepareStatement("SELECT * FROM plays WHERE account_id = ? AND played_at >= ? AND played_at < ? ORDER BY played_at").use {
            it.setString(1, accountId)
            it.setLong(2, from)
            it.setLong(3, to)
            it.executeQuery().use { rows ->
                while (rows.next()) {
                    plays += RecapPlay(
                        song = ProtocolJson.decodeFromString(Song.serializer(), rows.getString("song")),
                        artist = primaryArtist(rows.getString("artists")),
                        playedAt = rows.getLong("played_at"),
                        heardMs = rows.getLong("heard_ms"),
                        skipped = rows.getBoolean("skipped"),
                        shared = rows.getBoolean("shared"),
                        imported = rows.getString("import_id").isNotEmpty(),
                        roomCode = rows.getString("room_code"),
                        roomName = rows.getString("room_name"),
                        addedByMe = rows.getBoolean("added_by_me"),
                        addedByName = rows.getString("added_by_name"),
                        listenedWith = ProtocolJson.decodeFromString(listenedWith, rows.getString("listened_with")),
                    )
                }
            }
        }
        // Songs heard before genres existed (and Takeout's) get the genre the server's list has.
        val missing = plays.filter { it.song.genre == null && it.song.podcast == null }.map { it.song.id }.distinct()
        val known = if (missing.isEmpty()) emptyMap() else genres?.knownGenres(missing).orEmpty()
        val filled = if (known.isEmpty()) plays else plays.map { p ->
            known[p.song.id]?.takeIf { p.song.genre == null && it.isNotEmpty() }?.let { p.copy(song = p.song.copy(genre = it)) } ?: p
        }
        build(filled, earlier, from, to, zone, kind, imports, minHeardMs)
    }

    /** A play in the period. */
    data class RecapPlay(
        val song: Song,
        val artist: String,
        val playedAt: Long,
        val heardMs: Long,
        val skipped: Boolean,
        val shared: Boolean,
        val imported: Boolean,
        val roomCode: String,
        val roomName: String,
        val addedByMe: Boolean,
        val addedByName: String,
        val listenedWith: List<ListenedWith>,
    )

    /** A play before the period. */
    data class Earlier(val songId: String, val artist: String, val playedAt: Long, val heardMs: Long, val skipped: Boolean, val shared: Boolean, val imported: Boolean)

    companion object {
        private const val TOP_SONGS = 50
        private const val TOP_ARTISTS = 50
        private const val TOP_SMALL = 10

        /** A new party session after this long without a song in the room. */
        private const val PARTY_GAP_MS = 60 * 60_000L

        /** A song not played for this long and then played again is a comeback. */
        private const val COMEBACK_DAYS = 90

        /** The period before is compared only when it had at least this many plays. */
        private const val COMPARE_MIN_PLAYS = 50

        /** The first artist of the `artists` column ("A, B"). */
        fun primaryArtist(artists: String): String = artists.substringBefore(", ").trim()

        private fun minutes(ms: Long) = ms / 60_000

        fun build(
            all: List<RecapPlay>,
            earlierAll: List<Earlier>,
            from: Long,
            to: Long,
            zone: ZoneId,
            kind: RecapKind,
            imports: Boolean,
            minHeardMs: Long,
        ): Recap {
            fun keep(shared: Boolean, imported: Boolean) =
                (imports || !imported) && when (kind) {
                    RecapKind.ALL -> true
                    RecapKind.SOLO -> !shared
                    RecapKind.PARTY -> shared
                }
            val plays = all.filter { keep(it.shared, it.imported) }
            val earlier = earlierAll.filter { keep(it.shared, it.imported) }
            val historySince = (earlierAll.minOfOrNull { it.playedAt } ?: all.minOfOrNull { it.playedAt })
            if (plays.isEmpty()) return Recap(from, to, historySince)

            fun counts(p: RecapPlay) = p.heardMs >= minHeardMs || !p.skipped
            val music = plays.filter { it.song.podcast == null }
            val counted = music.filter(::counts)
            fun day(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
            fun hour(at: Long): Int = Instant.ofEpochMilli(at).atZone(zone).hour

            fun topSongs(list: List<RecapPlay>, limit: Int): List<RecapSong> = list.groupBy { it.song.id }.values
                .sortedWith(compareByDescending<List<RecapPlay>> { it.size }.thenByDescending { g -> g.sumOf { it.heardMs } })
                .take(limit)
                .map { g -> RecapSong(g.last().song, g.size, minutes(g.sumOf { it.heardMs })) }

            fun topBy(list: List<RecapPlay>, limit: Int, key: (RecapPlay) -> String?, id: (RecapPlay) -> String? = { null }): List<RecapCount> =
                list.mapNotNull { p -> key(p)?.takeIf { it.isNotBlank() }?.let { it to p } }
                    .groupBy({ it.first }, { it.second }).entries
                    .sortedWith(compareByDescending<Map.Entry<String, List<RecapPlay>>> { it.value.size }.thenByDescending { e -> e.value.sumOf { it.heardMs } })
                    .take(limit)
                    .map { (name, g) ->
                        val song = g.groupBy { it.song.id }.values.maxBy { it.size }.last().song
                        RecapCount(name, g.size, minutes(g.sumOf { it.heardMs }), song, g.firstNotNullOfOrNull(id))
                    }

            val topSongs = topSongs(counted, TOP_SONGS)
            val topArtists = topBy(counted, TOP_ARTISTS, { it.artist }, { it.song.artists.firstOrNull()?.id })
            val topAlbums = topBy(counted, TOP_SMALL, { it.song.album?.name }, { it.song.album?.id })
            val topGenres = topBy(counted, TOP_SMALL, { it.song.genre })
            val podcastPlays = plays.filter { it.song.podcast != null }
            val podcasts = topBy(podcastPlays, TOP_SMALL, { it.song.podcast?.name }, { it.song.podcast?.id })

            // Calendar months in the period.
            val months = ArrayList<RecapMonth>()
            val byMonth = plays.groupBy { day(it.playedAt).withDayOfMonth(1) }
            var month = day(from).withDayOfMonth(1)
            val last = day(to - 1).withDayOfMonth(1)
            while (!month.isAfter(last) && months.size < 120) {
                val g = byMonth[month].orEmpty()
                months += RecapMonth(month.toString().take(7), minutes(g.sumOf { it.heardMs }), topSongs(g.filter { it.song.podcast == null && counts(it) }, 1).firstOrNull()?.song)
                month = month.plusMonths(1)
            }
            val hours = LongArray(24).also { h -> plays.forEach { h[hour(it.playedAt)] += it.heardMs } }.map(::minutes)

            val obsession = counted.groupBy { day(it.playedAt) to it.song.id }.entries.maxWithOrNull(
                compareBy<Map.Entry<Pair<LocalDate, String>, List<RecapPlay>>> { it.value.size }.thenBy { -it.key.first.toEpochDay() },
            )?.takeIf { it.value.size >= 2 }?.let { (k, g) -> RecapObsession(g.last().song, g.size, k.first.toString()) }

            val days = counted.map { day(it.playedAt) }.toSortedSet()
            var streak: RecapStreak? = null
            run {
                var start: LocalDate? = null
                var prev: LocalDate? = null
                fun close() {
                    val s = start ?: return
                    val e = prev!!
                    val n = ChronoUnit.DAYS.between(s, e).toInt() + 1
                    if (n >= 2 && n > (streak?.days ?: 0)) streak = RecapStreak(n, s.toString(), e.toString())
                }
                for (d in days) {
                    if (prev == null || d != prev!!.plusDays(1)) { close(); start = d }
                    prev = d
                }
                close()
            }

            val nightSong = topSongs(counted.filter { hour(it.playedAt) < 5 }, 1).firstOrNull()?.takeIf { it.plays >= 2 }
            val morningSong = topSongs(counted.filter { hour(it.playedAt) in 5..9 }, 1).firstOrNull()?.takeIf { it.plays >= 2 }

            // New to you, and the comeback: when each song was heard before.
            val earlierMusic = earlier.filter { it.heardMs >= minHeardMs || !it.skipped }
            val songsBefore = earlierMusic.mapTo(HashSet()) { it.songId }
            val artistsBefore = earlierMusic.mapTo(HashSet()) { it.artist }
            val songIds = counted.mapTo(LinkedHashSet()) { it.song.id }
            val artistNames = counted.mapTo(LinkedHashSet()) { it.artist }
            val lastBefore = HashMap<String, Long>()
            for (e in earlierMusic) lastBefore.merge(e.songId, e.playedAt, ::maxOf)
            var comeback: RecapComeback? = null
            for ((id, g) in counted.groupBy { it.song.id }) {
                var prev = lastBefore[id] ?: continue
                var best: Pair<Int, Long>? = null
                for (p in g) {
                    val gap = ChronoUnit.DAYS.between(Instant.ofEpochMilli(prev), Instant.ofEpochMilli(p.playedAt)).toInt()
                    if (gap >= COMEBACK_DAYS && best == null) best = gap to p.playedAt
                    prev = p.playedAt
                }
                val (gap, back) = best ?: continue
                val after = g.count { it.playedAt >= back }
                if (after >= 3 && after > (comeback?.plays ?: 0)) comeback = RecapComeback(g.last().song, gap, back, after)
            }
            val numberOneSince = topSongs.firstOrNull()?.let { top ->
                earlierMusic.filter { it.songId == top.song.id }.minOfOrNull { it.playedAt } ?: counted.first { it.song.id == top.song.id }.playedAt
            }

            // The period before, as long as this one.
            val prevFrom = from - (to - from)
            val previous = earlierMusic.filter { it.playedAt >= prevFrom }
            val lastPeriod = if (previous.size < COMPARE_MIN_PLAYS) null else {
                val before = previous.groupingBy { it.artist }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
                val nowNames = topArtists.map { it.name }
                RecapCompare(
                    minutes = minutes(earlier.filter { it.playedAt >= prevFrom }.sumOf { it.heardMs }),
                    risen = nowNames.take(5).mapIndexedNotNull { i, name ->
                        val was = before.indexOf(name).let { if (it < 0 || it >= 50) 0 else it + 1 }
                        if (was == 0 || was > i + 1) RecapRise(name, was, i + 1) else null
                    },
                    dropped = before.take(5).filter { it !in nowNames },
                )
            }

            // Parties.
            val solo = plays.filter { !it.shared }
            val party = plays.filter { it.shared }
            var biggest: RecapParty? = null
            for ((_, room) in party.groupBy { it.roomCode }) {
                var session = ArrayList<RecapPlay>()
                fun close() {
                    if (session.size < 3) return
                    val start = session.first().playedAt
                    val end = session.last().let { it.playedAt + it.heardMs }
                    if (end - start > (biggest?.let { it.end - it.start } ?: 0)) {
                        val people = session.flatMap { p -> p.listenedWith.map { it.accountId ?: "name:${it.name}" } }.toSet().size
                        biggest = RecapParty(session.last().roomName, start, end, minutes(session.sumOf { it.heardMs }), people, session.map { it.song }.distinctBy { it.id }.take(200))
                    }
                }
                for (p in room) {
                    if (session.isNotEmpty() && p.playedAt - session.last().let { it.playedAt + it.heardMs } > PARTY_GAP_MS) { close(); session = ArrayList() }
                    session += p
                }
                close()
            }
            val buddies = party.flatMap { p -> p.listenedWith.map { (it.accountId ?: "name:${it.name}") to (it to p) } }
                .groupBy({ it.first }, { it.second }).values
                .map { g ->
                    val who = g.last().first
                    val heard = g.map { it.second }
                    val music2 = heard.filter { it.song.podcast == null && counts(it) }
                    RecapBuddy(who.name, who.accountId, minutes(heard.sumOf { it.heardMs }), topSongs(music2, 1).firstOrNull()?.song,
                        music2.groupingBy { it.artist }.eachCount().maxByOrNull { it.value }?.key)
                }
                .sortedByDescending { it.minutes }.filter { it.minutes > 0 }.take(TOP_SMALL)
            val found = party.filter { !it.addedByMe && it.song.podcast == null && it.song.id !in songsBefore }
                .groupBy { it.song.id }
                .mapNotNull { (id, g) ->
                    val first = g.first()
                    // New to you then: not heard before that party (in the period either).
                    if (plays.any { it.song.id == id && it.playedAt < first.playedAt }) return@mapNotNull null
                    val later = solo.count { it.song.id == id && it.playedAt > first.playedAt && counts(it) }
                    if (later >= 2) RecapFound(first.song, first.addedByName, later) else null
                }
                .sortedByDescending { it.laterPlays }.take(TOP_SMALL)

            val first = music.firstOrNull()
            return Recap(
                from = from,
                to = to,
                historySince = historySince,
                minutes = minutes(plays.sumOf { it.heardMs }),
                podcastMinutes = minutes(podcastPlays.sumOf { it.heardMs }),
                plays = counted.size,
                songs = songIds.size,
                artists = artistNames.size,
                newSongs = songIds.count { it !in songsBefore },
                newArtists = artistNames.count { it !in artistsBefore },
                skipRate = if (music.isEmpty()) 0.0 else music.count { it.skipped }.toDouble() / music.size,
                days = days.size,
                topSongs = topSongs,
                topArtists = topArtists,
                topAlbums = topAlbums,
                topGenres = topGenres,
                podcasts = podcasts,
                months = months,
                hours = hours,
                obsession = obsession,
                streak = streak,
                nightSong = nightSong,
                morningSong = morningSong,
                comeback = comeback,
                firstSong = first?.song,
                firstSongAt = first?.playedAt,
                numberOneSince = numberOneSince,
                lastPeriod = lastPeriod,
                soloMinutes = minutes(solo.sumOf { it.heardMs }),
                partyMinutes = minutes(party.sumOf { it.heardMs }),
                soloTop = topSongs(solo.filter { it.song.podcast == null && counts(it) }, 5),
                partyTop = topSongs(party.filter { it.song.podcast == null && counts(it) }, 5),
                biggestParty = biggest,
                buddies = buddies,
                found = found,
            )
        }

    }
}
