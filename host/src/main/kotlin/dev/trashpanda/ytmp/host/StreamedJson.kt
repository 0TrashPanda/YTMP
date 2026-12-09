package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.protocol.ProtocolJson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * [value] as JSON written while it's sent, gzipped when the client takes that: for big answers
 * (the copy of the song graph, a history export). Never one string sent in one piece: Netty (the
 * server) gives one write 10 s (`responseWriteTimeoutSeconds`), and a client that can't take tens
 * of MB in that time got it cut off partway ("Content-Length mismatch"). Written in pieces, each
 * has its 10 s, and it isn't all in memory at once.
 */
suspend fun <T> ApplicationCall.respondJsonStream(serializer: SerializationStrategy<T>, value: T) {
    val gzip = acceptsGzip(request.headers[HttpHeaders.AcceptEncoding])
    response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    if (gzip) response.header(HttpHeaders.ContentEncoding, "gzip")
    respondOutputStream(ContentType.Application.Json) {
        val out = if (gzip) GZIPOutputStream(this, BUFFER) else this
        val buffered = out.buffered(BUFFER)
        ProtocolJson.encodeToStream(serializer, value, buffered)
        buffered.flush()
        if (out is GZIPOutputStream) out.finish()
    }
}

/** Whether an `Accept-Encoding` header takes gzip. */
internal fun acceptsGzip(header: String?): Boolean =
    header.orEmpty().split(',').any { part ->
        val q = part.substringAfter("q=", "1").trim().toDoubleOrNull() ?: 1.0
        part.substringBefore(';').trim().equals("gzip", ignoreCase = true) && q > 0
    }

/**
 * JSON read while it comes in ([respondJsonStream]'s answer, or an older server's one piece),
 * gzipped or not as [contentEncoding] says; closes [input]. Read as a stream, an answer cut off
 * partway just ends (no "Content-Length mismatch"): with its [contentLength] (null or -1: none),
 * that's said as such instead of the JSON error it leads to.
 */
fun <T> decodeJsonStream(deserializer: DeserializationStrategy<T>, input: InputStream, contentEncoding: String?, contentLength: Long? = null): T {
    val counted = CountingStream(input)
    try {
        val raw = if (contentEncoding?.trim().equals("gzip", ignoreCase = true)) GZIPInputStream(counted, BUFFER) else counted
        return raw.buffered(BUFFER).use { ProtocolJson.decodeFromStream(deserializer, it) }
    } catch (e: Exception) {
        if (contentLength != null && contentLength >= 0 && counted.bytes < contentLength) {
            throw IOException("The answer was cut off: ${counted.bytes} of $contentLength bytes", e)
        }
        throw e
    }
}

private class CountingStream(input: InputStream) : FilterInputStream(input) {
    var bytes = 0L
        private set

    override fun read(): Int = super.read().also { if (it >= 0) bytes++ }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytes += it }
}

private const val BUFFER = 64 * 1024
