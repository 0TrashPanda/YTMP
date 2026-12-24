package dev.trashpanda.ytmp.server

import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupsTest {
    private val dbFile = Files.createTempDirectory("ytmp").resolve("ytmp.db").toString()
    private val db = Database.open(DatabaseConfig(path = dbFile))
    private var now = at(2026, 12, 1, 15)
    private val backups = Backups(db, clock = { now }, zone = ZoneOffset.UTC)

    private fun at(year: Int, month: Int, day: Int, hour: Int) = LocalDateTime.of(year, month, day, hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    @AfterTest
    fun close() = db.close()

    @Test
    fun `the first backup comes at once, then one a night, the last 7 kept`() {
        Accounts(db).create("ann", "password123", "Ann", admin = true)
        assertTrue(backups.nightlyIfDue())
        // Not twice a day.
        assertFalse(backups.nightlyIfDue())
        for (day in 2..10) {
            now = at(2026, 12, day, 1)
            assertFalse(backups.nightlyIfDue(), "not before 3 at night")
            now = at(2026, 12, day, 3)
            assertTrue(backups.nightlyIfDue())
        }
        val kept = backups.kept().map { it.name }
        assertEquals((4..10).map { "ytmp-2026-12-${it.toString().padStart(2, '0')}.db" }, kept)
        // Each is a whole database, with the account in it.
        DriverManager.getConnection("jdbc:sqlite:${backups.kept().last().absolutePath}").use { c ->
            c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM accounts").use { it.next(); assertEquals(1, it.getInt(1)) } }
        }
    }
}
