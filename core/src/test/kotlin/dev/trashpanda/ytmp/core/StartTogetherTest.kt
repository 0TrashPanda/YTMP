package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.ErrorInfo
import dev.trashpanda.ytmp.protocol.Event
import dev.trashpanda.ytmp.protocol.MAX_START_WAIT_SECONDS
import dev.trashpanda.ytmp.protocol.OwnLookups
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.PlaybackStatus
import dev.trashpanda.ytmp.protocol.QueuePosition
import dev.trashpanda.ytmp.protocol.RoomState
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ServerMessage
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A new song waits for the players to load it, then starts for everyone together (docs/implementation/outputs/playback-sync.md). */
@OptIn(ExperimentalCoroutinesApi::class)
class StartTogetherTest {
    private fun song(n: Int) = Song("ytm:$n", "Song $n", listOf(ArtistRef(null, "Artist")), null, 180_000L, emptyList())

    private class Client : Outbox {
        val messages = mutableListOf<ServerMessage>()
        lateinit var welcome: ServerMessage.Welcome
        val results = mutableMapOf<String, ErrorInfo?>()

        override fun send(message: ServerMessage) {
            messages += message
            if (message is ServerMessage.Welcome) welcome = message
            if (message is ServerMessage.Result) results[message.id] = message.error
        }

        val id get() = welcome.participantId
    }

    private fun TestScope.newRoom() = Room("ABCD", "Party", "owner-token", RoomVisibility.PUBLIC, { "https://s/$it" }, backgroundScope) { testScheduler.currentTime }

    private suspend fun Room.connect(name: String, owner: Boolean = false): Client {
        val c = Client()
        join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", name, null, if (owner) "owner-token" else null), c)
        return c
    }

    private var n = 0

    private suspend fun Room.run(c: Client, command: Command): ErrorInfo? {
        val id = "c${n++}"
        handle(c.id, ClientMessage.CommandMessage(id, command))
        return c.results.getValue(id)
    }

    private suspend fun Room.state(c: Client): RoomState {
        handle(c.id, ClientMessage.RequestSnapshot)
        return (c.messages.last() as ServerMessage.Snapshot).state
    }

    private suspend fun Room.playback(c: Client): PlaybackStatus = state(c).playback

    private suspend fun Room.currentItem(c: Client): String = state(c).nowPlaying!!.item.itemId

    @Test
    fun `with nobody to wait for, a song starts at once`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        // An older player that doesn't say when it's ready.
        room.run(owner, Command.SetListening(true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val playback = room.playback(owner)
        assertTrue(playback.playing)
        assertFalse(playback.starting)
    }

    @Test
    fun `the only player stalling mid-song makes the room wait there until it has data again`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)
        assertNull(room.run(owner, Command.PlayerReady(item)))
        advanceTimeBy(10_000)

        // It ran dry at 9.5 s: the room waits there, shown as playing and loading.
        assertNull(room.run(owner, Command.PlayerStalled(item, 9_500)))
        var playback = room.playback(owner)
        assertTrue(playback.starting)
        assertFalse(playback.playing)
        assertEquals(9_500, playback.positionMs)
        advanceTimeBy(8_000)
        assertEquals(9_500, room.playback(owner).positionMs, "the clock stands still while it loads")

        // Data again: it goes on from the same spot.
        assertNull(room.run(owner, Command.PlayerReady(item)))
        playback = room.playback(owner)
        assertFalse(playback.starting)
        assertTrue(playback.playing)
        advanceTimeBy(2_000)
        assertEquals(11_500, room.playback(owner).let { it.positionMs + (testScheduler.currentTime - it.hostTimeMs) })
    }

    @Test
    fun `a stall with other players listening changes nothing, and a stall that never ends is waited for only so long`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)
        room.run(owner, Command.PlayerReady(item))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        advanceTimeBy(5_000)
        room.run(guest, Command.PlayerStalled(item, 4_000))
        assertTrue(room.playback(owner).playing, "the others keep playing")

        // Only the owner left: now a stall of theirs is waited for, up to 30 s.
        room.run(guest, Command.SetListening(false))
        room.run(owner, Command.PlayerStalled(item, 5_000))
        assertTrue(room.playback(owner).starting)
        advanceTimeBy(Room.STALL_WAIT_MS + 500)
        val playback = room.playback(owner)
        assertTrue(playback.playing)
        assertTrue(playback.positionMs in 5_000..5_600, "it goes on from where it stood: ${playback.positionMs}")
    }

    @Test
    fun `a new song waits for the players, then starts for everyone from the start`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)

        var playback = room.playback(owner)
        assertTrue(playback.starting)
        assertFalse(playback.playing)
        advanceTimeBy(1_000)
        // Ready for another song: doesn't count.
        assertNull(room.run(owner, Command.PlayerReady("other")))
        assertNull(room.run(owner, Command.PlayerReady(item)))
        playback = room.playback(owner)
        assertTrue(playback.starting)
        assertEquals(0, playback.positionMs)

        assertNull(room.run(guest, Command.PlayerReady(item)))
        playback = room.playback(owner)
        assertFalse(playback.starting)
        assertTrue(playback.playing)
        assertEquals(0, playback.positionMs)
        assertEquals(testScheduler.currentTime, playback.hostTimeMs)
    }

    @Test
    fun `a player that doesn't load the song in time doesn't hold up the others for long`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        // 2 s by default.
        advanceTimeBy(1_900)
        assertTrue(room.playback(owner).starting)
        advanceTimeBy(200)
        val playback = room.playback(owner)
        assertTrue(playback.playing)
        // It started at the deadline, from the start.
        assertTrue(playback.positionMs in 0..200)
    }

    @Test
    fun `a song never starts before a player has it, however long that takes`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)
        advanceTimeBy(60_000)
        var playback = room.playback(owner)
        assertTrue(playback.starting)
        assertEquals(0, playback.positionMs)

        // The first one has it, long after the room's 2 s: it starts at once, from the start.
        room.run(guest, Command.PlayerReady(item))
        playback = room.playback(owner)
        assertTrue(playback.playing)
        assertEquals(0, playback.positionMs)
        assertEquals(testScheduler.currentTime, playback.hostTimeMs)
    }

    @Test
    fun `a song no player can play is skipped, and the room pauses when that keeps happening`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        room.run(owner, Command.AddSongs((2..6).map(::song), QueuePosition.END))
        runCurrent()
        var item = room.currentItem(owner)

        // One can't play it: the other one is still waited for.
        room.run(owner, Command.PlayerReady(item, failed = true))
        advanceTimeBy(5_000)
        assertEquals(item, room.currentItem(owner))
        assertTrue(room.playback(owner).starting)
        // Neither can: on to the next song.
        room.run(guest, Command.PlayerReady(item, failed = true))
        runCurrent()
        assertEquals("ytm:2", room.state(owner).nowPlaying!!.item.song.id)

        // One player having it is enough: the one that can't catches up or stays quiet.
        item = room.currentItem(owner)
        room.run(owner, Command.PlayerReady(item, failed = true))
        room.run(guest, Command.PlayerReady(item))
        assertTrue(room.playback(owner).playing)

        // Three songs in a row nobody can play: probably no internet there, so it pauses.
        room.run(owner, Command.Skip())
        repeat(3) {
            runCurrent()
            val next = room.currentItem(owner)
            room.run(owner, Command.PlayerReady(next, failed = true))
            room.run(guest, Command.PlayerReady(next, failed = true))
        }
        runCurrent()
        val state = room.state(owner)
        assertEquals("ytm:5", state.nowPlaying!!.item.song.id)
        assertFalse(state.playback.playing)
        assertFalse(state.playback.starting)
    }

    /** A room whose only player looks songs up itself, with songs 1 to 5 (1 plays). */
    private suspend fun TestScope.lookingUpItself(): Pair<Room, Client> {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.SetListening(true, startsTogether = true, ownLookups = OwnLookups.FIRST))
        room.run(owner, Command.PlayNow(song(1)))
        room.run(owner, Command.AddSongs((2..5).map(::song), QueuePosition.END))
        runCurrent()
        return room to owner
    }

    @Test
    fun `the bot check in the listener's own lookup pauses on the song, and the room tries again by itself`() = runTest {
        val (room, owner) = lookingUpItself()
        val item = room.currentItem(owner)
        suspend fun refuse() = room.run(owner, Command.PlayerReady(item, failed = true, blockedForMs = 120_000))
        refuse()
        runCurrent()
        var state = room.state(owner)
        assertEquals(item, state.nowPlaying!!.item.itemId, "not skipped")
        assertEquals(120_000, state.sourceBlock?.retryAtMs)
        assertFalse(state.playback.playing || state.playback.starting)

        // Still refused at the first try: the block stays the whole time, and it waits again.
        advanceTimeBy(121_500)
        assertTrue(room.playback(owner).starting, "the player is asked again")
        assertNotNull(room.state(owner).sourceBlock)
        refuse()
        assertFalse(room.playback(owner).starting)
        assertEquals(1, owner.messages.count { it is ServerMessage.EventMessage && it.event is Event.Notice })

        advanceTimeBy(121_500)
        room.run(owner, Command.PlayerReady(item))
        state = room.state(owner)
        assertEquals(item, state.nowPlaying!!.item.itemId)
        assertTrue(state.playback.playing)
        assertNull(state.sourceBlock)
    }

    @Test
    fun `speakers near a device the bot check stopped don't have the song either, whoever answers first`() = runTest {
        for (speakersFirst in listOf(true, false)) {
            val room = newRoom()
            val owner = room.connect("Owner", owner = true)
            room.run(owner, Command.SetListening(true, startsTogether = true, ownLookups = OwnLookups.FIRST))
            room.run(owner, Command.SetSpeakers(listOf("Kitchen"), startsTogether = true))
            room.run(owner, Command.PlayNow(song(1)))
            runCurrent()
            val item = room.currentItem(owner)
            val answers = listOf(Command.PlayerReady(item, speakers = true), Command.PlayerReady(item, failed = true, blockedForMs = 60_000))
            for (answer in if (speakersFirst) answers else answers.reversed()) room.run(owner, answer)
            runCurrent()
            val state = room.state(owner)
            assertFalse(state.playback.playing, "not playing in silence")
            assertNotNull(state.sourceBlock)
        }
    }

    @Test
    fun `playing only saved songs also skips what the listener's own lookup can't get, and stops when none come up`() = runTest {
        val (room, owner) = lookingUpItself()
        room.run(owner, Command.PlayerReady(room.currentItem(owner), failed = true, blockedForMs = 120_000))
        room.run(owner, Command.PlaySavedMeanwhile)
        runCurrent()
        assertEquals("ytm:2", room.state(owner).nowPlaying!!.item.song.id)
        room.run(owner, Command.PlayerReady(room.currentItem(owner), failed = true, blockedForMs = 120_000))
        runCurrent()
        assertEquals("ytm:3", room.state(owner).nowPlaying!!.item.song.id)
        // This one is on the computer.
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        assertTrue(room.playback(owner).playing)
        assertEquals(true, room.state(owner).sourceBlock?.savedOnly)

        room.run(owner, Command.AddSongs((10..60).map(::song), QueuePosition.END))
        room.run(owner, Command.Skip())
        repeat(60) {
            runCurrent()
            if (room.playback(owner).starting) room.run(owner, Command.PlayerReady(room.currentItem(owner), failed = true, blockedForMs = 120_000))
        }
        val state = room.state(owner)
        assertFalse(state.playback.playing || state.playback.starting)
        assertTrue(state.queue.size > 20, "it doesn't go through the whole queue: ${state.queue.size} left")
    }

    @Test
    fun `paused after songs no player could play, play waits for the players again`() = runTest {
        val (room, owner) = lookingUpItself()
        repeat(3) {
            runCurrent()
            room.run(owner, Command.PlayerReady(room.currentItem(owner), failed = true))
        }
        runCurrent()
        assertFalse(room.playback(owner).starting)
        room.run(owner, Command.Play)
        runCurrent()
        assertTrue(room.playback(owner).starting, "not playing on in silence")
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        assertTrue(room.playback(owner).playing)
    }

    @Test
    fun `how long a new song waits for everyone is a room setting, and 0 starts with the first player`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        assertEquals(2, room.state(owner).settings.startWaitSeconds)
        assertNotNull(room.run(owner, Command.UpdateSettings(startWaitSeconds = MAX_START_WAIT_SECONDS + 1)))

        assertNull(room.run(owner, Command.UpdateSettings(startWaitSeconds = 5)))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        advanceTimeBy(4_500)
        assertTrue(room.playback(owner).starting)
        advanceTimeBy(1_000)
        assertTrue(room.playback(owner).playing)

        assertNull(room.run(owner, Command.UpdateSettings(startWaitSeconds = 0)))
        room.run(owner, Command.PlayNow(song(2)))
        runCurrent()
        assertTrue(room.playback(owner).starting)
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        runCurrent()
        assertTrue(room.playback(owner).playing)
    }

    @Test
    fun `a player that stops listening while the song waits isn't waited for`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        val guest = room.connect("Guest")
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(guest, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        room.run(owner, Command.PlayerReady(room.currentItem(owner)))
        room.run(guest, Command.SetListening(false))
        advanceTimeBy(1_000)
        assertTrue(room.playback(owner).playing)
    }

    @Test
    fun `speakers near a phone are waited for on their own`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.SetSpeakers(listOf("Kitchen"), startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)
        // The phone's own player isn't playing: its ready doesn't count for the speakers.
        room.run(owner, Command.PlayerReady(item))
        assertTrue(room.playback(owner).starting)
        room.run(owner, Command.PlayerReady(item, speakers = true))
        assertTrue(room.playback(owner).playing)
    }

    @Test
    fun `pausing or seeking while the song waits ends the wait`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        room.run(owner, Command.Pause)
        var playback = room.playback(owner)
        assertFalse(playback.starting)
        assertFalse(playback.playing)
        assertEquals(0, playback.positionMs)

        room.run(owner, Command.PlayNow(song(2)))
        runCurrent()
        assertTrue(room.playback(owner).starting)
        room.run(owner, Command.Seek(30_000))
        playback = room.playback(owner)
        assertFalse(playback.starting)
        assertTrue(playback.playing)
        assertEquals(30_000, playback.positionMs)
    }

    @Test
    fun `a song of unknown length can be sought into, not just to the start`() = runTest {
        // Some listings leave the length out (0). An hour-long DJ set kept going back to 0 s:
        // every seek was clamped to that "length".
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.PlayNow(song(1).copy(durationMs = 0)))
        runCurrent()
        room.run(owner, Command.Seek(1_400))
        assertEquals(1_400, room.playback(owner).positionMs)
        room.run(owner, Command.Seek(40 * 60_000))
        assertEquals(40 * 60_000L, room.playback(owner).positionMs)
    }

    @Test
    fun `the song doesn't end while it waits`() = runTest {
        val room = newRoom()
        val owner = room.connect("Owner", owner = true)
        room.run(owner, Command.SetListening(true, startsTogether = true))
        room.run(owner, Command.PlayNow(song(1)))
        runCurrent()
        val item = room.currentItem(owner)
        advanceTimeBy(1_500)
        room.run(owner, Command.PlayerReady(item))
        // Ends 180 s after it started, not after it was resolved.
        advanceTimeBy(179_000)
        assertEquals(item, room.currentItem(owner))
        advanceTimeBy(2_000)
        assertEquals(null, room.state(owner).nowPlaying)
    }
}
