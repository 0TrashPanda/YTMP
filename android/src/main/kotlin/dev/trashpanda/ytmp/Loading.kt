package dev.trashpanda.ytmp

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * How the phone's player loads a song from the internet: docs/implementation/outputs/playback-health.md#loading.
 *
 * In one go, then the radio sleeps. ExoPlayer's default keeps 50 s ahead and tops that up
 * every minute or so, which kept the mobile radio waking up all through a song (each time
 * with its high-power tail of several seconds). Now it loads up to [AHEAD_MS] ahead: a song
 * as a whole, a long episode 10 minutes at a time, filled up again once less than [REFILL_MS]
 * is left. That's also what the song cache keeps as it passes.
 */
@OptIn(UnstableApi::class)
object Loading {
    /** Load this far ahead: any song as a whole; an episode or a long mix in steps of this. */
    const val AHEAD_MS = 10 * 60_000

    /** Load again once less than this is left. */
    const val REFILL_MS = 60_000

    /** Wi-Fi drops and mobile data comes back: keep trying (1 s, 2 s, … every 5 s) about this many times. */
    const val NETWORK_RETRIES = 40

    /** At most this long (ms) between tries. */
    const val MAX_RETRY_DELAY_MS = 5_000L

    /** Other errors are tried again this often, like Media3 does; then the player's fallback takes over. */
    const val OTHER_RETRIES = 3

    fun control(): LoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMsForStreaming(
            REFILL_MS,
            AHEAD_MS,
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        )
        .build()

    /**
     * Through a network switch without losing anything: what's loaded stays, and loading goes on
     * from the byte where it stopped (a range request) as soon as there's a network again.
     * Only a refused link (or what isn't the network) becomes a player error, and with it the
     * player's own fallback to another source.
     */
    val errors: LoadErrorHandlingPolicy = object : DefaultLoadErrorHandlingPolicy() {
        // How long it keeps trying is up to [retryDelayMs] alone.
        override fun getMinimumLoadableRetryCount(dataType: Int) = Int.MAX_VALUE

        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            retryDelayMs(info.exception, info.errorCount) ?: super.getRetryDelayMsFor(info).let { if (info.errorCount > OTHER_RETRIES) C.TIME_UNSET else it }
    }

    /**
     * When to try loading again after [error], the [errorCount]th in a row (it starts over once
     * loading got further): null for Media3's default (up to [OTHER_RETRIES]), [C.TIME_UNSET] to give up.
     */
    fun retryDelayMs(error: IOException, errorCount: Int): Long? =
        retryDelayMs(refused = error is HttpDataSource.InvalidResponseCodeException, connection = isConnectionTrouble(error), errorCount)

    /** [retryDelayMs] for an error that is a [refused] link (403 and the like) or [connection] trouble. */
    fun retryDelayMs(refused: Boolean, connection: Boolean, errorCount: Int): Long? = when {
        // Refused: tried a few times, as before; the player's fallback after.
        refused -> null
        connection -> if (errorCount > NETWORK_RETRIES) C.TIME_UNSET else minOf(errorCount * 1000L, MAX_RETRY_DELAY_MS)
        else -> null
    }

    /** The connection broke, timed out or couldn't be made: the network, not the link. */
    fun isConnectionTrouble(error: Throwable): Boolean {
        if (error is HttpDataSource.InvalidResponseCodeException) return false
        if (error is HttpDataSource.HttpDataSourceException &&
            error.reason in setOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        ) return true
        return generateSequence(error) { it.cause }.take(6).any {
            it is SocketException || it is UnknownHostException || it is InterruptedIOException || it is SSLException
        }
    }
}
