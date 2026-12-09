package dev.trashpanda.ytmp.desktop

import dev.trashpanda.ytmp.host.GraphCopyAnswer
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphFullNode
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.ProtocolJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/** The copy of the song graph from an older server (0.60.2): one piece with a Content-Length, maybe cut off. */
class DesktopAccountTest {
    private val graph = GraphFull(
        1L, GraphTuning(), HistoryRadio.ALL,
        nodes = (0 until 2_000).map { GraphFullNode(listOf("ytm:video$it"), "title $it|artist $it", 200_000L + it) },
        edges = (0 until 20_000).map { listOf(it % 2_000L, (it * 7L) % 2_000, 1, 3, 2, 0, 5, 12, 40, 1_765_000_000_000L + it, 1) },
        version = "v1",
    )

    /** A server that answers once with all of [body]'s length promised, but only [sent] bytes of it. */
    private fun oldServer(body: ByteArray, sent: Int): Int {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            socket.use { s ->
                s.accept().use { c ->
                    val input = c.getInputStream().bufferedReader()
                    while (input.readLine().orEmpty().isNotEmpty()) Unit
                    val out = c.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                    out.write(body, 0, sent)
                    out.flush()
                }
            }
        }
        return socket.localPort
    }

    private fun account(port: Int, http: HttpClient): DesktopAccount {
        val file = Files.createTempDirectory("ytmp").resolve("account.json").toFile()
        return DesktopAccount(file, http).also { it.set("http://127.0.0.1:$port", "token", System.currentTimeMillis() + 60_000) }
    }

    @Test
    fun `an older server's whole answer is read, and one cut off partway says so`() = runBlocking {
        val body = ProtocolJson.encodeToString(GraphFull.serializer(), graph).toByteArray()
        HttpClient(CIO) { expectSuccess = false }.use { http ->
            assertEquals(GraphCopyAnswer.New(graph), account(oldServer(body, body.size), http).graph(null))
            val cut = assertFails { account(oldServer(body, body.size / 2), http).fetchGraph(null) }
            assertEquals("The answer was cut off: ${body.size / 2} of ${body.size} bytes", cut.message)
        }
    }
}
