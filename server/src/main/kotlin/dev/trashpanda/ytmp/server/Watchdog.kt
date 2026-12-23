package dev.trashpanda.ytmp.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Restarts a server that hangs. Every [checkMs] it asks, each without waiting for the others:
 * the database (one connection, used by one caller at a time: a caller that never lets go stops
 * everything), the coroutine threads (all of them blocked: nothing runs), and the server's own
 * address ([healthUrl]: the web server answers). When one of them hasn't answered for [stuckMs],
 * it logs what every thread is doing and stops the process, so Docker (`restart:
 * unless-stopped`) starts it again. A database that answers with an error (PostgreSQL down)
 * counts as answering: a restart wouldn't help that.
 *
 * Why 10 minutes: a wrong restart costs the rooms about half a minute of music (and the last
 * 15 seconds of where they were); waiting longer than needed leaves everyone without music for
 * that long. Nothing the server does on purpose holds the database or all threads that long (a
 * backup of a big database takes seconds), so 10 minutes is far from any real work, and still
 * short next to "the server stopped working last night".
 */
class Watchdog(
    private val db: Database,
    private val scope: CoroutineScope,
    private val healthUrl: String,
    private val stuckMs: Long = 10 * 60_000L,
    private val checkMs: Long = 60_000L,
    /** Monotonic: a computer that sleeps (or a clock set back) isn't a server that hangs. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val stop: () -> Unit = { Runtime.getRuntime().halt(1) },
) {
    private val probes = Executors.newCachedThreadPool { r -> Thread(r, "watchdog-probe").apply { isDaemon = true } }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).proxy(HttpClient.Builder.NO_PROXY).build()

    /** One thing that must answer: stuck when a question to it has waited [stuckMs], or it failed that long in a row. */
    private inner class Check(val name: String) {
        private val asking = AtomicBoolean(false)
        private val askedAt = AtomicLong(0)
        /** When it last answered, or since when it fails (null: it answers). */
        private val failingSince = AtomicLong(-1)

        fun ask(question: (done: (ok: Boolean) -> Unit) -> Unit) {
            if (!asking.compareAndSet(false, true)) return
            askedAt.set(clock())
            question { ok ->
                if (ok) failingSince.set(-1) else failingSince.compareAndSet(-1, askedAt.get())
                asking.set(false)
            }
        }

        /** How long it hasn't answered (ms), if that's stuck. */
        fun stuckFor(now: Long): Long? {
            val waiting = if (asking.get()) now - askedAt.get() else 0
            val failing = failingSince.get().takeIf { it >= 0 }?.let { now - it } ?: 0
            return maxOf(waiting, failing).takeIf { it > stuckMs }
        }
    }

    private val database = Check("the database")
    private val threads = Check("the coroutine threads")
    private val web = Check("the web server")

    /** Starts watching (a thread of its own, so it runs even when everything else is stuck). */
    fun start() {
        Thread({
            while (true) {
                try {
                    Thread.sleep(checkMs)
                    checkOnce()
                } catch (e: InterruptedException) {
                    return@Thread
                } catch (e: Exception) {
                    log.warn("Watchdog: {}", e.toString())
                }
            }
        }, "watchdog").apply { isDaemon = true }.start()
        log.info("Watchdog on: the server restarts itself when it hangs for {} minutes", stuckMs / 60_000)
    }

    /** One round: stops the server when something is stuck, else asks again what isn't being asked already. */
    internal fun checkOnce() {
        val now = clock()
        for (check in listOf(database, threads, web)) {
            val stuck = check.stuckFor(now) ?: continue
            log.error("Watchdog: {} hasn't answered for {} minutes: restarting. What every thread was doing:\n{}", check.name, stuck / 60_000, threadDump())
            stop()
            return
        }
        // An error from the database is an answer (PostgreSQL down: a restart wouldn't help).
        database.ask { done -> probes.execute { runCatching { db.use { c -> c.createStatement().use { it.execute("SELECT 1") } } }; done(true) } }
        // Answers when a thread of the pool the server's work runs on is free.
        threads.ask { done -> scope.launch(Dispatchers.Default) { done(true) } }
        web.ask { done ->
            probes.execute {
                val ok = runCatching {
                    val request = HttpRequest.newBuilder(URI(healthUrl)).timeout(Duration.ofSeconds(60)).GET().build()
                    http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() < 500
                }.onFailure { log.info("Watchdog: {} didn't answer: {}", healthUrl, it.toString()) }.getOrDefault(false)
                done(ok)
            }
        }
    }

    // ThreadInfo.toString() stops at 8 frames: enough to see where each one waits.
    private fun threadDump(): String = ManagementFactory.getThreadMXBean().dumpAllThreads(true, true).joinToString("") { it.toString() }

    private companion object {
        val log = LoggerFactory.getLogger(Watchdog::class.java)
    }
}
