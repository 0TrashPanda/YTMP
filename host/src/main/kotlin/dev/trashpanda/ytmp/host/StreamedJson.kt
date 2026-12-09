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

/** JSON read while it comes in ([respondJsonStream]'s answer), gzipped or not as [contentEncoding] says; closes [input]. */
fun <T> decodeJsonStream(deserializer: DeserializationStrategy<T>, input: InputStream, contentEncoding: String?): T {
    val raw = if (contentEncoding?.trim().equals("gzip", ignoreCase = true)) GZIPInputStream(input, BUFFER) else input
    return raw.buffered(BUFFER).use { ProtocolJson.decodeFromStream(deserializer, it) }
}

private const val BUFFER = 64 * 1024
