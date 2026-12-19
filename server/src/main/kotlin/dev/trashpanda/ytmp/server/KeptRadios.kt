package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.ProtocolJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.sql.Connection
import kotlin.math.max
import kotlin.math.min

/**
 * Every YouTube Music radio kept (`radio_fetches`), as songs' numbers: about 130 bytes a radio. The
 * links radios make (the start song to its songs, and songs close together) are worked out from
 * these when asked for. Stored, they took more space than everything learned from listening.
 */
internal class KeptRadios private constructor(private val indexed: Indexed, private val later: List<Radio>) {
    /** [seed] and [placed] are songs' numbers (0: a song the graph doesn't know). */
    private class Radio(val id: String, val seed: Int, val account: String, val at: Long, val placed: IntArray)

    /** [radios], and in which of them each song is (also as the start song): song n's are [inRadio] from [first] (n) up to [first] (n + 1). */
    private class Indexed(val radios: List<Radio>) {
        val first: IntArray
        val inRadio: IntArray

        init {
            fun songs(r: Radio) = (r.placed + r.seed).distinct().filter { it > 0 }
            first = IntArray((radios.maxOfOrNull { max(it.seed, it.placed.maxOrNull() ?: 0) } ?: 0) + 2)
            for (r in radios) for (s in songs(r)) first[s + 1]++
            for (s in 1 until first.size) first[s] += first[s - 1]
            inRadio = IntArray(first.last())
            val next = first.copyOf()
            radios.forEachIndexed { i, r -> for (s in songs(r)) inRadio[next[s]++] = i }
        }
    }

    private val count = indexed.radios.size + later.size
    private val times = indexed.radios.sumOf { it.at } + later.sumOf { it.at }
    private val lastAt = max(indexed.radios.maxOfOrNull { it.at } ?: 0, later.maxOfOrNull { it.at } ?: 0)

    /** The radios [song] is in, or starts. */
    private inline fun eachRadio(song: Int, radio: (Radio) -> Unit) {
        if (song + 1 < indexed.first.size) for (i in indexed.first[song] until indexed.first[song + 1]) radio(indexed.radios[indexed.inRadio[i]])
        for (r in later) if (r.seed == song || song in r.placed) radio(r)
    }

    /** A link radios make, over all of them: how often, its best place, its places ([near]: distances) added up, when last. */
    class Link(val from: Int, val to: Int, val near: Boolean, val account: String) {
        var seen = 0
        var best = Int.MAX_VALUE
        var rankSum = 0
        var at = 0L
    }

    /** The links of the radios made with [accounts] ('' without one): from [songs] (null: all), and with [both] to them. */
    fun links(songs: Collection<Int>?, both: Boolean, accounts: Collection<String>, link: (Link) -> Unit) {
        val asked = songs?.toSet()
        for (account in accounts) {
            for (song in asked ?: 1..max(indexed.first.size - 2, later.maxOfOrNull { max(it.seed, it.placed.maxOrNull() ?: 0) } ?: 0)) from(song, account).forEach(link)
            if (both && asked != null) for (song in asked) for (l in of(song, account, onwards = false)) if (l.from !in asked) link(l)
        }
    }

    /** The links from [song] of the radios made with [account]. */
    fun from(song: Int, account: String): Collection<Link> = of(song, account, onwards = true)

    private fun of(song: Int, account: String, onwards: Boolean): Collection<Link> {
        // By the other song, below zero for close together.
        val links = LinkedHashMap<Int, Link>()
        eachRadio(song) { r ->
            if (r.account == account) eachLink(r) { from, to, near, place, value ->
                if ((if (onwards) from else to) == song) {
                    val other = if (onwards) to else from
                    val link = links.getOrPut(if (near) -other else other) { Link(from, to, near, account) }
                    link.seen++
                    link.best = min(link.best, place)
                    link.rankSum += value
                    link.at = max(link.at, r.at)
                }
            }
        }
        return links.values
    }

    /** Whether a radio made with [account] makes this link. */
    fun has(from: Int, to: Int, near: Boolean, account: String): Boolean {
        eachRadio(from) { r -> if (r.account == account) eachLink(r) { a, b, n, _, _ -> if (a == from && b == to && n == near) return true } }
        return false
    }

    /** Whether any radio puts [a] and [b] together, either way round. */
    fun together(a: Int, b: Int): Boolean {
        eachRadio(a) { r -> eachLink(r) { from, to, _, _, _ -> if ((from == a && to == b) || (from == b && to == a)) return true } }
        return false
    }

    companion object {
        private val ids = ListSerializer(String.serializer())
        /** Radios learned since the index was made are looked through one by one, up to this many. */
        private const val MAX_LATER = 200

        /** The links of one radio: both songs, whether they're only close together, the place, and what counts as how far. */
        private inline fun eachLink(r: Radio, link: (from: Int, to: Int, near: Boolean, place: Int, value: Int) -> Unit) {
            val placed = r.placed
            for (i in placed.indices) {
                val a = placed[i]
                if (a == 0) continue
                if (r.seed > 0 && a != r.seed) link(r.seed, a, false, i, i)
                // Songs close together go together too, weaker. Their place is the later song's: both are within "how far down a radio counts".
                for (j in i + 1..min(placed.lastIndex, i + SongGraph.NEAR_WINDOW)) if (placed[j] > 0 && placed[j] != a) link(a, placed[j], true, j, j - i)
            }
        }

        /** Every two songs the radio of [placed] from [seed] puts together (0: not known). */
        fun pairs(seed: Int, placed: List<Int>): Set<Pair<Int, Int>> =
            HashSet<Pair<Int, Int>>().also { all -> eachLink(Radio("", seed, "", 0, placed.toIntArray())) { a, b, _, _, _ -> all += a to b } }

        /** The radios kept now: [have] when those are still all, or with the new ones added. */
        fun read(c: Connection, have: KeptRadios? = null): KeptRadios {
            val (count, times) = c.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*), COALESCE(SUM(fetched_at), 0) FROM radio_fetches").use { it.next(); it.getInt(1) to it.getLong(2) }
            }
            if (have != null) {
                if (have.count == count && have.times == times) return have
                if (count - have.count in 1..MAX_LATER - have.later.size) {
                    val known = (have.indexed.radios + have.later).filter { it.at == have.lastAt }.map { it.id }.toSet()
                    val find = c.prepareStatement("SELECT song FROM song_sources WHERE source_id = ?")
                    val new = find.use {
                        load(c, "WHERE fetched_at >= ${have.lastAt}", known) { id ->
                            it.setString(1, id)
                            it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
                        }
                    }
                    if (have.count + new.size == count && have.times + new.sumOf { it.at } == times) return KeptRadios(have.indexed, have.later + new)
                }
            }
            val songs = HashMap<String, Int>()
            c.createStatement().use { s -> s.executeQuery("SELECT source_id, song FROM song_sources").use { while (it.next()) songs[it.getString(1)] = it.getInt(2) } }
            return KeptRadios(Indexed(load(c, "", emptySet()) { songs[it] ?: 0 }), emptyList())
        }

        private fun load(c: Connection, where: String, known: Set<String>, song: (String) -> Int): List<Radio> = c.createStatement().use { s ->
            val accounts = HashMap<String, String>()
            s.executeQuery("SELECT id, seed, account_id, fetched_at, songs FROM radio_fetches $where ORDER BY fetched_at, id").use { rows ->
                buildList {
                    while (rows.next()) {
                        if (rows.getString(1) in known) continue
                        val placed = runCatching { ProtocolJson.decodeFromString(ids, rows.getString(5)) }.getOrDefault(emptyList())
                        add(Radio(rows.getString(1), song(rows.getString(2)), rows.getString(3).let { accounts.getOrPut(it) { it } }, rows.getLong(4), IntArray(placed.size) { song(placed[it]) }))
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
            val radios = read(c)
            val insert = c.prepareStatement(
                "INSERT INTO song_edges_new (from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, updated_at, seen, rank_sum) VALUES (?, ?, ?, 0, 0, 0, ?, ?, ?, ?)",
            )
            val links = HashMap<String, Map<Pair<Int, Boolean>, Link>>()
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
