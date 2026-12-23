package dev.trashpanda.ytmp.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackFirstTest {
    @Test
    fun `other work waits while a stream is looked up`() = runTest {
        val gate = PlaybackFirst()
        val done = mutableListOf<String>()
        launch { gate.playback { delay(2_000); done += "stream" } }
        launch { delay(100); gate.other { done += "radio" } }
        launch { delay(100); gate.playback { done += "next stream" } }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("next stream", "stream", "radio"), done)
    }

    @Test
    fun `other work doesn't wait forever`() = runTest {
        val gate = PlaybackFirst(maxWaitMs = 1_000)
        var at = -1L
        launch { gate.playback { delay(10_000) } }
        launch { delay(100); gate.other { at = testScheduler.currentTime } }
        testScheduler.advanceUntilIdle()
        assertEquals(1_100L, at)
    }

    @Test
    fun `a song cache fill in the background doesn't hold up other work`() = runTest {
        // Seen on a phone: the like button waited up to 8 s while the cache looked up songs nobody played.
        val gate = PlaybackFirst()
        var at = -1L
        launch { withContext(BackgroundWork) { gate.stream { delay(10_000) } } }
        launch { delay(100); gate.other { at = testScheduler.currentTime } }
        testScheduler.advanceUntilIdle()
        assertEquals(100L, at)
    }

    @Test
    fun `a song cache fill waits for the song that has to play`() = runTest {
        val gate = PlaybackFirst()
        val done = mutableListOf<String>()
        launch { gate.stream { delay(2_000); done += "playing" } }
        launch { delay(100); withContext(BackgroundWork) { gate.stream { done += "cache" } } }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("playing", "cache"), done)
    }

    @Test
    fun `a stream lookup outside background work still goes first`() = runTest {
        val gate = PlaybackFirst()
        val done = mutableListOf<String>()
        launch { gate.stream { delay(2_000); done += "stream" } }
        launch { delay(100); gate.other { done += "lyrics" } }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("stream", "lyrics"), done)
    }

    @Test
    fun `the next song looked up early doesn't hold up search or lyrics`() = runTest {
        // Seen on a phone (2026-12-23): lyrics and search waited ~5 s at every song's start,
        // behind the next song's lookup, which nobody needed for minutes.
        val gate = PlaybackFirst()
        var at = -1L
        launch { withContext(Urgency.SOON) { gate.stream { delay(5_000) } } }
        launch { delay(100); gate.other { at = testScheduler.currentTime } }
        testScheduler.advanceUntilIdle()
        assertEquals(100L, at)
    }

    @Test
    fun `the next song waits for what you're looking at, the background for both`() = runTest {
        val gate = PlaybackFirst()
        val done = mutableListOf<String>()
        launch { gate.other { delay(1_000); done += "search" } }
        launch { delay(100); withContext(Urgency.SOON) { gate.stream { delay(500); done += "next song" } } }
        launch { delay(1_200); withContext(Urgency.BACKGROUND) { gate.stream { done += "cache" } } }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("search", "next song", "cache"), done)
    }
}
