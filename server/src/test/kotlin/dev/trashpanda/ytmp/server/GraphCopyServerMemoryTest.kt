package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** Devices asking for a big song graph filled the server's memory, and its whole machine's (Dec 2026). */
class GraphCopyServerMemoryTest {
    @Test
    fun `copies of a graph of 800,000 links for four accounts at once fit in the server's memory`() {
        val dir = Files.createTempDirectory("ytmp").toFile()
        val output = File(dir, "output.txt")
        // The server's limit (JAVA_OPTS in server/Dockerfile).
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx1g", "-XX:+ExitOnOutOfMemoryError",
            "-cp", System.getProperty("java.class.path"), "dev.trashpanda.ytmp.server.GraphCopyServerMemoryTestKt", dir.path,
        ).redirectErrorStream(true).redirectOutput(output).start()
        val done = process.waitFor(3, TimeUnit.MINUTES)
        if (!done) process.destroyForcibly()
        val said = output.readText()
        println(said)
        dir.deleteRecursively()
        assertEquals(0, if (done) process.exitValue() else -1, said)
    }
}

fun main(args: Array<String>) {
    val db = Database.open(DatabaseConfig(path = File(args[0], "ytmp.db").path))
    fun numbers(count: Int) = "WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < ${count - 1})"
    db.transaction { c ->
        c.createStatement().use { s ->
            s.executeUpdate("INSERT INTO songs (n, id, match_key, duration_ms) ${numbers(50_000)} SELECT i, 'song-number-' || i, 'title ' || i || '|artist', 200000 FROM n")
            s.executeUpdate("INSERT INTO song_sources (n, source_id, song, data, updated_at) ${numbers(50_000)} SELECT i + 1, 'ytm:video' || i, i, x'00', 0 FROM n")
            s.executeUpdate("INSERT INTO song_edge_kinds (n, scope, account_id) VALUES (1, 'ytm', '')")
            s.executeUpdate(
                """INSERT INTO song_edges (from_song, to_song, kind, solo_plays, shared_plays, skips, ytm_rank, updated_at, seen, rank_sum)
                   ${numbers(800_000)} SELECT i / 16, (i / 16 + 1 + (i % 16) * 997) % 50000, 1, 0, 0, 0, 22, 1795593000000, 1, 22 FROM n""",
            )
        }
    }
    val graph = SongGraph(db)
    val started = System.currentTimeMillis()
    val copies = listOf("anna", "bert", "cleo", "dirk").map { graph.full(it, HistoryRadio.ALL, GraphTuning()) }
    check(copies.all { it.edges.size == 800_000 })
    println("four copies in ${System.currentTimeMillis() - started} ms")
    val again = System.currentTimeMillis()
    val same: GraphFull = graph.full("dirk", HistoryRadio.ALL, GraphTuning())
    check(same === copies.last()) { "Asked again soon: the same copy" }
    println("asked again: ${System.currentTimeMillis() - again} ms")
}
