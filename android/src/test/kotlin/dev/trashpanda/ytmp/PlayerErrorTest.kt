package dev.trashpanda.ytmp

import androidx.media3.common.PlaybackException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a player error says about the song's source ([recoversInPlace]). */
class PlayerErrorTest {
    @Test
    fun `a player that took too long to release says nothing about the song cache's file`() {
        // The owner's phone, Dec 2026: "ERROR_CODE_TIMEOUT … Player release timed out" moved a
        // song from the song cache to direct.
        assertTrue(recoversInPlace(PlaybackException.ERROR_CODE_TIMEOUT, triedInPlace = 0))
    }

    @Test
    fun `the player's own trouble loads the song again from the same source`() {
        listOf(
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
        ).forEach { assertTrue(recoversInPlace(it, triedInPlace = 0), PlaybackException.getErrorCodeName(it)) }
    }

    @Test
    fun `a source that doesn't play still falls back to the next one`() {
        listOf(
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            // Unknown: could be either, so as before.
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        ).forEach { assertFalse(recoversInPlace(it, triedInPlace = 0), PlaybackException.getErrorCodeName(it)) }
    }

    @Test
    fun `a player error that keeps coming back from one source falls back after a few tries`() {
        assertTrue(recoversInPlace(PlaybackException.ERROR_CODE_TIMEOUT, triedInPlace = IN_PLACE_TRIES - 1))
        assertFalse(recoversInPlace(PlaybackException.ERROR_CODE_TIMEOUT, triedInPlace = IN_PLACE_TRIES))
    }
}
