package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.Log
import dev.trashpanda.ytmp.OnDeviceYtm
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Streams audio through the phone: for clients whose direct stream URL doesn't work, and for
 * Cast devices, which always fetch from the host.
 *
 * YouTube answers requests without a range (or with a huge one) very slowly, and Cast devices
 * ask without a range, so YouTube is always asked for pieces with an explicit range (the
 * first [CHUNK_SIZE], the rest [LATER_CHUNK_SIZE] like yt-dlp), passed on as one stream.
 * Downloads get the whole file the same way.
 */
class OnDeviceAudioProxy(
    private val stream: suspend (songId: String, fresh: Boolean) -> OnDeviceYtm.Stream,
) : AudioProxy, AudioFiles {
    override suspend fun respond(call: ApplicationCall, songId: String, range: String?) {
        val (start, requestedEnd) = ByteRange.parse(range)
        var source = stream(songId, false)
        var first = open(source, start, minOf(requestedEnd, start + CHUNK_SIZE - 1))
        var freshLinks = 0
        while (first.responseCode == HttpURLConnection.HTTP_FORBIDDEN && freshLinks < FRESH_LINKS) {
            // The cached URL went bad before its expiry, or it's cut off here: a fresh one.
            freshLinks++
            Log.w(TAG, "audio $songId: YouTube answered 403 for the cached link, resolving again")
            first.disconnect()
            source = stream(songId, true)
            first = open(source, start, minOf(requestedEnd, start + CHUNK_SIZE - 1))
        }
        val status = first.responseCode
        if (status >= 400) {
            first.disconnect()
            Log.w(TAG, "audio $songId: YouTube answered $status (bytes $start-)")
            throw SourceException("YouTube answered $status")
        }
        val total = ByteRange.totalSize(first.getHeaderField("Content-Range"))
        val end = if (total != null) minOf(requestedEnd, total - 1) else requestedEnd

        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        if (range != null && total != null) call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$total")
        call.respondOutputStream(
            contentType = first.contentType?.let(ContentType::parse),
            status = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK,
            contentLength = total?.let { end - start + 1 },
        ) {
            var connection = first
            var position = start
            var pieceStarted = System.nanoTime()
            var slowMs = SLOW_PIECE_MS
            try {
                while (true) {
                    position += connection.inputStream.use { it.copyTo(this) }
                    connection.disconnect()
                    val took = (System.nanoTime() - pieceStarted) / 1_000_000
                    if (took > slowMs) Log.w(TAG, "audio $songId: a piece took $took ms (at byte $position)")
                    // The later pieces are bigger: as slow per MB.
                    slowMs = SLOW_PIECE_MS * (LATER_CHUNK_SIZE / CHUNK_SIZE)
                    if (total == null || position > end) break
                    pieceStarted = System.nanoTime()
                    connection = open(source, position, minOf(end, position + LATER_CHUNK_SIZE - 1))
                    while (connection.responseCode == HttpURLConnection.HTTP_FORBIDDEN && freshLinks < FRESH_LINKS) {
                        // YouTube sometimes stops a link after its first MB: a fresh one may go on.
                        Log.w(TAG, "audio $songId: YouTube answered 403 at byte $position of $total, resolving again")
                        freshLinks++
                        connection.disconnect()
                        source = stream(songId, true)
                        connection = open(source, position, minOf(end, position + LATER_CHUNK_SIZE - 1))
                    }
                    if (connection.responseCode >= 400) {
                        Log.w(TAG, "audio $songId: YouTube answered ${connection.responseCode} at byte $position of $total, the stream stops here")
                        break
                    }
                    val now = ByteRange.totalSize(connection.getHeaderField("Content-Range"))
                    if (now != null && now != total) {
                        // The fresh link (another YouTube player's) is another file: its bytes
                        // don't go on from these (rare: the same format is the same file for every player).
                        Log.w(TAG, "audio $songId: the fresh link is another file ($now bytes, not $total), the stream stops here")
                        break
                    }
                }
            } catch (e: Exception) {
                // Usually the listener stopped or skipped; nothing to report.
                Log.d(TAG, "audio $songId: stopped at $position: $e")
            } finally {
                connection.disconnect()
            }
        }
    }

    override suspend fun download(songId: String, to: File, started: (type: String, size: Long?) -> Unit): String {
        var source = stream(songId, false)
        var freshLinks = 0
        var position = 0L
        var total: Long? = null
        var type: String? = null
        to.outputStream().use { out ->
            while (total == null || position < total!!) {
                val size = if (position == 0L) CHUNK_SIZE else LATER_CHUNK_SIZE
                var connection = open(source, position, position + size - 1)
                while (connection.responseCode == HttpURLConnection.HTTP_FORBIDDEN && freshLinks < FRESH_LINKS) {
                    // The link went bad (or YouTube stopped it after a piece): a fresh one may go on.
                    Log.w(TAG, "download $songId: YouTube answered 403 at byte $position, resolving again")
                    freshLinks++
                    connection.disconnect()
                    source = stream(songId, true)
                    connection = open(source, position, position + size - 1)
                }
                try {
                    val status = connection.responseCode
                    if (status >= 400) {
                        Log.w(TAG, "download $songId: YouTube answered $status at byte $position of $total")
                        throw SourceException("YouTube answered $status")
                    }
                    val size = ByteRange.totalSize(connection.getHeaderField("Content-Range"))
                    if (type == null) {
                        type = connection.contentType ?: SongFiles.MP4
                        total = size
                        started(type!!, total)
                    } else if (size != null && size != total) {
                        // The fresh link (another YouTube player's) is another file: start over.
                        Log.w(TAG, "download $songId: the fresh link is another file ($size bytes, not $total), starting over")
                        out.channel.truncate(0)
                        out.channel.position(0)
                        position = 0
                        total = size
                        continue
                    }
                    val got = withContext(Dispatchers.IO) { connection.inputStream.use { it.copyTo(out) } }
                    position += got
                    // Without a size, the one answer was the whole file.
                    if (total == null || got == 0L) break
                } finally {
                    connection.disconnect()
                }
            }
        }
        total?.let { if (position < it) throw SourceException("The download stopped at ${position * 100 / it}%") }
        Log.i(TAG, "download $songId: $position bytes")
        return type ?: SongFiles.MP4
    }

    private suspend fun open(stream: OnDeviceYtm.Stream, start: Long, end: Long): HttpURLConnection = withContext(Dispatchers.IO) {
        (URL(stream.url).openConnection() as HttpURLConnection).apply {
            stream.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            setRequestProperty("Range", "bytes=$start-$end")
            connect()
        }
    }

    private companion object {
        const val TAG = "YtmpAudio"
        /** The first piece 1 MB, there quickly; the rest 10 MB like yt-dlp (see core.py's CHUNK_SIZE). */
        const val CHUNK_SIZE = 1024L * 1024
        const val LATER_CHUNK_SIZE = 10L * 1024 * 1024
        /** A piece taking longer than this (ms) is what a listener hears as buffering. */
        const val SLOW_PIECE_MS = 5000L
        /**
         * How many fresh links one song may ask for when YouTube refuses one: the first can be cut
         * off too, the second is the TV player's (`_FRESH_LINKS` in the module's http.py).
         */
        const val FRESH_LINKS = 2
    }
}
