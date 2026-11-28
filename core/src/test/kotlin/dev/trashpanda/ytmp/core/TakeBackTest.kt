package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.QueuePosition
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ServerMessage
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A room that went on on this computer while the server couldn't be reached, and comes back (the desktop app offline). */
@OptIn(ExperimentalCoroutinesApi::class)
class TakeBackTest {
    private fun song(n: Int) = Song("ytm:song$n", "Song $n", listOf(ArtistRef(null, "Artist")), null, 600_000, emptyList())

    private class Client : Outbox {
        val messages = mutableListOf<ServerMessage>()
        val id get() = messages.filterIsInstance<ServerMessage.Welcome>().last().participantId
        override fun send(message: ServerMessage) {
            messages += message
        }
    }

    private fun TestScope.newRoom(): Room =
        Room("ABCD", "Solo", "owner-token", RoomVisibility.PRIVATE, { id -> "https://stream/$id" }, backgroundScope) { testScheduler.currentTime }

    private suspend fun Room.join(name: String, owner: Boolean = false): Client {
        val client = Client()
        join(ClientMessage.Hello(PROTOCOL_VERSION, code, name, null, if (owner) ownerToken else null), client)
        return client
    }

    private suspend fun Room.run(client: Client, command: Command) =
        handle(client.id, ClientMessage.CommandMessage("c${client.messages.size}", command))

    @Test
    fun `nobody else changed it, so it takes back the queue, what played and the song, and plays`() = runTest {
        val server = newRoom()
        val me = server.join("Me", owner = true)
        server.run(me, Command.AddSongs(listOf(song(1), song(2), song(3)), QueuePosition.END))
        advanceTimeBy(1_000)
        // The connection goes; elsewhere song 1 played, song 2 plays now, song 4 was added.
        server.disconnect(me.id, me)
        val since = testScheduler.currentTime
        advanceTimeBy(60_000)
        assertFalse(server.changedByOthers(since, me.id, null))

        val elsewhere = newRoom()
        val there = elsewhere.join("Me", owner = true)
        elsewhere.run(there, Command.AddSongs(listOf(song(1), song(2), song(3), song(4)), QueuePosition.END))
        elsewhere.run(there, Command.Skip())
        val (clone, playing) = elsewhere.asClone()
        server.takeBack(clone, playing)

        val back = server.asClone().first
        assertEquals("ytm:song2", back.current?.song?.id)
        assertEquals(listOf("ytm:song3", "ytm:song4"), back.queue.map { it.song.id })
        assertTrue(back.history.any { it.song.id == "ytm:song1" })
        assertTrue(server.asClone().second)
    }

    @Test
    fun `someone else changed it or is in it, so it is refused`() = runTest {
        val server = newRoom()
        val me = server.join("Me", owner = true)
        val since = testScheduler.currentTime
        val friend = server.join("Friend")
        assertTrue(server.changedByOthers(since, me.id, null), "someone else is in it")

        server.run(friend, Command.AddSongs(listOf(song(5)), QueuePosition.END))
        server.disconnect(friend.id, friend)
        assertTrue(server.changedByOthers(since, me.id, null), "someone else added a song")
        // Before they did anything, it was mine.
        assertFalse(server.changedByOthers(testScheduler.currentTime + 1, me.id, null))
    }
}
