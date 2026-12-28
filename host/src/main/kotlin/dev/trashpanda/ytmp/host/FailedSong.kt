package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.core.RoomView

/**
 * A speaker doesn't keep trying a song it couldn't play. But when the room stopped on that song
 * and starts it again (someone pressed play, or YouTube's bot check is over), it's a new try.
 */
internal class FailedSong {
    private var roomStopped = false

    /** Call on every round, with whether the current song [failed] here: true when it should be loaded again. */
    fun tryAgain(view: RoomView, failed: Boolean): Boolean {
        val stopped = !view.playing && !view.starting
        val again = failed && roomStopped && !stopped
        roomStopped = failed && stopped
        return again
    }
}
