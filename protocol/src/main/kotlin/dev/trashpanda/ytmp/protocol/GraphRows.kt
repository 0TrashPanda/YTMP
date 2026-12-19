package dev.trashpanda.ytmp.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.LongArraySerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * [GraphFull.edges], kept as plain numbers: 48 bytes a link. As a list of lists of `Long` objects
 * a link took some 300, and a graph has many hundreds of thousands: that filled the desktop app's
 * host (256 MB) and the server. A list of rows to whoever reads it as one. Starts with [rows]
 * links, all 0, to [set] column by column.
 */
class GraphRows(rows: Int = 0) : AbstractList<List<Long>>(), RandomAccess {
    private val blocks = ArrayList<IntArray>().also { all -> repeat((rows + ROWS - 1) / ROWS) { all += IntArray(ROWS * CELLS) } }

    override var size = rows
        private set

    /** Adds a link: its [COLUMNS] numbers (more are left out: a newer server's). */
    fun add(row: LongArray) {
        require(row.size >= COLUMNS) { "A link has $COLUMNS numbers, not ${row.size}" }
        if (size == blocks.size * ROWS) blocks += IntArray(ROWS * CELLS)
        val block = blocks[size / ROWS]
        val at = size % ROWS * CELLS
        for (column in 0 until COLUMNS) put(block, at, column, row[column])
        size++
    }

    private fun put(block: IntArray, at: Int, column: Int, value: Long) {
        if (column != UPDATED_AT) {
            block[at + column] = value.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        } else {
            // The time needs two.
            block[at + UPDATED_AT] = (value ushr 32).toInt()
            block[at + COLUMNS] = value.toInt()
        }
    }

    /** Changes one number of link [row]. */
    fun set(row: Int, column: Int, value: Long) {
        if (row !in 0 until size) throw IndexOutOfBoundsException("Link $row of $size")
        put(blocks[row / ROWS], row % ROWS * CELLS, column, value)
    }

    /** One number of link [row], without making objects. */
    fun value(row: Int, column: Int): Long {
        if (row !in 0 until size) throw IndexOutOfBoundsException("Link $row of $size")
        val block = blocks[row / ROWS]
        val at = row % ROWS * CELLS
        return if (column == UPDATED_AT) (block[at + UPDATED_AT].toLong() shl 32) or (block[at + COLUMNS].toLong() and 0xffffffffL) else block[at + column].toLong()
    }

    override fun get(index: Int): List<Long> = List(COLUMNS) { value(index, it) }

    companion object {
        const val COLUMNS = 11
        const val FROM = 0
        const val TO = 1
        const val UPDATED_AT = 9
        private const val CELLS = COLUMNS + 1
        private const val ROWS = 4096

        fun of(rows: List<List<Long>>): GraphRows = rows as? GraphRows ?: GraphRows().also { all -> for (r in rows) if (r.size >= COLUMNS) all.add(r.toLongArray()) }
    }
}

/** The same JSON as a list of lists; read row by row into [GraphRows]. A row too short to be a link is left out. */
internal object GraphRowsSerializer : KSerializer<List<List<Long>>> {
    private val list = ListSerializer(ListSerializer(Long.serializer()))
    private val row = LongArraySerializer()
    override val descriptor = list.descriptor

    override fun serialize(encoder: Encoder, value: List<List<Long>>) = list.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<List<Long>> {
        val rows = GraphRows()
        val input = decoder.beginStructure(descriptor)
        while (true) {
            val index = input.decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            val numbers = input.decodeSerializableElement(descriptor, index, row)
            if (numbers.size >= GraphRows.COLUMNS) rows.add(numbers)
        }
        input.endStructure(descriptor)
        return rows
    }
}
