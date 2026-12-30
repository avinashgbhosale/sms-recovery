package io.github.avinashgbhosale.smsrecovery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import io.github.avinashgbhosale.smsrecovery.core.Column
import io.github.avinashgbhosale.smsrecovery.core.LiveSms
import io.github.avinashgbhosale.smsrecovery.core.RawSegment
import io.github.avinashgbhosale.smsrecovery.core.RecoveredMessage
import io.github.avinashgbhosale.smsrecovery.core.Recovery
import io.github.avinashgbhosale.smsrecovery.core.Schemas
import java.io.File

/** [liveSmsSeen] is false when no file held current messages, so live ones could not be filtered out. */
class ScanResult(val messages: List<RecoveredMessage>, val bytesScanned: Long, val liveSmsSeen: Boolean)

class NoRootException : Exception()
class NoDatabaseException : Exception()

class Scanner(private val context: Context, private val onProgress: (String) -> Unit) {

    private val workDir = File(context.cacheDir, "scan")

    fun scanWithRoot(): ScanResult {
        val root = RootShell.open(DATABASE_DIRS.last()) ?: throw NoRootException()
        reset()
        val sets = ArrayList<File>()
        // The receive log lives in device-encrypted storage, the messages in credential-encrypted.
        DATABASE_DIRS.forEachIndexed { i, dir ->
            val target = File(workDir, "db$i").apply { mkdirs() }
            val main = File(target, DB_NAME)
            if (root.copy("$dir/$DB_NAME", main)) {
                for (suffix in COMPANIONS) root.copy("$dir/$DB_NAME$suffix", File(target, DB_NAME + suffix))
                sets.add(main)
            }
        }
        if (sets.isEmpty()) throw NoDatabaseException()
        return try {
            // With both copies read, an empty message table just means an empty inbox.
            scan(sets).let { ScanResult(it.messages, it.bytesScanned, it.liveSmsSeen || sets.size == DATABASE_DIRS.size) }
        } finally {
            reset()
        }
    }

    fun scanFiles(uris: List<Uri>): ScanResult {
        reset()
        val target = File(workDir, "picked").apply { mkdirs() }
        val files = uris.mapIndexed { i, uri ->
            File(target, "file$i").also { f ->
                context.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        }
        return try {
            scan(files)
        } finally {
            reset()
        }
    }

    private fun reset() {
        workDir.deleteRecursively()
        workDir.mkdirs()
    }

    /** [mains] are database files; companions sit next to them with the usual suffixes. */
    private fun scan(mains: List<File>): ScanResult {
        val recovery = Recovery()
        var bytes = 0L
        // Read the schemas first so every file is carved with the widest known layout, but carve
        // before querying: opening a database can checkpoint and rewrite its WAL.
        val smsColumns = mains.firstNotNullOfOrNull { columns(it, "sms") }
        val rawColumns = mains.firstNotNullOfOrNull { columns(it, "raw") }
        val profiles = listOf(Schemas.sms(smsColumns), Schemas.raw(rawColumns))
        for (main in mains) {
            val all = listOf(main) + COMPANIONS.map { File(main.path + it) }.filter { it.length() > 0 }
            for (f in all) {
                onProgress(f.name)
                f.inputStream().use { recovery.carve(it, profiles) }
                bytes += f.length()
            }
        }
        var live = 0
        for (main in mains) live += query(main, recovery)
        return ScanResult(recovery.result(), bytes, live > 0)
    }

    private fun open(file: File): SQLiteDatabase? = try {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    } catch (e: SQLiteException) {
        null
    }

    private fun columns(file: File, table: String): List<Column>? {
        // Work on a throwaway copy so the original bytes stay untouched for carving.
        val copy = File(file.parentFile, "schema.tmp")
        return try {
            file.copyTo(copy, overwrite = true)
            open(copy)?.use { db ->
                db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                    val out = ArrayList<Column>()
                    while (c.moveToNext()) out.add(Column(c.getString(1), c.getString(2).uppercase().contains("TEXT")))
                    out.takeIf { it.isNotEmpty() }
                }
            }
        } catch (e: SQLiteException) {
            null
        } finally {
            copy.delete()
            File(copy.path + "-journal").delete()
        }
    }

    /** Returns the number of current messages found in [file]. */
    private fun query(file: File, recovery: Recovery): Int {
        val db = open(file) ?: return 0
        var live = 0
        db.use {
            try {
                db.rawQuery("SELECT address, body FROM sms", null).use { c ->
                    val rows = ArrayList<LiveSms>()
                    while (c.moveToNext()) rows.add(LiveSms(c.getString(0), c.getString(1)))
                    recovery.addLiveSms(rows)
                    live = rows.size
                }
            } catch (e: SQLiteException) {
                // Table missing or unreadable in this file; carving already covered it.
            }
            try {
                db.rawQuery(
                    "SELECT COALESCE(display_originating_addr, address), date, message_body, reference_number, count, sequence " +
                        "FROM raw WHERE message_body IS NOT NULL AND message_body != ''",
                    null,
                ).use { c ->
                    val rows = ArrayList<RawSegment>()
                    while (c.moveToNext()) {
                        rows.add(
                            RawSegment(
                                c.getString(0) ?: "", c.getLong(1), c.getString(2),
                                if (c.isNull(3)) null else c.getLong(3), c.getInt(4), c.getInt(5),
                            )
                        )
                    }
                    recovery.addRawRows(rows)
                }
            } catch (e: SQLiteException) {
                // Older Android versions have no message_body column in the receive log.
            }
        }
        return live
    }

    companion object {
        private const val DB_NAME = "mmssms.db"
        private val COMPANIONS = listOf("-wal", "-journal")
        @Suppress("SdCardPath")
        private val DATABASE_DIRS = listOf(
            "/data/user_de/0/com.android.providers.telephony/databases",
            "/data/data/com.android.providers.telephony/databases",
        )
    }
}
