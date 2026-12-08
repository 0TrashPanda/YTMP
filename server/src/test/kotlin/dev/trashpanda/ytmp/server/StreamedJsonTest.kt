package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.host.decodeJsonStream
import dev.trashpanda.ytmp.host.respondJsonStream
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphFullNode
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.ProtocolJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Big answers (the copy of the song graph: ~60 MB) on the real server engine: sent in one piece,
 * Netty cut them off when the client couldn't take them within its write timeout (10 s; 1 s here).
 */
class StreamedJsonTest {
    private val graph = GraphFull(
        1L, GraphTuning(), HistoryRadio.ALL,
        nodes = (0 until 100_000).map { GraphFullNode(listOf("ytm:video$it"), "title $it|artist $it", 200_000L + it) },
        edges = (0 until 320_000).map { listOf(it % 100_000L, (it * 7L) % 100_000, 1, 3, 2, 0, 5, 12, 40, 1_765_000_000_000L + it, 1) },
        version = "v1",
    )

    /** What a slow client (6 MB/s) gets of [path]: the Content-Length it was promised (null: chunked) and the body's bytes. */
    private fun slowRead(port: Int, path: String): Pair<Long?, Long> = Socket().use { s ->
        s.receiveBufferSize = 64 * 1024
        s.connect(java.net.InetSocketAddress("127.0.0.1", port))
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n".toByteArray())
        val input = s.getInputStream().buffered()
        val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        fun header(name: String) = head.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
        val promised = header("Content-Length")?.toLong()
        val chunked = header("Transfer-Encoding").equals("chunked", ignoreCase = true)
        val buf = ByteArray(16 * 1024)
        var total = 0L
        val start = System.nanoTime()
        /** Up to [max] bytes of body, slowly; -1 at the end. */
        fun take(max: Int): Int {
            val n = input.read(buf, 0, minOf(max, buf.size))
            if (n < 0) return n
            total += n
            val due = total * 1_000_000_000L / 6_000_000 - (System.nanoTime() - start)
            if (due > 0) Thread.sleep(due / 1_000_000)
            return n
        }
        if (!chunked) {
            while (take(Int.MAX_VALUE) >= 0) Unit
        } else {
            while (true) {
                var left = (input.readLine() ?: break).substringBefore(';').trim().toLong(16)
                if (left == 0L) break
                while (left > 0) { val n = take(left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()); if (n < 0) return@use promised to total; left -= n }
                input.readLine()
            }
        }
        promised to total
    }

    private fun java.io.InputStream.readLine(): String? {
        val line = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    @Test
    fun `a big answer is streamed, not cut off for a slow client, and gzipped for one that takes it`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(Netty, configure = {
            connector { this.port = port; host = "127.0.0.1" }
            responseWriteTimeoutSeconds = 1
        }) {
            routing {
                get("/one-piece") { call.respondText(ProtocolJson.encodeToString(GraphFull.serializer(), graph), ContentType.Application.Json) }
                get("/streamed") { call.respondJsonStream(GraphFull.serializer(), graph) }
            }
        }.start(wait = false)
        try {
            withContext(Dispatchers.IO) {
                // The mistake: one string, one write; the client gets part of it.
                val (promised, got) = slowRead(port, "/one-piece")
                assertTrue(promised!! > 20_000_000 && got < promised, "one piece: $got of $promised bytes")
                // Streamed: all of it (chunked: no Content-Length to miss).
                val (_, streamed) = slowRead(port, "/streamed")
                assertEquals(promised, streamed)
            }
            // Gzipped, as the phone and this computer's host ask for it, and read while it comes.
            HttpClient(CIO).use { client ->
                client.prepareGet("http://127.0.0.1:$port/streamed") { header(HttpHeaders.AcceptEncoding, "gzip") }.execute { response ->
                    assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
                    val read = withContext(Dispatchers.IO) { decodeJsonStream(GraphFull.serializer(), response.bodyAsChannel().toInputStream(), response.headers[HttpHeaders.ContentEncoding]) }
                    assertEquals(graph, read)
                }
            }
        } finally {
            server.stop(100, 1000)
        }
    }
}
