package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.protocol.AuthServerRef
import dev.trashpanda.ytmp.protocol.RadioHintsRequest
import kotlinx.coroutines.test.runTest
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrustedAuthServersTest {
    @Test
    fun `a server that didn't answer a radio isn't waited for again a while, the phone's copy does it`() = runTest {
        // A server that hangs up on every request (like one that's down behind its address).
        val socket = ServerSocket(0)
        val asked = AtomicInteger()
        thread(isDaemon = true) {
            while (!socket.isClosed) runCatching { socket.accept().use { asked.incrementAndGet() } }
        }
        try {
            var now = 1_000_000_000L
            val key = AccountTokens.newKeyPair()
            val auth = TrustedAuthServers(isOwnOrigin = { true }, clock = { now })
            auth.trust(AuthServerRef("http://127.0.0.1:${socket.localPort}", "a"), key.public)
            val token = AccountTokens.sign(AccountTokens.Claims("a", "anna", "Anna", "http://127.0.0.1", now / 1000, now / 1000 + 3600), key.private)
            val request = RadioHintsRequest("ytm:seed", emptyList())

            assertNull(auth.radioHints(token, request))
            // (Java tries a POST again once when the connection breaks.)
            val first = asked.get()
            assertTrue(first >= 1)
            // Right after: not asked, the copy of the graph is used at once.
            now += 60_000
            assertNull(auth.radioHints(token, request))
            assertEquals(first, asked.get())
            // A few minutes later it's asked again.
            now += 2 * 60_000
            assertNull(auth.radioHints(token, request))
            assertTrue(asked.get() > first)
        } finally {
            socket.close()
        }
    }
}
