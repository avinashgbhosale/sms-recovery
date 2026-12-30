package io.github.avinashgbhosale.smsrecovery.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

class RecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = 1_798_700_000_000L
    private val t0 = 1_798_600_000_000L

    private val smsDdl = "CREATE TABLE sms (_id INTEGER PRIMARY KEY,thread_id INTEGER,address TEXT,person INTEGER," +
        "date INTEGER,date_sent INTEGER DEFAULT 0,protocol INTEGER,read INTEGER DEFAULT 0,status INTEGER DEFAULT -1," +
        "type INTEGER,reply_path_present INTEGER,subject TEXT,body TEXT,service_center TEXT,locked INTEGER DEFAULT 0," +
        "sub_id INTEGER DEFAULT -1, error_code INTEGER DEFAULT -1, creator TEXT,seen INTEGER DEFAULT 0)"
    private val rawDdl = "CREATE TABLE raw (_id INTEGER PRIMARY KEY,date INTEGER,reference_number INTEGER,count INTEGER," +
        "sequence INTEGER,destination_port INTEGER,address TEXT,sub_id INTEGER DEFAULT -1, pdu TEXT," +
        "deleted INTEGER DEFAULT 0,message_body TEXT,display_originating_addr TEXT)"

    private fun open(file: File, secureDelete: Boolean = false, wal: Boolean = false): Connection {
        val c = DriverManager.getConnection("jdbc:sqlite:${file.path}")
        c.createStatement().use {
            it.execute("PRAGMA secure_delete=${if (secureDelete) "ON" else "OFF"}")
            if (wal) {
                it.execute("PRAGMA journal_mode=WAL")
                it.execute("PRAGMA wal_autocheckpoint=0")
            }
        }
        return c
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.insertSms(n: Int, body: String = "Message body number $n", type: Int = 1) {
        prepareStatement(
            "INSERT INTO sms(thread_id,address,date,date_sent,protocol,read,type,reply_path_present,body,service_center,creator,seen) " +
                "VALUES(?,?,?,?,0,1,?,0,?,'+919800000000','com.android.messaging',1)"
        ).use {
            it.setInt(1, n % 5 + 1); it.setString(2, "+9198765%05d".format(n)); it.setLong(3, t0 + n * 1000L)
            it.setLong(4, t0 + n * 1000L - 2000); it.setInt(5, type); it.setString(6, body)
            it.executeUpdate()
        }
    }

    private fun Connection.liveSms(): List<LiveSms> = createStatement().use { st ->
        st.executeQuery("SELECT address, body FROM sms").use { rs ->
            generateSequence { if (rs.next()) LiveSms(rs.getString(1), rs.getString(2)) else null }.toList()
        }
    }

    private fun carve(vararg files: File, live: List<LiveSms> = emptyList(), raw: List<RawSegment> = emptyList()): List<RecoveredMessage> {
        val r = Recovery(now)
        for (f in files) f.inputStream().use { r.carve(it, listOf(Schemas.sms(null), Schemas.raw(null))) }
        r.addLiveSms(live)
        r.addRawRows(raw)
        return r.result()
    }

    @Test
    fun recoversRowsDeletedFromTheMiddleOfAPage() {
        val db = tmp.newFile("a.db")
        val live = open(db).use { c ->
            c.exec(smsDdl)
            for (n in 1..40) c.insertSms(n, type = if (n % 2 == 0) 2 else 1)
            c.exec("DELETE FROM sms WHERE _id IN (3, 17, 18, 31)")
            c.liveSms()
        }
        val found = carve(db, live = live)
        // A freed cell loses its first four bytes; adjacent freed cells merge and lose more.
        val bodies = found.map { it.body }.toSet()
        assertTrue(bodies.toString(), bodies.containsAll(listOf("Message body number 3", "Message body number 31")))
        assertTrue(bodies.all { it.removePrefix("Message body number ").toInt() in listOf(3, 17, 18, 31) })
        val m3 = found.first { it.body == "Message body number 3" }
        assertEquals("+919876500003", m3.address)
        assertEquals(t0 + 3000, m3.date)
        assertEquals(1, m3.box)
        assertEquals(Source.FREE_SPACE, m3.source)
    }

    @Test
    fun recoversEverythingWhenWholePagesAreFreed() {
        val db = tmp.newFile("b.db")
        open(db).use { c ->
            c.exec(smsDdl)
            c.autoCommit = false
            for (n in 1..500) c.insertSms(n, "Long enough text to fill pages quickly, message $n. ".repeat(3))
            c.commit()
            c.exec("DELETE FROM sms")
            c.commit()
        }
        val found = carve(db)
        assertTrue("found ${found.size}", found.size >= 490)
        assertTrue(found.zipWithNext().all { (a, b) -> a.date >= b.date })
    }

    @Test
    fun findsNothingDeletedInAnUntouchedDatabase() {
        val db = tmp.newFile("c.db")
        val live = open(db).use { c ->
            c.exec(smsDdl)
            for (n in 1..60) c.insertSms(n)
            c.liveSms()
        }
        assertEquals(emptyList<RecoveredMessage>(), carve(db, live = live))
    }

    @Test
    fun recoversFromTheWalWhenTheDatabaseWipesDeletedRows() {
        val db = tmp.newFile("d.db")
        val wal = File(db.path + "-wal")
        val keep = tmp.newFile("d.wal")
        val c = open(db, secureDelete = true, wal = true)
        c.exec(smsDdl)
        for (n in 1..20) c.insertSms(n)
        c.exec("DELETE FROM sms WHERE _id IN (5, 6)")
        val live = c.liveSms()
        wal.copyTo(keep, overwrite = true) // before close checkpoints it away
        c.close()
        val found = carve(db, keep, live = live)
        assertEquals(setOf("Message body number 5", "Message body number 6"), found.map { it.body }.toSet())
    }

    @Test
    fun secureDeleteWithoutWalLeavesNothing() {
        val db = tmp.newFile("e.db")
        val live = open(db, secureDelete = true).use { c ->
            c.exec(smsDdl)
            for (n in 1..20) c.insertSms(n)
            c.exec("DELETE FROM sms WHERE _id IN (5, 6)")
            c.liveSms()
        }
        assertEquals(emptyList<RecoveredMessage>(), carve(db, live = live))
    }

    @Test
    fun receiveLogGivesBackDeletedMessagesAndJoinsParts() {
        val raw = listOf(
            RawSegment("+911", t0, "still here", null, 1, 1),
            RawSegment("+912", t0 + 1, "gone", null, 1, 1),
            RawSegment("+913", t0 + 3, "second half", 77, 2, 2),
            RawSegment("+913", t0 + 2, "first half, ", 77, 2, 1),
        )
        val found = carve(live = listOf(LiveSms("+911", "still here")), raw = raw)
        assertEquals(listOf("first half, second half", "gone"), found.map { it.body })
        assertTrue(found.all { it.source == Source.RECEIVE_LOG && it.box == 1 })
    }

    @Test
    fun carvesTheReceiveLogTableToo() {
        val db = tmp.newFile("f.db")
        open(db).use { c ->
            c.exec(rawDdl)
            for (n in 1..30) {
                c.exec(
                    "INSERT INTO raw(date,reference_number,count,sequence,destination_port,address,pdu,deleted,message_body,display_originating_addr) " +
                        "VALUES(${t0 + n},NULL,1,1,-1,'+91555$n','0791',1,'raw text $n','+91555$n')"
                )
            }
            c.exec("DELETE FROM raw WHERE _id = 12")
        }
        val found = carve(db, raw = listOf(RawSegment("+915551", t0 + 1, "raw text 1", null, 1, 1)))
        assertEquals(30, found.size)
        assertEquals(Source.FREE_SPACE, found.first { it.body == "raw text 12" && it.address == "+9155512" }.source)
        assertEquals(Source.RECEIVE_LOG, found.first { it.body == "raw text 1" }.source)
    }

    @Test
    fun ignoresRandomBytes() {
        val f = tmp.newFile("g.bin")
        f.writeBytes(java.util.Random(42).let { r -> ByteArray(4 shl 20).also(r::nextBytes) })
        assertEquals(emptyList<RecoveredMessage>(), carve(f))
    }
}
