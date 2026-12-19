package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.EdgeKind
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphRows
import kotlin.math.max
import kotlin.math.min

/**
 * The links of a copy of the graph: the rows sent, and those its radios make ([RadioLinks]),
 * worked out per song when asked for. Each is a row of [GraphFull.edges]. In the order the server
 * has them ([GraphFull.order]): what counts the same comes out of a radio in the order it's added up in.
 */
class GraphLinks(graph: GraphFull) {
    private val songs = graph.nodes.size
    private val rows = GraphRows.of(graph.edges)

    /** The rows of song n are [rowsOf] from [first] (n) up to [first] (n + 1): numbers, not a list per song (a big graph filled the desktop host). */
    private val first = IntArray(songs + 1)
    private val rowsOf: IntArray

    /** Null from an older server: all links are rows. */
    private val radios = if (graph.radios.isEmpty()) null else RadioLinks(graph.radios.map { RadioLinks.Radio(it.seed, if (it.own) OWN else "", it.at, it.songs.toIntArray()) })
    private val order = IntArray(songs) { graph.order.getOrElse(it) { it } }

    init {
        fun eachEnd(row: Int, end: (Int) -> Unit) {
            val from = rows.value(row, 0).toInt()
            val to = rows.value(row, 1).toInt()
            // A kind or song this version doesn't know: left out.
            if (from !in 0 until songs || to !in 0 until songs || rows.value(row, 2).toInt() !in SCOPES.indices) return
            end(from)
            if (to != from) end(to)
        }
        for (row in rows.indices) eachEnd(row) { first[it + 1]++ }
        for (n in 0 until songs) first[n + 1] += first[n]
        rowsOf = IntArray(first.last())
        val next = first.copyOf()
        for (row in rows.indices) eachEnd(row) { rowsOf[next[it]++] = row }
    }

    /** The links from [song], and with [both] to it. */
    fun of(song: Int, both: Boolean = true): List<LongArray> {
        val out = ArrayList<LongArray>()
        for (i in first[song] until first[song + 1]) if (both || rows.value(rowsOf[i], 0).toInt() == song) out += row(rowsOf[i])
        if (radios == null) return out
        val sent = out.size
        radios.links(listOf(song), both, listOf("", OWN)) { l ->
            val kind = (if (l.near) EdgeKind.RADIO_NEAR else if (l.account.isEmpty()) EdgeKind.YTM else EdgeKind.YTM_ACCOUNT).ordinal.toLong()
            // One also learned before radios were kept: added up.
            val old = (0 until sent).firstOrNull { out[it][0] == l.from.toLong() && out[it][1] == l.to.toLong() && out[it][2] == kind }?.let { out[it] }
            if (old == null) {
                out += longArrayOf(l.from.toLong(), l.to.toLong(), kind, 0, 0, 0, l.seen.toLong(), l.best.toLong(), l.rankSum.toLong(), l.at, 0)
            } else {
                old[6] += l.seen.toLong()
                old[7] = if (old[7] < 0) l.best.toLong() else min(old[7], l.best.toLong())
                old[8] += l.rankSum.toLong()
                old[9] = max(old[9], l.at)
            }
        }
        // Everyone's Takeout links come last, as they were sent (this keeps what's equal in order).
        out.sortWith { a, b ->
            val last = a[2] == LAST
            if (last || b[2] == LAST) last.compareTo(b[2] == LAST)
            else compareValuesBy(a, b, { order[it[0].toInt()] }, { order[it[1].toInt()] }, { SCOPES[it[2].toInt()] })
        }
        return out
    }

    private fun row(row: Int) = LongArray(GraphRows.COLUMNS) { rows.value(row, it) }

    /** How many links there are. */
    val count: Int by lazy { if (radios == null) rows.size else (0 until songs).sumOf { of(it, both = false).size } }

    /** All of them, for an app that doesn't know radios. */
    fun all(): GraphRows {
        if (radios == null) return rows
        val all = GraphRows()
        for (song in (0 until songs).sortedBy { order[it] }) for (link in of(song, both = false)) if (link[2] != LAST) all.add(link)
        for (i in rows.indices) if (rows.value(i, 2) == LAST) all.add(row(i))
        return all
    }

    private companion object {
        const val OWN = "own"
        val SCOPES = EdgeKind.entries.map { it.name }
        val LAST = EdgeKind.SERVER_IMPORTED.ordinal.toLong()
    }
}
