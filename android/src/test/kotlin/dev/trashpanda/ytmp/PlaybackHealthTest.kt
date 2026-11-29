package dev.trashpanda.ytmp

import androidx.media3.common.C
import dev.trashpanda.ytmp.host.CrawlJob
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackHealthTest {
    @Test
    fun `a song kept in the cache as it plays goes on from its stream, not loaded again from the file`() {
        // What was heard as a stutter: the copy was complete, and the next room update reloaded the song from it.
        assertTrue(keepsLoaded(sameSong = true, playerWorks = true, loadedFromPhone = false, nowFromPhone = true, hasLink = true))
        // Its link is being looked up again (about to expire): it plays on from what it has.
        assertTrue(keepsLoaded(sameSong = true, playerWorks = true, loadedFromPhone = false, nowFromPhone = false, hasLink = false))
    }

    @Test
    fun `a new song, a failed one or the room's new link loads as before`() {
        assertFalse(keepsLoaded(sameSong = false, playerWorks = true, loadedFromPhone = false, nowFromPhone = true, hasLink = true))
        assertFalse(keepsLoaded(sameSong = true, playerWorks = false, loadedFromPhone = false, nowFromPhone = true, hasLink = true))
        assertFalse(keepsLoaded(sameSong = true, playerWorks = true, loadedFromPhone = false, nowFromPhone = false, hasLink = true))
        assertFalse(keepsLoaded(sameSong = true, playerWorks = true, loadedFromPhone = true, nowFromPhone = true, hasLink = true))
    }

    @Test
    fun `a network switch is tried again and again, a little later each time, then given up`() {
        assertEquals(1000L, Loading.retryDelayMs(refused = false, connection = true, errorCount = 1))
        assertEquals(3000L, Loading.retryDelayMs(refused = false, connection = true, errorCount = 3))
        assertEquals(Loading.MAX_RETRY_DELAY_MS, Loading.retryDelayMs(refused = false, connection = true, errorCount = 20))
        assertEquals(C.TIME_UNSET, Loading.retryDelayMs(refused = false, connection = true, errorCount = Loading.NETWORK_RETRIES + 1))
        assertTrue(Loading.isConnectionTrouble(IOException(SocketException("Software caused connection abort"))))
        assertTrue(Loading.isConnectionTrouble(IOException(UnknownHostException("rr1---sn-x.googlevideo.com"))))
        assertTrue(Loading.isConnectionTrouble(SocketTimeoutException("timeout")))
    }

    @Test
    fun `a refused link isn't the network, so Media3's few tries and then the player's fallback`() {
        assertNull(Loading.retryDelayMs(refused = true, connection = false, errorCount = 1))
        assertFalse(Loading.isConnectionTrouble(IOException("something else")))
        assertNull(Loading.retryDelayMs(IOException("something else"), 1))
    }

    @Test
    fun `a song's summary says what could be heard, and how it loaded`() {
        var now = 0L
        val quiet = StutterTally("ytm:a") { now }
        quiet.burst()
        quiet.loaded(4_200_000)
        now = 180_000
        assertFalse(quiet.heard)
        assertEquals("song ytm:a after 3.0 min: no stutters; loaded in 1 burst (4101 KB)", quiet.summary())

        val bumpy = StutterTally("ytm:b") { now }
        bumpy.reloaded()
        bumpy.outOfData()
        bumpy.waited(1_500)
        bumpy.burst()
        bumpy.burst()
        bumpy.loadError()
        bumpy.networkChanged()
        assertTrue(bumpy.heard)
        assertEquals("song ytm:b after 0.0 min: stutter: out of data 1× (1.5 s), loaded again 1×; loaded in 2 bursts, 1 load error, 1 network change", bumpy.summary())
    }

    @Test
    fun `after runs with nothing to do, the background crawl comes less often`() {
        assertEquals(15 * 60_000L, CrawlJob.periodAfter(0))
        assertEquals(30 * 60_000L, CrawlJob.periodAfter(1))
        assertEquals(60 * 60_000L, CrawlJob.periodAfter(2))
        assertEquals(CrawlJob.MAX_PERIOD_MS, CrawlJob.periodAfter(5))
        assertEquals(CrawlJob.MAX_PERIOD_MS, CrawlJob.periodAfter(500))
    }
}
