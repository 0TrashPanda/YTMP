package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.ErrorCode
import dev.trashpanda.ytmp.protocol.ErrorInfo
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.Participant
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ServerMessage
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Speakers near someone's phone: the phone says how loud they play, and the room volume can set it. */
class SpeakersVolumeTest {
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

    private suspend fun Room.connect(name: String, ownerToken: String? = null): Client {
        val c = Client()
        join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", name, null, ownerToken), c)
        return c
    }

    private var n = 0

    private suspend fun Room.run(c: Client, command: Command): ErrorInfo? {
        val id = "c${n++}"
        handle(c.id, ClientMessage.CommandMessage(id, command))
        return c.results.getValue(id)
    }

    private suspend fun Room.participant(c: Client, id: String): Participant {
        handle(c.id, ClientMessage.RequestSnapshot)
        return (c.messages.last() as ServerMessage.Snapshot).state.participants.single { it.id == id }
    }

    @Test
    fun `the phone says how loud its speakers play, and the room volume sets it`() = runTest {
        val room = newRoom()
        val owner = room.connect("Sam", ownerToken = "owner-token")
        val guest = room.connect("Anna")
        assertNull(room.run(guest, Command.SetSpeakers(listOf("Kitchen"))))
        assertNull(room.run(guest, Command.SetSpeakersVolume(0.4)))
        assertEquals(0.4, room.participant(owner, guest.id).speakersVolume)
        assertEquals(0, room.participant(owner, guest.id).speakersVolumeChanges)

        // The owner (who may change the volume) turns it up: the phone sees the count go up.
        assertNull(room.run(owner, Command.SetSpeakersVolume(0.7, guest.id)))
        val after = room.participant(owner, guest.id)
        assertEquals(0.7, after.speakersVolume)
        assertEquals(1, after.speakersVolumeChanges)
    }

    @Test
    fun `only people who may change the volume set someone else's speakers`() = runTest {
        val room = newRoom()
        room.connect("Sam", ownerToken = "owner-token")
        val anna = room.connect("Anna")
        val bo = room.connect("Bo")
        room.run(anna, Command.SetSpeakers(listOf("Kitchen")))
        assertEquals(ErrorCode.PERMISSION_DENIED, room.run(bo, Command.SetSpeakersVolume(0.1, anna.id))?.code)
    }

    @Test
    fun `no speakers, nothing to set, and stopping forgets the volume`() = runTest {
        val room = newRoom()
        val owner = room.connect("Sam", ownerToken = "owner-token")
        val anna = room.connect("Anna")
        assertEquals(ErrorCode.NOT_FOUND, room.run(owner, Command.SetSpeakersVolume(0.5, anna.id))?.code)
        room.run(anna, Command.SetSpeakers(listOf("Kitchen")))
        room.run(anna, Command.SetSpeakersVolume(0.3))
        room.run(anna, Command.SetSpeakers(emptyList()))
        assertNull(room.participant(owner, anna.id).speakersVolume)
    }
}
