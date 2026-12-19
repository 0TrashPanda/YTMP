package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import java.io.ByteArrayOutputStream
import java.sql.Connection
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A song's JSON as the song graph keeps it (`song_sources.data`), in about a third of the space:
 * compressed with what nearly every song has ([COMMON]) known beforehand, as one song alone is too
 * short to compress well. The first byte says with which [COMMON].
 */
internal object PackedSong {
    private const val VERSION: Byte = 1

    /** Never change this: songs kept with it can't be read without it. A better one is a new version next to it. */
    private val COMMON = (
        """"explicit":true,"podcast":{"id":"","name":""},"genre":"" - Radio Edit (Live) (Remix) (Remastered 2011) (Official Music Video) (Official Video) (feat. {"id":"local:","title":"The ","artists":[{"id":null,"name":""}],"album":null,"durationMs":0,"thumbnails":[],"explicit":false,"podcast":null,"genre":null}""" +
            """"thumbnails":[{"url":"https://i.ytimg.com/vi//hqdefault.jpg?sqp=-oaymwEWCMACELQBIAQqCghQEJADGFogjgJIWg&rs=AMzJL3","width":400,"height":225}],"url":"https://i.ytimg.com/vi//hqdefault.jpg","width":480,"height":360}],"url":"https://yt3.googleusercontent.com/""" +
            """{"id":"ytm:","title":"","artists":[{"id":"UC","name":""},{"id":"UC","name":""}],"album":{"id":"MPREb_","name":""},"durationMs":200000,"thumbnails":[{"url":"https://lh3.googleusercontent.com/=w60-h60-l90-rj","width":60,"height":60},{"url":"https://lh3.googleusercontent.com/=w120-h120-l90-rj","width":120,"height":120},{"url":"https://lh3.googleusercontent.com/=w544-h544-l90-rj","width":544,"height":544}],"explicit":false,"podcast":null,"genre":null}"""
        ).toByteArray()

    fun pack(song: Song): ByteArray = packText(ProtocolJson.encodeToString(Song.serializer(), song))

    fun unpack(data: ByteArray): Song = ProtocolJson.decodeFromString(Song.serializer(), unpackText(data))

    internal fun packText(json: String): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setDictionary(COMMON)
            deflater.setInput(json.toByteArray())
            deflater.finish()
            val out = ByteArrayOutputStream(256)
            out.write(VERSION.toInt())
            val buffer = ByteArray(1024)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun unpackText(data: ByteArray): String {
        require(data.isNotEmpty() && data[0] == VERSION) { "Not a song this version can read" }
        val inflater = Inflater(true)
        try {
            inflater.setDictionary(COMMON)
            inflater.setInput(data, 1, data.size - 1)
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

    /** Migration 16: `song_sources` (JSON) into `song_sources_new` (packed), with the songs' numbers. */
    fun packAll(c: Connection) {
        // In the order they were added: of two versions from one source, radios take the first.
        val order = if (c.metaData.databaseProductName == "SQLite") " ORDER BY song_sources.rowid" else ""
        c.prepareStatement("INSERT INTO song_sources_new (source_id, song, data, updated_at) VALUES (?, ?, ?, ?)").use { insert ->
            c.createStatement().use { s ->
                // PostgreSQL would otherwise send all of them at once.
                s.fetchSize = BATCH
                s.executeQuery("SELECT source_id, s.n, data, updated_at FROM song_sources JOIN songs_new s ON s.id = song_id$order").use { rows ->
                    var n = 0
                    while (rows.next()) {
                        insert.setString(1, rows.getString(1))
                        insert.setInt(2, rows.getInt(2))
                        insert.setBytes(3, packText(rows.getString(3)))
                        insert.setLong(4, rows.getLong(4))
                        insert.addBatch()
                        if (++n % BATCH == 0) insert.executeBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
    }

    private const val BATCH = 500
}
