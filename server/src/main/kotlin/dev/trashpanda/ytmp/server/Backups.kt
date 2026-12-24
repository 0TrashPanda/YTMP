package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.protocol.BackupInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The admin page's backup and restore (docs/features/accounts/server-admin.md#backup-and-restore-): a copy of the
 * whole database to download, and an uploaded one that replaces it at the next start. SQLite only.
 */
class Backups(
    private val db: Database,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    val supported: Boolean get() = db.sqlitePath != null

    /** A restore is waiting for the next start. */
    val restorePending: Boolean get() = db.sqlitePath?.let { Database.restoreFile(it).isFile } == true

    /** A copy of the database in a temporary file; the caller deletes it. */
    fun create(): File {
        val file = File.createTempFile("ytmp-backup", ".db")
        db.backupTo(file)
        return file
    }

    /** Where the nightly backups go: `backups/` next to the database (null: PostgreSQL). */
    val folder: File? get() = db.sqlitePath?.let { File(File(it).absoluteFile.parentFile, "backups") }

    /**
     * A backup every night, the last [KEEP] kept (docs/features/accounts/server-admin.md#backup-and-restore-):
     * checked every hour, made once a day from [HOUR] on (before Watchtower's updates at 4:00), or
     * at once when there's none from today. Not when the disk would get too full for the database.
     */
    fun startNightly(scope: CoroutineScope) {
        if (!supported) return
        scope.launch(Dispatchers.IO) {
            delay(START_DELAY_MS)
            while (true) {
                try {
                    nightlyIfDue()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Nightly backup failed: {}", e.toString())
                }
                delay(CHECK_MS)
            }
        }
    }

    /** Makes today's backup if it's time and there's none yet; true when it made one. */
    internal fun nightlyIfDue(): Boolean {
        val dir = folder ?: return false
        val now = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(clock()), zone)
        val today = now.toLocalDate()
        val name = "ytmp-$today.db"
        val have = kept()
        if (have.any { it.name == name }) return false
        // The first one at once; after that at night.
        if (have.isNotEmpty() && now.hour < HOUR) return false
        dir.mkdirs()
        val size = File(db.sqlitePath!!).length()
        val free = dir.usableSpace
        if (free < size * 2 + MIN_FREE_BYTES) {
            log.warn("Nightly backup skipped: {} MB free, the database is {} MB", free / 1_000_000, size / 1_000_000)
            return false
        }
        val part = File(dir, "$name.part")
        db.backupTo(part)
        if (!part.renameTo(File(dir, name))) {
            part.delete()
            error("Couldn't name the backup $name")
        }
        // The newest KEEP go by name (the date sorts); older ones go.
        val all = kept()
        all.dropLast(KEEP).forEach { it.delete() }
        log.info("Nightly backup: {} ({} MB, {} kept)", name, File(dir, name).length() / 1_000_000, minOf(all.size, KEEP))
        return true
    }

    /** The nightly backups there are, oldest first. */
    internal fun kept(): List<File> =
        folder?.listFiles { f -> f.isFile && NAME.matches(f.name) }?.sortedBy { it.name }.orEmpty()

    /** Checks the uploaded backup in [input] and keeps it for the next start. */
    fun stage(input: InputStream): BackupInfo {
        val path = db.sqlitePath ?: throw IllegalStateException("Restoring from here is for SQLite")
        val upload = File.createTempFile("ytmp-restore", ".db", File(path).absoluteFile.parentFile)
        try {
            upload.outputStream().use { out -> input.copyTo(out) }
            val info = Database.stageRestore(path, upload)
            return BackupInfo(info.accounts, info.rooms)
        } finally {
            upload.delete()
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(Backups::class.java)
        /** A week of nights: a problem noticed days later still has a backup from before it. */
        const val KEEP = 7
        const val HOUR = 3
        const val CHECK_MS = 3_600_000L
        /** Not right at the start: the server's first minutes are for getting the rooms going. */
        const val START_DELAY_MS = 600_000L
        const val MIN_FREE_BYTES = 500_000_000L
        val NAME = Regex("ytmp-\\d{4}-\\d{2}-\\d{2}\\.db")
    }
}
