package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.core.GraphLinks
import dev.trashpanda.ytmp.protocol.EdgeKind
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A database from before migration 16 (the song graph in less space) keeps what it knows. The same on a big one: tools/graph-bench. */
class GraphMigrationTest {
    private val folder = Files.createTempDirectory("ytmp-migration").toFile()
    private val path = File(folder, "ytmp.db").path

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    /** A database as version 15 had it, with [rows]. */
    private fun before(vararg rows: String) = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
        c.createStatement().use { s ->
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER NOT NULL)")
            for (m in Database.MIGRATIONS.take(15)) for (sql in m) if (!sql.startsWith("postgres:")) s.executeUpdate(sql.removePrefix("sqlite:"))
            s.executeUpdate("INSERT INTO schema_version VALUES (15)")
            rows.forEach(s::executeUpdate)
        }
    }

    private fun data(id: String) = """{"id":"$id","title":"T $id","artists":[{"id":null,"name":"A"}],"album":null,"durationMs":200000,"thumbnails":[],"explicit":false,"podcast":null,"genre":null}"""

    @Test
    fun `links from before radios were kept are added to those of the kept radios, and what can't be read stays`() {
        val edge = "INSERT INTO song_edges (from_song, to_song, scope, account_id, solo_plays, shared_plays, skips, ytm_rank, updated_at, seen, rank_sum, confirmed) VALUES"
        before(
            "INSERT INTO songs VALUES ('za', 'a', 200000), ('yb', 'b', 200000), ('xc', 'c', 200000)",
            "INSERT INTO song_sources VALUES ('ytm:a', 'za', '${data("ytm:a")}', 1), ('ytm:b', 'yb', '${data("ytm:b")}', 2), ('ytm:c', 'xc', 'broken', 3)",
            // The second names a song that's nowhere else; the third isn't a list.
            "INSERT INTO radio_fetches VALUES ('r1', 'ytm:a', 50, 'room', '', '', '[\"ytm:b\"]'), ('r2', 'ytm:gone', 60, 'crawl', '', 'x', '[\"ytm:b\",\"ytm:gone\"]'), ('r3', 'ytm:a', 70, 'room', '', '', 'broken')",
            // a to b: in the radio (once, first place), and at place 3 and later from before. a to c: only from before.
            "$edge ('za', 'yb', 'ytm', '', 0, 0, 0, 0, 90, 1, 0, 0), ('za', 'xc', 'ytm', '', 0, 0, 0, 4, 10, 0, 0, 0), ('yb', 'xc', 'personal', 'anna', 2, 1, 1, NULL, 5, 0, 0, 0)",
            "INSERT INTO graph_groups VALUES ('anna', 'v', 'za', 0), ('anna', 'v', 'xc', 1)",
            "INSERT INTO graph_groups_made VALUES ('anna', 'v', '1:2', 3)",
        )
        val db = Database.open(DatabaseConfig(path = path))
        val graph = SongGraph(db)
        val sources = HashMap<Int, String>()
        db.use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT song, source_id FROM song_sources").use { while (it.next()) sources[it.getInt(1)] = it.getString(2) }
                s.executeQuery("SELECT song_groups FROM graph_groups WHERE account_id = 'anna'").use { it.next(); assertEquals("0,-1,1", it.getString(1)) }
                // Only what the radios don't say is still stored: the later time, and the link none of them made.
                s.executeQuery("SELECT COUNT(*) FROM song_edges").use { it.next(); assertEquals(3, it.getInt(1)) }
            }
        }
        assertEquals(setOf("ytm:a", "ytm:b", "ytm:c"), sources.values.toSet())
        val full = graph.full("anna", HistoryRadio.ALL, GraphTuning())
        val links = GraphLinks(full).all().map { l -> listOf(full.nodes[l[0].toInt()].sources.single(), full.nodes[l[1].toInt()].sources.single(), EdgeKind.entries[l[2].toInt()]) + l.drop(3) }.toSet()
        assertEquals(
            setOf(
                listOf("ytm:a", "ytm:b", EdgeKind.YTM, 0L, 0L, 0L, 1L, 0L, 0L, 90L, 0L),
                listOf("ytm:a", "ytm:c", EdgeKind.YTM, 0L, 0L, 0L, 0L, 4L, 0L, 10L, 0L),
                listOf("ytm:b", "ytm:c", EdgeKind.PERSONAL, 2L, 1L, 1L, 0L, -1L, 0L, 5L, 0L),
            ),
            links,
        )
        // As they were, also what couldn't be read.
        db.use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT songs FROM radio_fetches ORDER BY id").use { rows ->
                    val songs = buildList { while (rows.next()) add(rows.getBytes(1)) }
                    assertEquals(listOf("[\"ytm:b\",\"ytm:gone\"]", "broken"), songs.drop(1).map(::String))
                }
            }
        }
        db.close()
        // Kept as it was, for going back.
        val kept = Database.beforeFile(path)
        DriverManager.getConnection("jdbc:sqlite:$kept").use { c -> c.createStatement().use { s -> s.executeQuery("SELECT MAX(version) FROM schema_version").use { it.next(); assertEquals(15, it.getInt(1)) } } }
        // Opened again it stays a while, and then goes.
        Database.open(DatabaseConfig(path = path)).close()
        assertTrue(kept.isFile)
        kept.setLastModified(System.currentTimeMillis() - 31 * 24 * 3_600_000L)
        Database.open(DatabaseConfig(path = path)).close()
        assertFalse(kept.exists())
    }

    @Test
    fun `an empty graph, and a new database, work`() {
        before()
        for (round in 1..2) {
            val db = Database.open(DatabaseConfig(path = path))
            assertEquals(0, SongGraph(db).full("anna", HistoryRadio.ALL, GraphTuning()).nodes.size)
            db.close()
            assertEquals(round == 1, Database.beforeFile(path).exists())
            folder.listFiles()!!.forEach { it.delete() }
        }
    }
}
