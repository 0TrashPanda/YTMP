package dev.trashpanda.ytmp.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Looking up the song that has to play goes first: other work on the same source (a radio,
 * lyrics, a page, a search) waits while a stream is looked up, up to [maxWaitMs], so it doesn't
 * slow that down. For a source that does everything in one place, like the phone's Python.
 */
class PlaybackFirst(private val maxWaitMs: Long = 8_000) {
    private val lookups = MutableStateFlow(0)

    /** A stream lookup: goes right away, and holds up [other] work while it runs. */
    suspend fun <T> playback(block: suspend () -> T): T {
        lookups.update { it + 1 }
        try {
            return block()
        } finally {
            lookups.update { it - 1 }
        }
    }

    /**
     * A stream lookup: [playback], unless it runs in [BackgroundWork] (filling the song cache,
     * which nobody is waiting to hear): then it's [other] work like the rest.
     */
    suspend fun <T> stream(block: suspend () -> T): T =
        if (currentCoroutineContext()[BackgroundWorkKey] != null) other(block) else playback(block)

    /** Anything else: waits until no stream is being looked up (or for [maxWaitMs] at most). */
    suspend fun <T> other(block: suspend () -> T): T {
        withTimeoutOrNull(maxWaitMs) { lookups.first { it == 0 } }
        return block()
    }
}

/**
 * Work nobody is waiting for, like the song cache fetching songs in the background:
 * `withContext(BackgroundWork) { … }`. Its stream lookups don't hold up other work
 * ([PlaybackFirst.stream]). Up to 0.60.2 they did, so the like button, lyrics and Home waited up
 * to 8 s whenever the cache was filling.
 */
object BackgroundWork : AbstractCoroutineContextElement(BackgroundWorkKey)

/** [BackgroundWork]'s key (an object can't be its own key: it isn't there yet while it's made). */
internal object BackgroundWorkKey : CoroutineContext.Key<BackgroundWork>
