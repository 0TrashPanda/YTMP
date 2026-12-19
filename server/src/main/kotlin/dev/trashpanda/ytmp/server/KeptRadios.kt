package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.core.RadioLinks
import dev.trashpanda.ytmp.protocol.ProtocolJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.sql.Connection

/**
 * Every YouTube Music radio kept (`radio_fetches`), as songs' numbers (about 130 bytes a radio):
 * [links] works out the links they make. [ids]: the radios', in the same order.
 */
internal class KeptRadios private constructor(val links: RadioLinks, private val ids: List<String>) {
    private val times = links.radios.sumOf { it.at }
    private val lastAt = links.radios.maxOfOrNull { it.at } ?: 0

    companion object {
        private val songIds = ListSerializer(String.serializer())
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
                    val new = c.prepareStatement("SELECT song FROM song_sources WHERE source_id = ?").use {
                        load(c, "WHERE fetched_at >= ${have.lastAt}", known) { id ->
                            it.setString(1, id)
                            it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else UNKNOWN }
                        }
                    }
                    if (have.ids.size + new.size == count && have.times + new.sumOf { it.second.at } == times) return KeptRadios(have.links + new.map { it.second }, have.ids + new.map { it.first })
                }
            }
            val songs = HashMap<String, Int>()
            c.createStatement().use { s -> s.executeQuery("SELECT source_id, song FROM song_sources").use { while (it.next()) songs[it.getString(1)] = it.getInt(2) } }
            val all = load(c, "", emptySet()) { songs[it] ?: UNKNOWN }
            return KeptRadios(RadioLinks(all.map { it.second }), all.map { it.first })
        }

        private const val UNKNOWN = -1

        private fun load(c: Connection, where: String, known: Set<String>, song: (String) -> Int): List<Pair<String, RadioLinks.Radio>> = c.createStatement().use { s ->
            val accounts = HashMap<String, String>()
            s.executeQuery("SELECT id, seed, account_id, fetched_at, songs FROM radio_fetches $where ORDER BY fetched_at, id").use { rows ->
                buildList {
                    while (rows.next()) {
                        if (rows.getString(1) in known) continue
                        val placed = runCatching { ProtocolJson.decodeFromString(songIds, rows.getString(5)) }.getOrDefault(emptyList())
                        add(rows.getString(1) to RadioLinks.Radio(song(rows.getString(2)), rows.getString(3).let { accounts.getOrPut(it) { it } }, rows.getLong(4), IntArray(placed.size) { song(placed[it]) }))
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
