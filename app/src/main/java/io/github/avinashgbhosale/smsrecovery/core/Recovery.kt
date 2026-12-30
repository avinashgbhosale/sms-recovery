package io.github.avinashgbhosale.smsrecovery.core

import java.io.InputStream

enum class Source { RECEIVE_LOG, FREE_SPACE }

data class RecoveredMessage(
    val address: String,
    val date: Long,
    val body: String,
    /** Telephony box: 1 inbox, 2 sent, ... 0 when unknown. */
    val box: Int,
    val source: Source,
)

/** One segment of an incoming SMS as the telephony `raw` table records it. */
data class RawSegment(
    val address: String,
    val date: Long,
    val body: String,
    val reference: Long?,
    val count: Int,
    val sequence: Int,
)

data class LiveSms(val address: String?, val body: String?)

object Schemas {
    private fun cols(spec: String) = spec.split(',').map {
        val (n, t) = it.trim().split(' ')
        Column(n, t == "T")
    }

    /** AOSP layouts, used when the schema cannot be read from the file. */
    val SMS_DEFAULT = cols(
        "_id I,thread_id I,address T,person I,date I,date_sent I,protocol I,read I,status I,type I," +
            "reply_path_present I,subject T,body T,service_center T,locked I,sub_id I,error_code I,creator T,seen I"
    )
    val RAW_DEFAULT = cols(
        "_id I,date I,reference_number I,count I,sequence I,destination_port I,address T,sub_id I,pdu T," +
            "deleted I,message_body T,display_originating_addr T"
    )

    fun sms(columns: List<Column>?) =
        TableProfile("sms", columns ?: SMS_DEFAULT, "date", "body", listOf("address"))

    fun raw(columns: List<Column>?) =
        TableProfile("raw", columns ?: RAW_DEFAULT, "date", "message_body", listOf("display_originating_addr", "address"))
}

/** Collects everything found across the scanned files and works out which messages are deleted. */
class Recovery(private val nowMillis: Long = System.currentTimeMillis()) {

    private val live = HashSet<String>()
    private val carvedSms = LinkedHashMap<String, RecoveredMessage>()
    private val segments = LinkedHashMap<String, Pair<RawSegment, Source>>()

    private fun key(address: String?, body: String?) = "${address.orEmpty()}\u0000${body.orEmpty()}"

    fun addLiveSms(rows: Iterable<LiveSms>) = rows.forEach { live.add(key(it.address, it.body)) }

    fun addRawRows(rows: Iterable<RawSegment>) = rows.forEach { addSegment(it, Source.RECEIVE_LOG) }

    private fun addSegment(s: RawSegment, source: Source) {
        val k = "${s.address}\u0000${s.date}\u0000${s.reference}\u0000${s.sequence}\u0000${s.body}"
        // A row that is still in the receive log is also found by carving; the log wins.
        if (source == Source.RECEIVE_LOG || k !in segments) segments[k] = s to source
    }

    /** Carves one file (database, -wal or -journal) for rows of the given tables. */
    fun carve(input: InputStream, profiles: List<TableProfile>) {
        val usable = profiles.filter { it.usable }
        if (usable.isEmpty()) return
        val carvers = usable.map { Carver(it, nowMillis) }
        val buf = ByteArray(CHUNK + OVERLAP)
        var filled = 0
        while (true) {
            val n = input.read(buf, filled, buf.size - filled)
            if (n > 0) filled += n
            if (n < 0 || filled == buf.size) {
                for (c in carvers) c.scan(buf, filled, ::accept)
                if (n < 0) break
                // Keep a tail so rows straddling the chunk boundary are seen whole next time.
                System.arraycopy(buf, filled - OVERLAP, buf, 0, OVERLAP)
                filled = OVERLAP
            }
        }
    }

    private fun accept(row: CarvedRow) {
        if (row.table == "raw") {
            val address = row.text("display_originating_addr") ?: row.text("address") ?: ""
            addSegment(
                RawSegment(
                    address, row.long("date") ?: 0, row.text("message_body") ?: "",
                    row.long("reference_number"), (row.long("count") ?: 1).toInt(), (row.long("sequence") ?: 1).toInt(),
                ),
                Source.FREE_SPACE,
            )
        } else {
            val m = RecoveredMessage(
                row.text("address") ?: "", row.long("date") ?: 0, row.text("body") ?: "",
                (row.long("type") ?: 0).toInt(), Source.FREE_SPACE,
            )
            carvedSms.putIfAbsent("${m.address}\u0000${m.date}\u0000${m.body}", m)
        }
    }

    /** Deleted messages, newest first. Anything still present in the SMS table is left out. */
    fun result(): List<RecoveredMessage> {
        val out = LinkedHashMap<String, RecoveredMessage>()
        for (m in carvedSms.values) {
            if (key(m.address, m.body) !in live) out.putIfAbsent(key(m.address, m.body) + m.date / MINUTE, m)
        }
        val seen = out.values.mapTo(HashSet()) { key(it.address, it.body) }
        for (m in joinSegments()) {
            val k = key(m.address, m.body)
            // The receive log keeps the sender's timestamp, so the same message carved from the
            // SMS table cannot be matched on date; address and text are enough.
            if (k !in live && k !in seen) out.putIfAbsent(k + m.date, m)
        }
        return out.values.sortedByDescending { it.date }
    }

    private fun joinSegments(): List<RecoveredMessage> {
        val singles = ArrayList<RecoveredMessage>()
        val groups = LinkedHashMap<String, MutableList<Pair<RawSegment, Source>>>()
        for (entry in segments.values) {
            val s = entry.first
            if (s.count <= 1 || s.reference == null) {
                singles.add(RecoveredMessage(s.address, s.date, s.body, INBOX, entry.second))
            } else {
                groups.getOrPut("${s.address}\u0000${s.reference}\u0000${s.count}") { ArrayList() }.add(entry)
            }
        }
        for (parts in groups.values) {
            val bySeq = parts.sortedBy { it.first.sequence }.distinctBy { it.first.sequence }
            val first = bySeq.first().first
            val source = if (bySeq.all { it.second == Source.RECEIVE_LOG }) Source.RECEIVE_LOG else Source.FREE_SPACE
            singles.add(RecoveredMessage(first.address, first.date, bySeq.joinToString("") { it.first.body }, INBOX, source))
        }
        return singles
    }

    companion object {
        const val INBOX = 1
        private const val CHUNK = 8 shl 20
        private const val OVERLAP = 256 shl 10
        private const val MINUTE = 60_000L
    }
}
