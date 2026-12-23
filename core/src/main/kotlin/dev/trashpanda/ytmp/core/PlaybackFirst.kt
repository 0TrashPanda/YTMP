package dev.trashpanda.ytmp.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/**
 * How urgent work on a source is, most urgent first (docs/implementation/architecture.md#urgency).
 * Set it with `withContext(Urgency.SOON) { … }`; a stream lookup without one is [NOW], other work
 * [LOOKING]. The module gets it with each stream lookup (`?urgency=`), and the phone's Python
 * runs work in this order ([PlaybackFirst]).
 */
enum class Urgency : CoroutineContext.Element {
    /** A song someone is waiting to hear: tapped, or the room is stuck on it. */
    NOW,

    /** What someone is looking at or tapping: search, a page, lyrics, likes. */
    LOOKING,

    /** The next song, looked up early. It becomes [NOW] once it has to play (the module and the phone raise it). */
    SOON,

    /** Nobody waits: filling the song cache, the radio crawl, imports, saved playlists. */
    BACKGROUND;

    override val key: CoroutineContext.Key<*> get() = Key

    /** As the module's `urgency` parameter. */
    val param: String get() = name.lowercase()

    companion object Key : CoroutineContext.Key<Urgency>
}

/** Work nobody is waiting for, like the song cache fetching songs: `withContext(BackgroundWork) { … }`. */
val BackgroundWork = Urgency.BACKGROUND

/**
 * Someone asked to try a song now, also while YouTube's bot check pauses lookups (the room's
 * *Try again now*): `withContext(TryAgainNow) { … }` around the lookup.
 */
object TryAgainNow : CoroutineContext.Element, CoroutineContext.Key<TryAgainNow> {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * Work on a source that does everything in one place (the phone's Python) goes by [Urgency]:
 * work waits while more urgent work runs, up to [maxWaitMs], so a song that has to start
 * doesn't wait for a radio, lyrics or a page, and your search doesn't wait for the next song
 * being looked up early. Up to 0.60.2 cache fills held up everything for up to 8 s; up to
 * 0.61 the next-song lookup did (it counted as a song someone waits for).
 */
class PlaybackFirst(private val maxWaitMs: Long = 8_000) {
    private val running = MutableStateFlow(List(Urgency.entries.size) { 0 })

    /** [block] as work of [urgency]: waits until nothing more urgent runs (or [maxWaitMs]). */
    suspend fun <T> run(urgency: Urgency, block: suspend () -> T): T {
        if (urgency != Urgency.NOW) {
            withTimeoutOrNull(maxWaitMs) { running.first { counts -> (0 until urgency.ordinal).all { counts[it] == 0 } } }
        }
        running.update { counts -> counts.toMutableList().also { it[urgency.ordinal]++ } }
        try {
            return block()
        } finally {
            running.update { counts -> counts.toMutableList().also { it[urgency.ordinal]-- } }
        }
    }

    /** A song someone is waiting for: goes right away. */
    suspend fun <T> playback(block: suspend () -> T): T = run(Urgency.NOW, block)

    /** A stream lookup: as urgent as its context says ([Urgency]), else [Urgency.NOW]. */
    suspend fun <T> stream(block: suspend () -> T): T = run(currentCoroutineContext()[Urgency] ?: Urgency.NOW, block)

    /** Anything else: as its context says, but never above [Urgency.LOOKING]. */
    suspend fun <T> other(block: suspend () -> T): T =
        run(maxOf(currentCoroutineContext()[Urgency] ?: Urgency.LOOKING, Urgency.LOOKING), block)
}
