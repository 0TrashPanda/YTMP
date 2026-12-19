package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Songs' JSON as the song graph keeps it, in about a tenth of the space: what songs share (an
 * artist; an album with its cover) is kept once, in `song_parts`, and the rest is in
 * `song_sources.data`. Both compressed with what nearly every song has ([COMMON]) known
 * beforehand: one song alone is too short to compress well.
 *
 * `data`: [PLAIN] and the whole JSON, or [IN_PARTS], how many artists, 1 or 0 for an album and
 * cover, the numbers of those parts, and the JSON without them (and without the song's ID).
 */
internal class PackedSongs {
    /** Parts read before: a part's number is made from what's in it, so it never changes. */
    private val known = ConcurrentHashMap<Long, String>()

    fun pack(c: Connection, sourceId: String, song: Song): ByteArray = packJson(c, sourceId, ProtocolJson.encodeToString(Song.serializer(), song))

    fun unpack(c: Connection, sourceId: String, data: ByteArray): Song = ProtocolJson.decodeFromString(Song.serializer(), unpackJson(c, sourceId, data))

    private fun packJson(c: Connection, sourceId: String, json: String): ByteArray {
        val song = runCatching { ProtocolJson.parseToJsonElement(json) as JsonObject }.getOrNull() ?: return byteArrayOf(PLAIN) + deflate(json)
        val rest = LinkedHashMap(song)
        val artists = (song["artists"] as? JsonArray)?.takeIf { it.size <= MAX_ARTISTS }?.also { rest.remove("artists") }
            // Without artists there (never, so far) or far too many of them: as it is.
            ?: return byteArrayOf(PLAIN) + deflate(json)
        // A video's cover has its ID in its address: no other song has that one.
        val cover = song["thumbnails"]?.toString()?.takeUnless { it == "[]" || sourceId.substringAfter(':') in it }?.let { """"album":${song["album"]},"thumbnails":$it""" }
        if (cover != null) listOf("album", "thumbnails").forEach(rest::remove)
        if ((song["id"] as? JsonPrimitive)?.contentOrNull == sourceId) rest.remove("id")
        val parts = (artists.map { it.toString() } + listOfNotNull(cover)).map { keep(c, it) ?: return byteArrayOf(PLAIN) + deflate(json) }
        val head = ByteBuffer.allocate(3 + parts.size * PART_BYTES).put(IN_PARTS).put(artists.size.toByte()).put(if (cover == null) 0 else 1)
        for (n in parts) for (shift in (PART_BYTES - 1) * 8 downTo 0 step 8) head.put((n ushr shift).toByte())
        return head.array() + deflate(JsonObject(rest).toString().removeSurrounding("{", "}"))
    }

    private fun unpackJson(c: Connection, sourceId: String, data: ByteArray): String {
        if (data.firstOrNull() == PLAIN) return inflate(data, 1)
        require(data.size > 3 && data[0] == IN_PARTS) { "Not a song this version can read" }
        val parts = List(data[1] + data[2]) { i ->
            var n = 0L
            for (b in 0 until PART_BYTES) n = (n shl 8) or (data[3 + i * PART_BYTES + b].toLong() and 0xff)
            part(c, n) ?: error("A part of song $sourceId is gone")
        }
        val rest = inflate(data, 3 + parts.size * PART_BYTES)
        return buildString {
            append('{').append(rest)
            if (!rest.startsWith("\"id\":")) append(""","id":""").append(JsonPrimitive(sourceId))
            append(""","artists":""").append(parts.take(data[1].toInt()).joinToString(",", "[", "]"))
            parts.drop(data[1].toInt()).forEach { append(',').append(it) }
            append('}')
        }
    }

    /** The number of [part], kept now if it wasn't; null in the (very unlikely) case that another part has it. */
    private fun keep(c: Connection, part: String): Long? {
        val n = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(part.toByteArray())).getLong() ushr (64 - PART_BYTES * 8)
        // Asked of the database, not [known]: what was there may have been undone.
        val there = read(c, n)
        if (there != null) return n.takeIf { there == part }
        c.prepareStatement("INSERT INTO song_parts (n, data) VALUES (?, ?)").use {
            it.setLong(1, n)
            it.setBytes(2, deflate(part))
            it.executeUpdate()
        }
        return n
    }

    private fun part(c: Connection, n: Long): String? = known[n] ?: read(c, n)?.also {
        if (known.size >= MAX_KNOWN) known.clear()
        known[n] = it
    }

    private fun read(c: Connection, n: Long): String? = c.prepareStatement("SELECT data FROM song_parts WHERE n = ?").use {
        it.setLong(1, n)
        it.executeQuery().use { rows -> if (rows.next()) inflate(rows.getBytes(1), 0) else null }
    }

    companion object {
        private const val PLAIN: Byte = 1
        private const val IN_PARTS: Byte = 2
        private const val PART_BYTES = 6
        private const val MAX_ARTISTS = 50
        private const val MAX_KNOWN = 20_000

        /** Never change this: what's kept with it can't be read without it. A better one needs a new first byte next to [PLAIN] and [IN_PARTS]. */
        private val COMMON = (
            """"podcast":{"id":"","name":""}"genre":"","title":" - Radio Edit (Live) (Remix) (Remastered 2011) (Official Music Video) (Official Video) (feat. "album":{"id":null,"name":""},"album":null,"durationMs":""" +
                """"thumbnails":[{"url":"https://i.ytimg.com/vi//hqdefault.jpg?sqp=-oaymwEWCMACELQBIAQqCghQEJADGFogjgJIWg&rs=AMzJL3","width":400,"height":225}],"url":"https://i.ytimg.com/vi//hqdefault.jpg","width":480,"height":360}],"url":"https://yt3.googleusercontent.com/{"id":null,"name":"""" +
                """"album":{"id":"MPREb_","name":""},"thumbnails":[{"url":"https://lh3.googleusercontent.com/=w60-h60-l90-rj","width":60,"height":60},{"url":"https://lh3.googleusercontent.com/=w120-h120-l90-rj","width":120,"height":120},{"url":"https://lh3.googleusercontent.com/=w544-h544-l90-rj","width":544,"height":544}]""" +
                """{"id":"UC","name":""}"title":"The ","album":null,"durationMs":0,"thumbnails":[],"explicit":true"title":"","durationMs":200000,"explicit":false,"podcast":null,"genre":null"""
            ).toByteArray()

        private fun deflate(text: String): ByteArray {
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            try {
                deflater.setDictionary(COMMON)
                deflater.setInput(text.toByteArray())
                deflater.finish()
                val out = ByteArrayOutputStream(256)
                val buffer = ByteArray(1024)
                while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        private fun inflate(data: ByteArray, from: Int): String {
            val inflater = Inflater(true)
            try {
                inflater.setDictionary(COMMON)
                inflater.setInput(data, from, data.size - from)
                val out = ByteArrayOutputStream(1024)
                val buffer = ByteArray(1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    require(n > 0 || inflater.finished()) { "A song's data stops halfway" }
                    out.write(buffer, 0, n)
                }
                return out.toString(Charsets.UTF_8)
            } finally {
                inflater.end()
            }
        }

        private const val BATCH = 500

        /** Migration 16: `song_sources` (JSON) into `song_sources_new` (packed), with the songs' numbers. */
        fun packAll(c: Connection) {
            val songs = PackedSongs()
            // In the order they were added: of two versions from one source, radios take the first.
            val order = if (c.metaData.databaseProductName == "SQLite") " ORDER BY song_sources.rowid" else ""
            c.prepareStatement("INSERT INTO song_sources_new (source_id, song, data, updated_at, n) VALUES (?, ?, ?, ?, ?)").use { insert ->
                c.createStatement().use { s ->
                    // PostgreSQL would otherwise send all of them at once.
                    s.fetchSize = BATCH
                    s.executeQuery("SELECT source_id, s.n, data, updated_at FROM song_sources JOIN songs_new s ON s.id = song_id$order").use { rows ->
                        var n = 0
                        while (rows.next()) {
                            insert.setString(1, rows.getString(1))
                            insert.setInt(2, rows.getInt(2))
                            insert.setBytes(3, songs.packJson(c, rows.getString(1), rows.getString(3)))
                            insert.setLong(4, rows.getLong(4))
                            insert.setInt(5, ++n)
                            insert.addBatch()
                            if (n % BATCH == 0) insert.executeBatch()
                        }
                        insert.executeBatch()
                    }
                }
            }
        }
    }
}
