package dev.trashpanda.ytmp.server

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class WatchdogTest {
    private val db = Database.open(DatabaseConfig(path = Files.createTempDirectory("ytmp").resolve("ytmp.db").toString()))
    private val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/health") { it.sendResponseHeaders(200, -1); it.close() }
        start()
    }
    private var now = 0L
    private val stops = AtomicInteger()
    private val minute = 60_000L

    private fun dog(url: String = "http://127.0.0.1:${web.address.port}/api/health") =
        Watchdog(db, CoroutineScope(SupervisorJob()), url, stuckMs = 10 * minute, checkMs = minute, clock = { now }, stop = { stops.incrementAndGet() })

    /** Lets the questions of the last round be answered. */
    private fun settle() = Thread.sleep(300)

    @AfterTest
    fun close() {
        web.stop(0)
        db.close()
    }

    @Test
    fun `a server that answers keeps running, also after a long sleep of the computer`() {
        val dog = dog()
        repeat(15) {
            dog.checkOnce()
            settle()
            now += minute
        }
        // Nothing was waiting for an answer while the clock jumped.
        now += 60 * minute
        dog.checkOnce()
        assertEquals(0, stops.get())
    }

    @Test
    fun `a database that stays busy restarts the server`() {
        val dog = dog()
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { db.use { release.await() } }.apply { start() }
        Thread.sleep(100)
        try {
            dog.checkOnce()
            settle()
            now += 9 * minute
            dog.checkOnce()
            assertEquals(0, stops.get())
            now += 2 * minute
            dog.checkOnce()
            assertEquals(1, stops.get())
        } finally {
            release.countDown()
            holder.join()
        }
    }

    @Test
    fun `a web server that doesn't answer for 10 minutes restarts the server`() {
        // Nothing listens there: each question fails at once.
        val dog = dog(url = "http://127.0.0.1:1/api/health")
        repeat(10) {
            dog.checkOnce()
            settle()
            now += minute
        }
        assertEquals(0, stops.get())
        now += 2 * minute
        dog.checkOnce()
        assertEquals(1, stops.get())
    }
}
