package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.core.SongMatch
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.EdgeKind
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphFullNode
import dev.trashpanda.ytmp.protocol.GraphFullRadio
import dev.trashpanda.ytmp.protocol.GraphRows
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphCopyStoreTest {
    private val now = 1_000_000_000_000L

    private fun song(id: String, title: String = "Song $id") = Song(id, title, listOf(ArtistRef(null, "Artist")), null, 200_000, emptyList())

    /** a → b → c, played after each other; c's only version on the server is YouTube Music's. */
    private val graph = GraphFull(
        now, GraphTuning(), HistoryRadio.ALL,
        nodes = listOf("ytm:a", "ytm:b", "ytm:c").map { GraphFullNode(listOf(it), SongMatch.key(song(it)), 200_000) },
        edges = listOf(
            listOf(0L, 1L, EdgeKind.entries.indexOf(EdgeKind.PERSONAL).toLong(), 3, 0, 0, 0, -1, 0, now, 0),
            listOf(1L, 2L, EdgeKind.entries.indexOf(EdgeKind.PERSONAL).toLong(), 3, 0, 0, 0, -1, 0, now, 0),
        ),
    )

    @Test
    fun `the phone's songs are matched to the copy by ID or by title, artist and length, and radios rank like the server`() = runTest {
        val file = Files.createTempDirectory("ytmp").resolve("graph-copy.json").toFile()
        var reachable = true
        // On the phone: a, b, and a music file of c that was never played (only its title, artist and length say what it is).
        val songs = listOf(song("ytm:a"), song("ytm:b"), song("local:phone:s:c.m4a", "Song ytm:c"))
        val asked = mutableListOf<String?>()
        val store = GraphCopyStore(file, this, { songs }, { known -> asked += known; if (reachable) GraphCopyAnswer.New(graph) else null }, clock = { now })
        assertTrue(store.refresh())
        assertEquals(listOf("ytm:b", "local:phone:s:c.m4a"), store.similar("ytm:a").map { it.id })
        // From c: b (played before it), and a before that, further along the walk.
        assertEquals(listOf("ytm:b", "ytm:a"), store.similar("local:phone:s:c.m4a").map { it.id })

        // Offline: the old copy stays, also for a new store reading it from the file.
        reachable = false
        assertFalse(store.refresh())
        val again = GraphCopyStore(file, this, { songs }, { _ -> null }, clock = { now })
        assertEquals(listOf("ytm:b", "local:phone:s:c.m4a"), again.similar("ytm:a").map { it.id })

        // Switched off: the copy is gone, and radios get nothing from it.
        again.setEnabled(false)
        assertFalse(file.exists())
        assertEquals(emptyList(), again.similar("ytm:a"))
    }

    @Test
    fun `the copy is fetched again only when the server says it changed, and uses the server's groups`() = runTest {
        val file = Files.createTempDirectory("ytmp").resolve("graph-copy.json").toFile()
        // The server put a and c in one group, b in another: a radio from a then has c before b.
        val served = graph.copy(groups = listOf(0, 1, 0), version = "1:10/ALL|7", edges = graph.edges + listOf(listOf(0L, 2L, EdgeKind.entries.indexOf(EdgeKind.PERSONAL).toLong(), 3, 0, 0, 0, -1, 0, now, 0)))
        val asked = mutableListOf<String?>()
        var answer: GraphCopyAnswer = GraphCopyAnswer.New(served)
        val songs = listOf(song("ytm:a"), song("ytm:b"), song("ytm:c"))
        val store = GraphCopyStore(file, this, { songs }, { known -> asked += known; answer }, clock = { now })
        assertTrue(store.refresh())
        assertEquals(listOf("ytm:c", "ytm:b"), store.similar("ytm:a").map { it.id })
        answer = GraphCopyAnswer.Unchanged
        assertTrue(store.refresh())
        assertEquals(listOf(null, "1:10/ALL|7"), asked)
        assertEquals(listOf("ytm:c", "ytm:b"), store.similar("ytm:a").map { it.id })
    }

    @Test
    fun `refreshes asked for at once share one download`() = runTest {
        val file = Files.createTempDirectory("ytmp").resolve("graph-copy.json").toFile()
        val served = CompletableDeferred<GraphCopyAnswer>()
        var asked = 0
        val store = GraphCopyStore(file, this, { emptyList() }, { _ -> asked++; served.await() }, clock = { now })
        // A start asks three times within seconds (the hourly check, the new login, the window).
        val all = List(3) { async { store.refresh() } }
        runCurrent()
        served.complete(GraphCopyAnswer.New(graph))
        assertEquals(listOf(true, true, true), all.awaitAll())
        assertEquals(1, asked)
        // Done: the next one asks again.
        assertTrue(store.refresh())
        assertEquals(2, asked)
    }

    @Test
    fun `a copy that keeps stopping the app isn't tried by itself for a day`() = runTest {
        val file = Files.createTempDirectory("ytmp").resolve("graph-copy.json").toFile()
        val underWay = java.io.File(file.path + ".making")
        var time = now
        var asked = 0
        /** A start of the app that asks by itself. */
        fun start() = backgroundScope.launch { GraphCopyStore(file, this, { emptyList() }, { _ -> asked++; GraphCopyAnswer.New(graph) }, clock = { time }).start() }
        // Stopped halfway twice (the app closed): tried again, and done it's forgotten.
        underWay.writeText("2 $time")
        start()
        runCurrent()
        assertEquals(1, asked)
        assertFalse(underWay.exists())
        // Three times: not again, till a day later.
        file.delete()
        underWay.writeText("3 $time")
        start()
        runCurrent()
        assertEquals(1, asked)
        time += 25 * 3_600_000L
        start()
        runCurrent()
        assertEquals(2, asked)
    }

    @Test
    fun `a copy saved as JSON by an older version is still read, and saved smaller the next time`() = runTest {
        val file = Files.createTempDirectory("ytmp").resolve("graph-copy.json").toFile()
        val old = graph.copy(groups = listOf(0, -1, 1), version = "1:10/ALL|7")
        file.writeText("""{"madeAt":$now,"graph":${ProtocolJson.encodeToString(GraphFull.serializer(), old)}}""")
        val store = GraphCopyStore(file, this, { listOf(song("ytm:a"), song("ytm:b")) }, { _ -> GraphCopyAnswer.Unchanged }, clock = { now })
        assertEquals(now, store.status().madeAt)
        assertEquals(listOf("ytm:b"), store.similar("ytm:a").map { it.id })
        assertTrue(store.refresh())
        assertTrue(file.length() < 1_000)
        assertEquals(old, file.inputStream().buffered().use(GraphCopyFile::read).graph)
        // Cut off partway: no copy, rather than half of one.
        file.writeBytes(file.readBytes().let { it.copyOf(it.size / 2) })
        assertEquals(0, GraphCopyStore(file, this, { emptyList() }, { _ -> null }, clock = { now }).status().links)
    }

    @Test
    fun `numbers of any size survive the copy's file`() {
        val odd = listOf(listOf(2L, 1L, 7, 0, 127, 128, 300, -1, Int.MAX_VALUE.toLong(), 0, 1), listOf(0L, 65_536L, 99, 1, 2, 3, 4, 5, 6, -5, 0), listOf(1L, -1L, 0, 0, 0, 0, 0, 0, 0, Long.MAX_VALUE, 0))
        val odder = graph.copy(nodes = listOf(GraphFullNode(listOf("ytm:é", "local:夜"), "", -1), GraphFullNode(emptyList(), "x".repeat(700), Long.MAX_VALUE)), edges = odd, radios = listOf(GraphFullRadio(-1, true, 5, listOf(1, -1, 70_000)), GraphFullRadio(0, false, 3, emptyList())), order = listOf(1, 0))
        fun again(graph: GraphFull) = java.io.ByteArrayOutputStream().also { GraphCopyFile.write(GraphCopyFile.Saved(7, graph), it) }.toByteArray().let { GraphCopyFile.read(it.inputStream().buffered()).graph }
        // With an order the links are kept sorted, without one as they came.
        assertEquals(odder.copy(edges = odd.sortedBy { it[0] }), again(odder))
        assertEquals(odder.copy(order = emptyList()), again(odder.copy(order = emptyList())))
    }

    @Test
    fun `links read from JSON are the same rows`() {
        val json = ProtocolJson.encodeToString(GraphFull.serializer(), graph)
        val read = ProtocolJson.decodeFromString(GraphFull.serializer(), json)
        assertTrue(read.edges is GraphRows)
        assertEquals(graph, read)
        assertEquals(json, ProtocolJson.encodeToString(GraphFull.serializer(), read))
    }
}
