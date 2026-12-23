package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.apply
import dev.trashpanda.ytmp.protocol.ProtocolJson
import java.io.File
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.builtins.ListSerializer
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.EpisodeProgress
import dev.trashpanda.ytmp.protocol.Permission
import dev.trashpanda.ytmp.protocol.ItemList
import dev.trashpanda.ytmp.protocol.RepeatMode
import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.OwnLookups
import dev.trashpanda.ytmp.protocol.Event
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.QueueItemResult
import dev.trashpanda.ytmp.protocol.QueuePosition
import dev.trashpanda.ytmp.protocol.RejectReason
import dev.trashpanda.ytmp.protocol.RoomState
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ServerMessage
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.SourceBlock
import kotlinx.coroutines.currentCoroutineContext
import kotlin.test.assertNotNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RoomTest {
    private fun song(n: Int, durationMs: Long = 60_000) =
        Song("ytm:song$n", "Song $n", listOf(ArtistRef(null, "Artist")), null, durationMs, emptyList())

    /** A client that rebuilds the room state from Welcome + events, like the frontend does. */
    private class FakeClient : Outbox {
        val messages = mutableListOf<ServerMessage>()
        lateinit var state: RoomState
        var participantId = ""

        override fun send(message: ServerMessage) {
            messages += message
            when (message) {
                is ServerMessage.Welcome -> { state = message.state; participantId = message.participantId }
                is ServerMessage.EventMessage -> state = state.apply(message.event)
                else -> Unit
            }
        }

        val events get() = messages.filterIsInstance<ServerMessage.EventMessage>().map { it.event }
    }

    private fun TestScope.newRoom(): Room =
        Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope) { testScheduler.currentTime }

    /** Joins as the owner, who may do everything (permissions are tested in RolesTest). */
    private suspend fun Room.connect(name: String = "Anna"): FakeClient {
        val client = FakeClient()
        join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", name, null, "owner-token"), client)
        return client
    }

    private suspend fun Room.run(client: FakeClient, command: Command) =
        handle(client.participantId, ClientMessage.CommandMessage("c", command))

    @Test
    fun `an episode resumes where your account says, and your account hears where you paused`() = runTest {
        val reports = mutableListOf<Triple<String, String, Long>>()
        val bookmarks = object : EpisodeBookmarks {
            override suspend fun progress(accountToken: String, episodeId: String) =
                if (accountToken == "anna-token") EpisodeProgress(episodeId, 20 * 60_000L, 60 * 60_000L, played = false) else null
            override fun report(accountToken: String, episode: Song, positionMs: Long) {
                reports += Triple(accountToken, episode.id, positionMs)
            }
        }
        val room = Room(
            "ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope,
            bookmarks = bookmarks,
        ) { testScheduler.currentTime }
        val anna = FakeClient()
        room.join(
            ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Anna", null, "owner-token", accountToken = "anna-token"), anna,
            account = AccountIdentity("anna@test", "Anna"),
        )
        val episode = Song("ytm:ep", "Episode", emptyList(), null, 60 * 60_000L, emptyList(), podcast = PodcastRef("MPSPp", "Podcast"))
        room.run(anna, Command.AddSongs(listOf(episode), QueuePosition.END))
        runCurrent()
        assertEquals(20 * 60_000L, anna.state.playback.positionMs)
        advanceTimeBy(60_000)
        room.run(anna, Command.Pause)
        assertEquals(Triple("anna-token", "ytm:ep", 21 * 60_000L), reports.single())
    }

    @Test
    fun `episodes play at the room's speed, music at 1, and the end comes sooner`() = runTest {
        val room = newRoom()
        val anna = room.connect()
        val episode = Song("ytm:ep", "Episode", emptyList(), null, 60 * 60_000L, emptyList(), podcast = PodcastRef("MPSPp", "Podcast"))
        room.run(anna, Command.AddSongs(listOf(episode, song(1)), QueuePosition.END))
        runCurrent()
        room.run(anna, Command.SetSpeed(1.5))
        assertEquals(1.5, anna.state.playback.speed)
        advanceTimeBy(60_000)
        room.handle(anna.participantId, ClientMessage.RequestSnapshot)
        val playback = (anna.messages.last() as ServerMessage.Snapshot).state.playback
        assertEquals(90_000L, playback.positionMs, "a minute at 1.5 is a minute and a half of the episode")
        room.run(anna, Command.SetSpeed(3.0))
        assertTrue(anna.messages.filterIsInstance<ServerMessage.Result>().last().error != null, "not a speed episodes play at")
        room.run(anna, Command.SetSpeed(1.33))
        assertTrue(anna.messages.filterIsInstance<ServerMessage.Result>().last().error != null, "not a step of 0.05")
        // A typed speed between the ones to pick from.
        room.run(anna, Command.SetSpeed(1.35))
        assertEquals(1.35, anna.state.playback.speed)
        room.run(anna, Command.SetSpeed(1.5))

        // The rest of the hour takes 39 minutes at 1.5; then the song plays at 1.
        advanceTimeBy(39 * 60_000L + 1_000)
        runCurrent()
        assertEquals("ytm:song1", anna.state.nowPlaying?.item?.song?.id)
        assertEquals(1.0, anna.state.playback.speed)
        // The room keeps the speed for the next episode, also after a restart.
        assertEquals(1.5, room.save().episodeSpeed)
    }

    @Test
    fun `each podcast starts at the speed it was last played at`() = runTest {
        val room = newRoom()
        val anna = room.connect()
        fun episode(n: Int, podcast: String) = Song("ytm:ep$n", "Episode $n", emptyList(), null, 10 * 60_000L, emptyList(), podcast = PodcastRef(podcast, podcast))
        room.run(anna, Command.AddSongs(listOf(episode(1, "news"), episode(2, "talk"), episode(3, "news"), episode(4, "other")), QueuePosition.END))
        runCurrent()
        room.run(anna, Command.SetSpeed(1.5)) // the news at 1.5
        room.run(anna, Command.Skip())
        runCurrent()
        // The next podcast has no speed of its own yet: it goes on at the last one used.
        assertEquals("ytm:ep2", anna.state.nowPlaying?.item?.song?.id)
        assertEquals(1.5, anna.state.playback.speed)
        room.run(anna, Command.SetSpeed(1.0)) // the talk at normal speed
        room.run(anna, Command.Skip())
        runCurrent()
        // The news again: at its own speed, not the talk's.
        assertEquals("ytm:ep3", anna.state.nowPlaying?.item?.song?.id)
        assertEquals(1.5, anna.state.playback.speed)
        // Kept with the room.
        assertEquals(mapOf("news" to 1.5, "talk" to 1.0), room.save().podcastSpeeds)
    }

    @Test
    fun `a client that follows the events has the room the host has`() = runTest {
        val room = newRoom()
        val anna = room.connect()
        val guest = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Carl", null, null), guest)
        val songs = (1..6).map { song(it) }
        room.run(anna, Command.AddSongs(songs.take(4), QueuePosition.END))
        room.run(guest, Command.AddSongs(songs.drop(4), QueuePosition.NEXT))
        runCurrent()
        room.run(anna, Command.MoveQueueItem(anna.state.queue.last().itemId, 0))
        room.run(anna, Command.RemoveQueueItem(anna.state.queue[1].itemId))
        room.run(anna, Command.ShuffleQueue)
        room.run(anna, Command.SetRepeat(RepeatMode.QUEUE))
        room.run(anna, Command.Skip())
        room.run(anna, Command.Skip())
        runCurrent()
        room.run(anna, Command.JumpTo(anna.state.history.first().itemId))
        room.run(anna, Command.MoveItem(anna.state.queue.first().itemId, ItemList.HISTORY, 0))
        room.run(anna, Command.UpdateSettings(name = "Party", fairOrder = true, voteSkip = true, maxSongsPerPerson = 10))
        room.run(anna, Command.CreateRole("Bouncer", "#ff0000", listOf(Permission.KICK, Permission.ADD_SONGS)))
        room.run(anna, Command.AssignRole(guest.participantId, anna.state.roles.last().id))
        room.run(guest, Command.VoteSkip(true))
        room.run(anna, Command.AutoplaySongs(listOf(song(7), song(8))))
        room.run(anna, Command.SetPassword("secret"))
        room.run(anna, Command.Pause)
        room.run(anna, Command.Kick(guest.participantId))
        room.run(anna, Command.ClearQueue)
        runCurrent()

        room.handle(anna.participantId, ClientMessage.RequestSnapshot)
        val host = (anna.messages.last() as ServerMessage.Snapshot).state
        assertEquals(host, anna.state.copy(playback = host.playback))
        // The web app replays the same events (frontend/src/lib/roomEvents.test.ts). Written
        // again with YTMP_WRITE_FIXTURES=1 (IDs are random, so not on every run).
        if (System.getenv("YTMP_WRITE_FIXTURES") == "1") {
            val start = (anna.messages.first() as ServerMessage.Welcome).state
            val fixture = buildJsonObject {
                put("start", ProtocolJson.encodeToJsonElement(RoomState.serializer(), start))
                put("events", ProtocolJson.encodeToJsonElement(ListSerializer(Event.serializer()), anna.events))
                put("end", ProtocolJson.encodeToJsonElement(RoomState.serializer(), host))
            }
            File("../frontend/src/lib/testdata/room-events.json").apply { parentFile.mkdirs() }.writeText(fixture.toString() + "\n")
        }
        // The room did change: this isn't two empty rooms.
        assertEquals("Party", anna.state.room.name)
        assertTrue(anna.state.roles.any { it.name == "Bouncer" } && anna.state.history.isNotEmpty() && anna.state.room.hasPassword)
    }

    @Test
    fun `the app's player connection keeps a participant here while its page is frozen`() = runTest {
        val room = newRoom()
        val page = room.connect()
        val other = room.connect("Ben")
        val me = page.participantId
        room.handle(me, ClientMessage.CommandMessage("c", Command.SetListening(true)))
        val token = (page.messages.first() as ServerMessage.Welcome).guestToken
        val player = FakeClient()
        room.attach(ClientMessage.Attach(PROTOCOL_VERSION, "ABCD", token), player)

        // The page's connection times out (Android froze it): the player still plays.
        room.disconnect(me, page)
        advanceTimeBy(20 * 60_000L)
        assertFalse(room.cleanup(15 * 60_000L))
        var anna = other.state.participants.single { it.id == me }
        assertTrue(anna.online && anna.listening)

        // The player's connection goes too: offline now, and a minute later it doesn't play any more.
        room.disconnect(me, player)
        assertFalse(other.state.participants.single { it.id == me }.online)
        advanceTimeBy(Room.GONE_PAUSE_MS + 1)
        anna = other.state.participants.single { it.id == me }
        assertFalse(anna.online || anna.listening)
    }

    @Test
    fun `speakers near someone's phone keep the music going, until they go offline`() = runTest {
        val room = newRoom()
        val page = room.connect()
        val other = room.connect("Ben")
        room.run(page, Command.AddSongs(listOf(song(1)), QueuePosition.END))
        room.run(page, Command.SetListening(true))
        room.run(page, Command.SetSpeakers(listOf("Woonkamer", " Woonkamer ", "")))
        room.run(page, Command.SetListening(false))
        runCurrent()
        assertTrue(other.state.playback.playing)
        assertEquals(listOf("Woonkamer"), other.state.participants.single { it.id == page.participantId }.speakers)

        // The phone goes: after a minute (it wasn't just a network hiccup) its speakers can't play the room any more.
        room.disconnect(page.participantId, page)
        assertEquals(listOf("Woonkamer"), other.state.participants.single { it.id == page.participantId }.speakers)
        advanceTimeBy(Room.GONE_PAUSE_MS + 1)
        assertEquals(emptyList(), other.state.participants.single { it.id == page.participantId }.speakers)
        runCurrent()
        assertFalse(other.state.playback.playing)
    }

    @Test
    fun `adding to an empty room starts playing`() = runTest {
        val room = newRoom()
        val client = room.connect()

        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()

        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)
        assertEquals("https://stream/ytm:song1", client.state.nowPlaying?.streamUrl)
        assertTrue(client.state.playback.playing)
        assertEquals(listOf("ytm:song2"), client.state.queue.map { it.song.id })
    }

    @Test
    fun `songs advance when they end`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()

        advanceTimeBy(60_001)
        runCurrent()

        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
        assertEquals(listOf(QueueItemResult.PLAYED), client.state.history.map { it.result })
    }

    @Test
    fun `play next puts songs at the front`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2), song(3)), QueuePosition.END))
        room.run(client, Command.AddSongs(listOf(song(4)), QueuePosition.NEXT))
        runCurrent()

        assertEquals(listOf("ytm:song4", "ytm:song2", "ytm:song3"), client.state.queue.map { it.song.id })
    }

    @Test
    fun `jumping ahead skips the songs in between`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2), song(3), song(4)), QueuePosition.END))
        runCurrent()

        val target = client.state.queue.first { it.song.id == "ytm:song4" }
        room.run(client, Command.JumpTo(target.itemId))
        runCurrent()

        assertEquals("ytm:song4", client.state.nowPlaying?.item?.song?.id)
        assertEquals(listOf("ytm:song1", "ytm:song2", "ytm:song3"), client.state.history.map { it.song.id })
        assertTrue(client.state.history.all { it.result == QueueItemResult.SKIPPED })
        assertTrue(client.state.queue.isEmpty())
    }

    @Test
    fun `jumping back makes later songs upcoming again`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2), song(3)), QueuePosition.END))
        runCurrent()
        room.run(client, Command.Skip())
        runCurrent()
        room.run(client, Command.Skip())
        runCurrent()
        // Now: history [1, 2], playing 3.

        room.run(client, Command.JumpTo(client.state.history.first().itemId))
        runCurrent()

        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)
        assertEquals(listOf("ytm:song2", "ytm:song3"), client.state.queue.map { it.song.id })
        assertTrue(client.state.history.isEmpty())
    }

    @Test
    fun `next while paused stays paused, unless it asks to play`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2), song(3)), QueuePosition.END))
        runCurrent()
        room.run(client, Command.Pause)
        runCurrent()

        room.run(client, Command.Skip())
        runCurrent()
        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
        assertFalse(client.state.playback.playing)

        // Like YouTube Music's Next: the next song plays.
        room.run(client, Command.Skip(play = true))
        runCurrent()
        assertEquals("ytm:song3", client.state.nowPlaying?.item?.song?.id)
        assertTrue(client.state.playback.playing)
    }

    @Test
    fun `pause stops the clock`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1)), QueuePosition.END))
        runCurrent()

        advanceTimeBy(10_000)
        room.run(client, Command.Pause)
        advanceTimeBy(100_000)
        runCurrent()

        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)
        assertEquals(10_000, client.state.playback.positionMs)
        assertEquals(false, client.state.playback.playing)
    }

    @Test
    fun `everyone sees the same events`() = runTest {
        val room = newRoom()
        val anna = room.connect("Anna")
        val ben = room.connect("Ben")
        room.run(ben, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()

        assertEquals(anna.state.queue, ben.state.queue)
        assertEquals(anna.state.nowPlaying, ben.state.nowPlaying)
        assertEquals("Ben", anna.state.queue.single().addedByName)
    }

    @Test
    fun `a guest reconnecting with their token is the same participant`() = runTest {
        val room = newRoom()
        val first = room.connect("Anna")
        val token = first.messages.filterIsInstance<ServerMessage.Welcome>().single().guestToken
        room.disconnect(first.participantId, first)

        val again = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Anna", token, null), again)

        assertEquals(first.participantId, again.participantId)
        assertEquals(1, again.state.participants.size)
    }

    @Test
    fun `a song that can't be resolved is skipped`() = runTest {
        val room = Room("ABCD", "Test", "t", RoomVisibility.PUBLIC, { id -> if (id == "ytm:song1") error("blocked") else "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()

        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
        assertTrue(client.events.any { it is Event.Notice })
        assertNull(client.state.queue.firstOrNull())
    }

    @Test
    fun `when the source is blocked for a while, the room pauses on the song instead of skipping`() = runTest {
        class Blocked : Exception("YouTube is blocking requests from this network for now (bot check)."), SourceBlocked
        var blocked = true
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> if (blocked) throw Blocked() else "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()

        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)
        assertEquals(listOf("ytm:song2"), client.state.queue.map { it.song.id })
        assertFalse(client.state.playback.playing)
        assertEquals("Paused: YouTube is blocking requests from this network for now (bot check).",
            client.events.filterIsInstance<Event.Notice>().last().message)

        // Play tries the same song again.
        blocked = false
        room.run(client, Command.Play)
        runCurrent()
        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)
        assertTrue(client.state.playback.playing)
    }

    @Test
    fun `the bot check shows on the room, which tries again by itself and plays on`() = runTest {
        val now = { testScheduler.currentTime }
        class Blocked : Exception("bot check. Try again in 2 min."), SourceBlocked {
            override val retryAtMs = now() + 120_000L
        }
        var blocked = true
        val asked = mutableListOf<String>()
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> asked += id; if (blocked) throw Blocked() else "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1)), QueuePosition.END))
        runCurrent()
        assertEquals(SourceBlock(retryAtMs = 120_000L), client.state.sourceBlock)
        assertFalse(client.state.playback.playing)

        // Still blocked at the first try: the same 2 minutes again, and one notice in all.
        advanceTimeBy(121_500)
        runCurrent()
        assertEquals(listOf("ytm:song1", "ytm:song1"), asked)
        assertEquals(1, client.events.filterIsInstance<Event.Notice>().size)

        blocked = false
        advanceTimeBy(121_500)
        runCurrent()
        assertNull(client.state.sourceBlock)
        assertEquals("https://stream/ytm:song1", client.state.nowPlaying?.streamUrl)
        assertTrue(client.state.playback.playing)
    }

    @Test
    fun `try again now asks the source even while it pauses lookups`() = runTest {
        class Blocked : Exception("bot check"), SourceBlocked
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id ->
            if (currentCoroutineContext()[TryAgainNow] == null) throw Blocked() else "https://stream/$id"
        }, backgroundScope) { testScheduler.currentTime }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1)), QueuePosition.END))
        runCurrent()
        assertNotNull(client.state.sourceBlock)

        room.run(client, Command.TryAgainNow)
        runCurrent()
        assertNull(client.state.sourceBlock)
        assertTrue(client.state.playback.playing)
    }

    @Test
    fun `play saved songs meanwhile skips the ones that aren't saved, until YouTube answers again`() = runTest {
        class Blocked : Exception("bot check"), SourceBlocked
        var blocked = true
        val saved = setOf("ytm:song3")
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id ->
            if (blocked && id !in saved) throw Blocked() else "https://stream/$id"
        }, backgroundScope) { testScheduler.currentTime }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2), song(3), song(4)), QueuePosition.END))
        runCurrent()
        assertEquals("ytm:song1", client.state.nowPlaying?.item?.song?.id)

        room.run(client, Command.PlaySavedMeanwhile)
        runCurrent()
        assertEquals("ytm:song3", client.state.nowPlaying?.item?.song?.id)
        assertTrue(client.state.playback.playing)
        assertEquals(true, client.state.sourceBlock?.savedOnly)

        // At the retry time the room asks for a song YouTube refused, without playing it.
        blocked = false
        advanceTimeBy(Room.BLOCK_RETRY_MS + 1_500)
        runCurrent()
        assertNull(client.state.sourceBlock)
        assertEquals(QueueItemResult.SKIPPED, client.state.history.first { it.song.id == "ytm:song2" }.result)
    }

    @Test
    fun `the next song is looked up early as not urgent`() = runTest {
        val urgencies = mutableListOf<Pair<String, Urgency?>>()
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id ->
            urgencies += id to currentCoroutineContext()[Urgency]
            "https://stream/$id"
        }, backgroundScope) { testScheduler.currentTime }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()
        assertEquals(listOf("ytm:song1" to null, "ytm:song2" to Urgency.SOON), urgencies)
    }

    @Test
    fun `when the host's lookup fails, a listener that looks songs up itself plays on`() = runTest {
        class Blocked : Exception("bot check"), SourceBlocked
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { throw Blocked() }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.SetListening(true, ownLookups = OwnLookups.FALLBACK))
        room.run(client, Command.AddSongs(listOf(song(1)), QueuePosition.END))
        runCurrent()

        assertEquals("/api/audio/ytm%3Asong1", client.state.nowPlaying?.streamUrl)
        assertTrue(client.events.none { it is Event.Notice })
    }

    @Test
    fun `when everyone looks songs up first, the host doesn't, unless a speaker plays`() = runTest {
        val lookups = mutableListOf<String>()
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> lookups += id; "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.SetListening(true, ownLookups = OwnLookups.FIRST))
        room.run(client, Command.AddSongs(listOf(song(1), song(2)), QueuePosition.END))
        runCurrent()
        assertEquals("/api/audio/ytm%3Asong1", client.state.nowPlaying?.streamUrl)
        assertEquals(emptyList(), lookups)

        // Speakers near the phone play the host's link: the host looks the next song up again.
        room.run(client, Command.SetSpeakers(listOf("Kitchen")))
        room.run(client, Command.Skip())
        runCurrent()
        assertEquals("https://stream/ytm:song2", client.state.nowPlaying?.streamUrl)
        assertEquals(listOf("ytm:song2"), lookups)
    }

    @Test
    fun `a song the listeners looked up gets its length from their player`() = runTest {
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.SetListening(true, startsTogether = true, ownLookups = OwnLookups.FIRST))
        // A listing without a length.
        room.run(client, Command.AddSongs(listOf(song(1).copy(durationMs = 0), song(2)), QueuePosition.END))
        runCurrent()
        val itemId = client.state.nowPlaying!!.item.itemId
        assertTrue(client.state.playback.starting)

        room.run(client, Command.PlayerReady(itemId, durationMs = 204_000))
        runCurrent()
        assertEquals(204_000, client.state.nowPlaying?.item?.song?.durationMs)
        assertTrue(client.state.playback.playing)
        // It keeps its stream: without one it said loading forever, with no sound.
        assertEquals("/api/audio/ytm%3Asong1", client.state.nowPlaying?.streamUrl)

        // It ends by itself after that length.
        advanceTimeBy(205_000)
        runCurrent()
        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
    }

    @Test
    fun `a player that played the song to its end moves the room on, when it's where the room is`() = runTest {
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.SetListening(true))
        // The listing says 3:30; the audio is 3:20.
        room.run(client, Command.AddSongs(listOf(song(1).copy(durationMs = 210_000), song(2), song(3).copy(durationMs = 0), song(4)), QueuePosition.END))
        runCurrent()
        val first = client.state.nowPlaying!!.item.itemId

        // Early (a stream that broke off): not taken.
        advanceTimeBy(60_000)
        room.run(client, Command.PlayerEnded(first, 60_000))
        runCurrent()
        assertEquals(first, client.state.nowPlaying?.item?.itemId)
        // Far from where the room is: not taken either.
        room.run(client, Command.PlayerEnded(first, 200_000))
        runCurrent()
        assertEquals(first, client.state.nowPlaying?.item?.itemId)

        advanceTimeBy(140_000)
        room.run(client, Command.PlayerEnded(first, 200_000))
        runCurrent()
        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
        assertEquals(QueueItemResult.PLAYED, client.state.history.last().result)

        // Without a length, the player's end is how the song ends.
        room.run(client, Command.Skip())
        runCurrent()
        val noLength = client.state.nowPlaying!!.item
        assertEquals("ytm:song3", noLength.song.id)
        advanceTimeBy(30_000)
        room.run(client, Command.PlayerEnded(noLength.itemId, 30_000))
        runCurrent()
        assertEquals("ytm:song4", client.state.nowPlaying?.item?.song?.id)
    }

    @Test
    fun `at a song's length the room waits a moment for players that say when they played it to its end`() = runTest {
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.SetListening(true, endsSongs = true))
        room.run(client, Command.AddSongs(listOf(song(1).copy(durationMs = 100_000), song(2).copy(durationMs = 100_000), song(3).copy(durationMs = 100_000), song(4)), QueuePosition.END))
        runCurrent()
        val first = client.state.nowPlaying!!.item.itemId

        // At the length the player (a little behind) still plays its last moment.
        advanceTimeBy(100_400)
        runCurrent()
        assertEquals(first, client.state.nowPlaying?.item?.itemId)
        // Its end moves the room on at once.
        room.run(client, Command.PlayerEnded(first, 100_000))
        runCurrent()
        assertEquals("ytm:song2", client.state.nowPlaying?.item?.song?.id)
        assertEquals(QueueItemResult.PLAYED, client.state.history.last().result)

        // No end from the player (its audio broke off): the room moves on a moment later all the same.
        advanceTimeBy(100_000 + Room.PLAYER_END_WAIT_MS + 100)
        runCurrent()
        assertEquals("ytm:song3", client.state.nowPlaying?.item?.song?.id)

        // A player that doesn't say so (an older app): the room moves on at the length, as before.
        room.run(client, Command.SetListening(true))
        advanceTimeBy(100_100)
        runCurrent()
        assertEquals("ytm:song4", client.state.nowPlaying?.item?.song?.id)
    }

    @Test
    fun `a player's end only counts from someone playing along, and repeat one plays it again`() = runTest {
        val room = Room("ABCD", "Test", "owner-token", RoomVisibility.PUBLIC, { id -> "https://stream/$id" }, backgroundScope) {
            testScheduler.currentTime
        }
        val client = room.connect()
        room.run(client, Command.AddSongs(listOf(song(1).copy(durationMs = 0), song(2)), QueuePosition.END))
        runCurrent()
        val item = client.state.nowPlaying!!.item.itemId
        advanceTimeBy(30_000)
        room.run(client, Command.PlayerEnded(item, 30_000))
        runCurrent()
        assertEquals(item, client.state.nowPlaying?.item?.itemId)

        room.run(client, Command.SetListening(true))
        room.run(client, Command.SetRepeat(RepeatMode.ONE))
        room.run(client, Command.PlayerEnded(item, 30_000))
        runCurrent()
        assertEquals(item, client.state.nowPlaying?.item?.itemId)
        assertTrue(client.state.playback.positionMs < 1_000)
    }

    @Test
    fun `only the hosting device can join a private room until it is made public`() = runTest {
        val room = Room("ABCD", "Solo", "owner-token", RoomVisibility.PRIVATE, { "x" }, backgroundScope) { testScheduler.currentTime }
        val owner = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Me", null, "owner-token"), owner, local = true)

        val friend = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Friend", null, null), friend, local = false)
        assertEquals(ServerMessage.Rejected(RejectReason.PRIVATE_ROOM), friend.messages.single())

        room.run(owner, Command.SetVisibility(RoomVisibility.PUBLIC))
        val again = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Friend", null, null), again, local = false)
        assertIs<ServerMessage.Welcome>(again.messages.first())
        assertEquals(RoomVisibility.PUBLIC, owner.events.filterIsInstance<Event.RoomUpdated>().single().room.visibility)
    }

    @Test
    fun `only the owner can change visibility`() = runTest {
        val room = newRoom()
        val guest = FakeClient()
        room.join(ClientMessage.Hello(PROTOCOL_VERSION, "ABCD", "Guest", null, null), guest)
        room.run(guest, Command.SetVisibility(RoomVisibility.PRIVATE))
        val result = guest.messages.filterIsInstance<ServerMessage.Result>().single()
        assertEquals(dev.trashpanda.ytmp.protocol.ErrorCode.PERMISSION_DENIED, result.error?.code)
    }

    @Test
    fun `outputs can be switched on, get a volume, and disappear with their device`() = runTest {
        val room = newRoom()
        val client = room.connect()
        var changes = 0
        room.addChangeListener { changes++ }
        val bose = OutputDevice("cast:bose", "Bose", dev.trashpanda.ytmp.protocol.OutputKind.CHROMECAST)

        room.setAvailableOutputs(listOf(bose))
        room.run(client, Command.SetOutput("cast:bose", active = true))
        room.run(client, Command.SetOutputVolume("cast:bose", 0.4))
        assertEquals(mapOf("cast:bose" to 0.4), room.view().activeOutputs)
        assertEquals(true, client.events.filterIsInstance<Event.OutputsChanged>().last().outputs.single().active)

        room.setAvailableOutputs(emptyList())
        assertEquals(emptyMap(), room.view().activeOutputs)
        assertTrue(changes >= 4)
    }

    @Test
    fun `an unknown output can't be switched on`() = runTest {
        val room = newRoom()
        val client = room.connect()
        room.run(client, Command.SetOutput("cast:nope", active = true))
        assertEquals(dev.trashpanda.ytmp.protocol.ErrorCode.NOT_FOUND, client.messages.filterIsInstance<ServerMessage.Result>().last().error?.code)
    }
}
