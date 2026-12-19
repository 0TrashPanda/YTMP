package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphFullNode
import dev.trashpanda.ytmp.protocol.GraphFullRadio
import dev.trashpanda.ytmp.protocol.GraphRows
import dev.trashpanda.ytmp.protocol.ProtocolJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * A copy of the song graph in a fraction of the space of its JSON: [MAGIC], then compressed, column
 * after column (all first songs, all second songs, …), because numbers that mean the same compress
 * well together. Numbers are 7 bits a byte, small ones first. What isn't a song or a link is JSON, so new
 * settings need nothing here. Songs keep their order, links only those from an older server (without
 * [GraphFull.order]): radios with equal songs depend on it.
 */
internal object GraphCopyFile {
    private val MAGIC = byteArrayOf('Y'.code.toByte(), 'G'.code.toByte(), 1)
    private const val BUFFER = 64 * 1024

    /** A copy, and when it was made. */
    @Serializable
    class Saved(val madeAt: Long, val graph: GraphFull)

    fun write(saved: Saved, out: OutputStream) {
        val graph = saved.graph
        out.write(MAGIC)
        val deflater = Deflater()
        try {
            val to = Writer(DeflaterOutputStream(out, deflater, BUFFER))
            to.number(saved.madeAt)
            to.text(ProtocolJson.encodeToString(GraphFull.serializer(), graph.copy(nodes = emptyList(), edges = emptyList(), groups = emptyList(), radios = emptyList(), order = emptyList())))
            val nodes = graph.nodes
            to.number(nodes.size.toLong())
            for (n in nodes) to.number(n.sources.size.toLong())
            for (n in nodes) n.sources.forEach(to::text)
            for (n in nodes) to.text(n.key)
            for (n in nodes) to.signed(n.durationMs)
            to.number(graph.groups.size.toLong())
            for (g in graph.groups) to.signed(g.toLong())

            val radios = graph.radios
            to.number(radios.size.toLong())
            for (r in radios) to.signed(r.seed.toLong())
            for (r in radios) to.byte(if (r.own) 1 else 0)
            radios.forEachIndexed { i, r -> to.signed(r.at - if (i == 0) 0 else radios[i - 1].at) }
            for (r in radios) to.number(r.songs.size.toLong())
            to.songs(radios.flatMap { it.songs }.toIntArray())
            to.number(graph.order.size.toLong())
            to.songs(graph.order.toIntArray())

            val rows = GraphRows.of(graph.edges).let { if (graph.order.isEmpty()) it else it.sorted() }
            to.number(rows.size.toLong())
            for (column in 0 until GraphRows.COLUMNS) when (column) {
                // The difference with the link before, from the same song.
                GraphRows.TO -> to.songs(IntArray(rows.size) { (rows.value(it, column) - if (rows.sameFrom(it)) rows.value(it - 1, column) else 0).toInt() })
                // All links to a song from one play have its time: which of that song's times. First those, in order.
                GraphRows.UPDATED_AT -> {
                    val times = rows.indices.map { rows.value(it, column) to rows.value(it, GraphRows.TO).toInt() }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
                    to.number(times.size.toLong())
                    times.forEachIndexed { i, (time, _) -> to.signed(time - if (i == 0) 0 else times[i - 1].first) }
                    to.songs(IntArray(times.size) { times[it].second })
                    val ofSong = times.groupBy({ it.second }, { it.first })
                    for (row in rows.indices) to.number(ofSong.getValue(rows.value(row, GraphRows.TO).toInt()).binarySearch(rows.value(row, column)).toLong())
                }
                GraphRows.FROM -> for (row in rows.indices) to.signed(rows.value(row, column) - if (row == 0) 0 else rows.value(row - 1, column))
                else -> for (row in rows.indices) to.signed(rows.value(row, column))
            }
            to.finish()
        } finally {
            deflater.end()
        }
    }

    private fun GraphRows.sameFrom(row: Int) = row > 0 && value(row, GraphRows.FROM) == value(row - 1, GraphRows.FROM)

    /** By first song, second song and kind: that compresses best, and [GraphFull.order] says the order they count in. */
    private fun GraphRows.sorted(): GraphRows {
        val order = indices.sortedWith { a, b -> (0..2).firstNotNullOfOrNull { c -> value(a, c).compareTo(value(b, c)).takeIf { it != 0 } } ?: 0 }
        return GraphRows(size).also { new -> order.forEachIndexed { to, from -> for (c in 0 until GraphRows.COLUMNS) new.set(to, c, value(from, c)) } }
    }

    /** Reads what [write] wrote, or the JSON an older version saved. */
    fun read(input: BufferedInputStream): Saved {
        input.mark(MAGIC.size)
        if (MAGIC.any { input.read() != it.toInt() }) {
            input.reset()
            return ProtocolJson.decodeFromStream(Saved.serializer(), input)
        }
        val inflater = Inflater()
        try {
            return read(Reader(InflaterInputStream(input, inflater, BUFFER)))
        } finally {
            inflater.end()
        }
    }

    private fun read(from: Reader): Saved {
        val madeAt = from.number()
        val rest = ProtocolJson.decodeFromString(GraphFull.serializer(), from.text())
        val sources = IntArray(from.count()) { from.count() }
        val ids = sources.map { n -> List(n) { from.text() } }
        val keys = List(sources.size) { from.text() }
        val nodes = List(sources.size) { GraphFullNode(ids[it], keys[it], from.signed()) }
        val groups = List(from.count()) { from.signed().toInt() }
        val seeds = IntArray(from.count()) { from.signed().toInt() }
        val own = BooleanArray(seeds.size) { from.byte() == 1 }
        val at = LongArray(seeds.size)
        for (i in at.indices) at[i] = from.signed() + if (i == 0) 0 else at[i - 1]
        val sizes = IntArray(seeds.size) { from.count() }
        val placed = from.songs(sizes.sum()).asList()
        var next = 0
        val radios = List(seeds.size) { GraphFullRadio(seeds[it], own[it], at[it], placed.subList(next, next + sizes[it])).also { r -> next += r.songs.size } }
        val order = from.songs(from.count()).asList()
        val rows = GraphRows(from.count())
        for (column in 0 until GraphRows.COLUMNS) when (column) {
            GraphRows.TO -> from.songs(rows.size).forEachIndexed { row, more -> rows.set(row, column, more + if (rows.sameFrom(row)) rows.value(row - 1, column) else 0) }
            GraphRows.UPDATED_AT -> {
                val times = LongArray(from.count())
                for (i in times.indices) times[i] = from.signed() + if (i == 0) 0 else times[i - 1]
                val ofSong = HashMap<Int, ArrayList<Long>>()
                from.songs(times.size).forEachIndexed { i, song -> ofSong.getOrPut(song) { ArrayList(2) } += times[i] }
                for (row in rows.indices) rows.set(row, column, ofSong.getValue(rows.value(row, GraphRows.TO).toInt())[from.count()])
            }
            GraphRows.FROM -> for (row in rows.indices) rows.set(row, column, from.signed() + if (row == 0) 0 else rows.value(row - 1, column))
            else -> for (row in rows.indices) rows.set(row, column, from.signed())
        }
        return Saved(madeAt, rest.copy(nodes = nodes, edges = rows, groups = groups, radios = radios, order = order))
    }

    private class Writer(private val out: DeflaterOutputStream) {
        private val buffer = ByteArray(BUFFER)
        private var used = 0

        fun byte(value: Int) {
            if (used == BUFFER) flush()
            buffer[used++] = value.toByte()
        }

        fun number(value: Long) {
            var left = value
            while (left and 0x7f.inv() != 0L) {
                byte(left.toInt() and 0x7f or 0x80)
                left = left ushr 7
            }
            byte(left.toInt())
        }

        fun signed(value: Long) = number((value shl 1) xor (value shr 63))

        /** Any songs: no pattern to find, so whole bytes, the same byte of all of them together. */
        fun songs(all: IntArray) {
            for (shift in 0..24 step 8) for (song in all) byte(song shr shift)
        }

        fun text(value: String) {
            val bytes = value.toByteArray()
            number(bytes.size.toLong())
            for (b in bytes) byte(b.toInt())
        }

        private fun flush() {
            out.write(buffer, 0, used)
            used = 0
        }

        fun finish() {
            flush()
            out.finish()
        }
    }

    private class Reader(private val input: InputStream) {
        private val buffer = ByteArray(BUFFER)
        private var at = 0
        private var end = 0

        fun byte(): Int {
            if (at == end) {
                end = input.read(buffer)
                at = 0
                if (end <= 0) throw EOFException("The copy of the song graph stops halfway")
            }
            return buffer[at++].toInt() and 0xff
        }

        fun number(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                val b = byte()
                value = value or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return value
            }
            throw IOException("Not a number in the copy of the song graph")
        }

        fun signed(): Long = number().let { (it ushr 1) xor -(it and 1) }

        fun count(): Int = number().toInt().also { if (it < 0) throw IOException("Not a count in the copy of the song graph") }

        fun songs(count: Int) = IntArray(count).also { all -> for (shift in 0..24 step 8) for (i in all.indices) all[i] = all[i] or (byte() shl shift) }

        fun text(): String {
            val bytes = ByteArray(count())
            for (i in bytes.indices) bytes[i] = byte().toByte()
            return String(bytes)
        }
    }
}
