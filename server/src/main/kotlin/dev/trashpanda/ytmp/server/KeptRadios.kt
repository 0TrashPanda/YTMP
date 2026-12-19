package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.core.RadioLinks
import dev.trashpanda.ytmp.protocol.ProtocolJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.ByteArrayOutputStream
import java.sql.Connection

/**
 * A radio's songs as `radio_fetches.songs` has them: [NUMBERS], and their versions' numbers
 * (`song_sources.n`) in 7 bits a byte, small ones first; or JSON when one of them has no number.
 */
internal object RadioSongs {
    private const val NUMBERS: Byte = 1
    private val ids = ListSerializer(String.serializer())

    fun pack(songIds: List<String>, number: (String) -> Int?): ByteArray {
        val out = ByteArrayOutputStream(160)
        out.write(NUMBERS.toInt())
        for (id in songIds) {
            var left = number(id) ?: return ProtocolJson.encodeToString(ids, songIds).toByteArray()
            while (left > 0x7f) {
                out.write(left and 0x7f or 0x80)
                left = left ushr 7
            }
            out.write(left)
        }
        return out.toByteArray()
    }

    /** What [byNumber] and [byId] make of each song. */
    fun <T> unpack(data: ByteArray, byNumber: (Int) -> T, byId: (String) -> T): List<T> {
        if (data.firstOrNull() != NUMBERS) return runCatching { ProtocolJson.decodeFromString(ids, String(data)) }.getOrDefault(emptyList()).map(byId)
        return buildList {
            var value = 0
            var shift = 0
            for (i in 1 until data.size) {
                value = value or ((data[i].toInt() and 0x7f) shl shift)
                if (data[i] < 0) {
                    shift += 7
                } else {
                    add(byNumber(value))
                    value = 0
                    shift = 0
                }
            }
        }
    }

    /** Migration 16: the radios with numbers, after the songs' versions got theirs. */
    fun packAll(c: Connection) {
        val numbers = HashMap<String, Int>()
        c.createStatement().use { s -> s.executeQuery("SELECT source_id, n FROM song_sources").use { while (it.next()) numbers[it.getString(1)] = it.getInt(2) } }
        c.prepareStatement("INSERT INTO radio_fetches_new (id, seed, fetched_at, way, account_id, reported_by, songs) VALUES (?, ?, ?, ?, ?, ?, ?)").use { insert ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT id, seed, fetched_at, way, account_id, reported_by, songs FROM radio_fetches ORDER BY fetched_at, id").use { rows ->
                    while (rows.next()) {
                        for (i in listOf(1, 2, 4, 5, 6)) insert.setString(i, rows.getString(i))
                        insert.setLong(3, rows.getLong(3))
                        // A list that can't be read stays as it is.
                        val songs = rows.getString(7)
                        insert.setBytes(7, runCatching { ProtocolJson.decodeFromString(ids, songs) }.getOrNull()?.let { pack(it, numbers::get) } ?: songs.toByteArray())
                        insert.executeUpdate()
                    }
                }
            }
        }
    }
}

/**
 * Every YouTube Music radio kept (`radio_fetches`), as songs' numbers (about 130 bytes a radio):
 * [links] works out the links they make. [ids]: the radios', in the same order.
 */
internal class KeptRadios private constructor(val links: RadioLinks, private val ids: List<String>) {
    private val times = links.radios.sumOf { it.at }
    private val lastAt = links.radios.maxOfOrNull { it.at } ?: 0

    companion object {
        /** Radios learned since all were read are added one by one, up to this many. */
        private const val MAX_ADDED = 200

        /** The radios kept now: [have] when those are still all, or with the new ones added. */
        fun read(c: Connection, have: KeptRadios? = null): KeptRadios {
            val (count, times) = c.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*), COALESCE(SUM(fetched_at), 0) FROM radio_fetches").use { it.next(); it.getInt(1) to it.getLong(2) }
            }
            if (have != null) {
                if (have.ids.size == count && have.times == times) return have
                if (count - have.ids.size in 1..MAX_ADDED - have.links.added) {
                    val known = have.ids.filterIndexed { i, _ -> have.links.radios[i].at == have.lastAt }.toSet()
                    val new = c.prepareStatement("SELECT song FROM song_sources WHERE n = ?").use {
                        load(c, "WHERE fetched_at >= ${have.lastAt}", known) { n ->
                            it.setInt(1, n)
                            it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else UNKNOWN }
                        }
                    }
                    if (have.ids.size + new.size == count && have.times + new.sumOf { it.second.at } == times) return KeptRadios(have.links + new.map { it.second }, have.ids + new.map { it.first })
                }
            }
            val songs = HashMap<Int, Int>()
            c.createStatement().use { s -> s.executeQuery("SELECT n, song FROM song_sources").use { while (it.next()) songs[it.getInt(1)] = it.getInt(2) } }
            val all = load(c, "", emptySet()) { songs[it] ?: UNKNOWN }
            return KeptRadios(RadioLinks(all.map { it.second }), all.map { it.first })
        }

        private const val UNKNOWN = -1

        private fun load(c: Connection, where: String, known: Set<String>, song: (Int) -> Int): List<Pair<String, RadioLinks.Radio>> = c.createStatement().use { s ->
            val accounts = HashMap<String, String>()
            fun byId(id: String) = c.prepareStatement("SELECT song FROM song_sources WHERE source_id = ?").use {
                it.setString(1, id)
                it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else UNKNOWN }
            }
            s.executeQuery("SELECT f.id, s.song, f.account_id, f.fetched_at, f.songs FROM radio_fetches f LEFT JOIN song_sources s ON s.source_id = f.seed $where ORDER BY f.fetched_at, f.id").use { rows ->
                buildList {
                    while (rows.next()) {
                        if (rows.getString(1) in known) continue
                        val placed = RadioSongs.unpack(rows.getBytes(5), song, ::byId)
                        val seed = rows.getInt(2).takeUnless { rows.wasNull() } ?: UNKNOWN
                        add(rows.getString(1) to RadioLinks.Radio(seed, rows.getString(3).let { accounts.getOrPut(it) { it } }, rows.getLong(4), placed.toIntArray()))
                    }
                }
            }
        }

        /**
         * Migration 16: of the links of radios, only what the kept radios don't say goes to
         * `song_edges_new`: those learned before radios were kept, and when a radio made the same link
         * again later, what's different (more often, a better place, a later time).
         */
        fun keepOlderLinks(c: Connection) {
            val radios = read(c).links
            val insert = c.prepareStatement(
                "INSERT INTO song_edges_new (from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, updated_at, seen, rank_sum) VALUES (?, ?, ?, 0, 0, 0, ?, ?, ?, ?)",
            )
            val links = HashMap<String, Map<Pair<Int, Boolean>, RadioLinks.Link>>()
            var song = 0
            c.createStatement().use { s ->
                // PostgreSQL would otherwise send all of them at once.
                s.fetchSize = 1000
                s.executeQuery(
                    """SELECT a.n, b.n, k.n, e.scope, e.account_id, ytm_rank, updated_at, seen, rank_sum FROM song_edges e
                       JOIN songs_new a ON a.id = e.from_song JOIN songs_new b ON b.id = e.to_song
                       JOIN song_edge_kinds k ON k.scope = e.scope AND k.account_id = e.account_id
                       WHERE e.scope IN ('${SongGraph.YTM}', '${SongGraph.YTM_ACCOUNT}', '${SongGraph.RADIO_NEAR}') ORDER BY e.from_song""",
                ).use { rows ->
                    while (rows.next()) {
                        val from = rows.getInt(1)
                        val account = rows.getString(5)
                        if (from != song) links.clear()
                        song = from
                        val link = links.getOrPut(account) { radios.from(from, account).associateBy { it.to to it.near } }[rows.getInt(2) to (rows.getString(4) == SongGraph.RADIO_NEAR)]
                        val rank = rows.getInt(6).takeUnless { rows.wasNull() || (link != null && it >= link.best) }
                        val at = rows.getLong(7).takeIf { link == null || it > link.at } ?: 0
                        val seen = (rows.getInt(8) - (link?.seen ?: 0)).coerceAtLeast(0)
                        val rankSum = (rows.getInt(9) - (link?.rankSum ?: 0)).coerceAtLeast(0)
                        if (link != null && rank == null && at == 0L && seen == 0 && rankSum == 0) continue
                        insert.setInt(1, from)
                        insert.setInt(2, rows.getInt(2))
                        insert.setInt(3, rows.getInt(3))
                        insert.setObject(4, rank, java.sql.Types.INTEGER)
                        insert.setLong(5, at)
                        insert.setInt(6, seen)
                        insert.setInt(7, rankSum)
                        insert.executeUpdate()
                    }
                }
            }
            insert.close()
        }
    }
}
