package dev.trashpanda.ytmp.core

import kotlin.math.max
import kotlin.math.min

/**
 * The song graph's links that YouTube Music's radios make, worked out from the radios when asked
 * for: the start song to its songs (by their place), and songs close together, weaker. Songs are
 * numbers (below 0: one that isn't known). Stored, these links took more space than everything
 * learned from listening; the server works them out from `radio_fetches`, a phone from its copy ([GraphLinks]).
 */
class RadioLinks private constructor(private val indexed: Indexed, private val later: List<Radio>) {
    constructor(radios: List<Radio>) : this(Indexed(radios), emptyList())

    /** A radio from [seed], made with [account] ('' none), as it was [at] that time: the songs [placed] in it, in order. */
    class Radio(val seed: Int, val account: String, val at: Long, val placed: IntArray) {
        internal val most get() = max(seed, placed.maxOrNull() ?: -1)
    }

    /** [radios], and in which of them each song is (also as the start song): song n's are [inRadio] from [first] (n) up to [first] (n + 1). */
    private class Indexed(val radios: List<Radio>) {
        val first = IntArray((radios.maxOfOrNull { it.most } ?: -1) + 2)
        val inRadio: IntArray

        init {
            fun songs(r: Radio) = (r.placed + r.seed).distinct().filter { it >= 0 }
            for (r in radios) for (s in songs(r)) first[s + 1]++
            for (s in 1 until first.size) first[s] += first[s - 1]
            inRadio = IntArray(first.last())
            val next = first.copyOf()
            radios.forEachIndexed { i, r -> for (s in songs(r)) inRadio[next[s]++] = i }
        }
    }

    val radios: List<Radio> get() = indexed.radios + later

    /** With [radios] too: looked through one by one, so only for a few. */
    operator fun plus(radios: List<Radio>) = RadioLinks(indexed, later + radios)

    /** How many were added with [plus]. */
    val added get() = later.size

    private inline fun eachRadio(song: Int, radio: (Radio) -> Unit) {
        if (song >= 0 && song + 1 < indexed.first.size) for (i in indexed.first[song] until indexed.first[song + 1]) radio(indexed.radios[indexed.inRadio[i]])
        for (r in later) if (r.seed == song || song in r.placed) radio(r)
    }

    /** A link over all radios: how often, its best place, its places ([near], close together: distances) added up, when last. */
    class Link(val from: Int, val to: Int, val near: Boolean, val account: String) {
        var seen = 0
            internal set
        var best = Int.MAX_VALUE
            internal set
        var rankSum = 0
            internal set
        var at = 0L
            internal set
    }

    /** The links of the radios made with [accounts]: from [songs] (null: all), and with [both] to them. */
    fun links(songs: Collection<Int>?, both: Boolean, accounts: Collection<String>, link: (Link) -> Unit) {
        val asked = songs?.toSet()
        for (account in accounts) {
            for (song in asked ?: 0..max(indexed.first.size - 2, later.maxOfOrNull { it.most } ?: -1)) from(song, account).forEach(link)
            if (both && asked != null) for (song in asked) for (l in of(song, account, onwards = false)) if (l.from !in asked) link(l)
        }
    }

    /** The links from [song] of the radios made with [account]. */
    fun from(song: Int, account: String): Collection<Link> = of(song, account, onwards = true)

    private fun of(song: Int, account: String, onwards: Boolean): Collection<Link> {
        val links = LinkedHashMap<Int, Link>()
        eachRadio(song) { r ->
            if (r.account == account) eachLink(r) { from, to, near, place, value ->
                if ((if (onwards) from else to) == song) {
                    val other = if (onwards) to else from
                    val link = links.getOrPut(other * 2 + if (near) 1 else 0) { Link(from, to, near, account) }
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
        /** In a radio, each song goes with this many after it. */
        const val NEAR_WINDOW = 3

        /** The links of one radio: both songs, whether they're only close together, the place, and what counts as how far. */
        private inline fun eachLink(r: Radio, link: (from: Int, to: Int, near: Boolean, place: Int, value: Int) -> Unit) {
            val placed = r.placed
            for (i in placed.indices) {
                val a = placed[i]
                if (a < 0) continue
                if (r.seed >= 0 && a != r.seed) link(r.seed, a, false, i, i)
                // Their place is the later song's: both are within "how far down a radio counts".
                for (j in i + 1..min(placed.lastIndex, i + NEAR_WINDOW)) if (placed[j] >= 0 && placed[j] != a) link(a, placed[j], true, j, j - i)
            }
        }

        /** Every two songs [radio] puts together. */
        fun pairs(radio: Radio): Set<Pair<Int, Int>> = HashSet<Pair<Int, Int>>().also { all -> eachLink(radio) { a, b, _, _, _ -> all += a to b } }
    }
}
