package io.github.avinashgbhosale.smsrecovery.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

data class Column(val name: String, val isText: Boolean)

/** What the carver needs to know about a table to recognise its rows in raw bytes. */
class TableProfile(
    val table: String,
    val columns: List<Column>,
    val dateColumn: String,
    val bodyColumn: String,
    addressColumns: List<String>,
) {
    val dateIndex = columns.indexOfFirst { it.name == dateColumn }
    val bodyIndex = columns.indexOfFirst { it.name == bodyColumn }
    val addressIndexes = addressColumns.map { n -> columns.indexOfFirst { it.name == n } }.filter { it >= 0 }
    val typeIndex = if (table == "sms") columns.indexOfFirst { it.name == "type" } else -1

    /** Rows written before later columns were added are shorter, but always reach these. */
    val minColumns = (addressIndexes + dateIndex + bodyIndex).max() + 1
    val usable get() = dateIndex > 0 && bodyIndex > 0 && addressIndexes.isNotEmpty()
}

class CarvedRow(val table: String, val values: Map<String, Any?>) {
    fun text(name: String) = values[name] as? String
    fun long(name: String) = values[name] as? Long
}

/**
 * Finds SQLite table rows in a byte buffer without relying on page structure, so it works on
 * free pages, freed cells, WAL frames and rollback journals alike. Live rows are found too.
 */
class Carver(private val profile: TableProfile, private val nowMillis: Long = System.currentTimeMillis()) {

    private val cols = profile.columns
    private val types = LongArray(cols.size)

    fun scan(buf: ByteArray, length: Int = buf.size, onRow: (CarvedRow) -> Unit) {
        var i = 0
        val last = length - profile.minColumns
        while (i < last) {
            var end = tryFull(buf, length, i, onRow)
            if (end < 0) end = tryHeaderless(buf, length, i, 0, onRow)
            if (end < 0) end = tryHeaderless(buf, length, i, 1, onRow)
            i = if (end > 0) end else i + 1
        }
    }

    /** A record whose header is intact: header size, then one serial type per column. */
    private fun tryFull(buf: ByteArray, length: Int, at: Int, onRow: (CarvedRow) -> Unit): Int {
        val b0 = buf[at].toInt() and 0xff
        val headerSize: Int
        var p: Int
        if (b0 < 0x80) {
            headerSize = b0; p = at + 1
        } else {
            if (at + 1 >= length) return -1
            val b1 = buf[at + 1].toInt() and 0xff
            if (b1 >= 0x80) return -1
            headerSize = ((b0 and 0x7f) shl 7) or b1; p = at + 2
        }
        if (headerSize <= profile.minColumns || at + headerSize > length) return -1
        if (buf[p].toInt() != 0) return -1 // rowid alias column is always stored as NULL
        val headerEnd = at + headerSize
        var n = 0
        while (p < headerEnd) {
            if (n == cols.size) return -1
            val r = readVarint(buf, p, headerEnd)
            if (r < 0) return -1
            types[n++] = varintValue
            p = r
        }
        if (p != headerEnd || n < profile.minColumns) return -1
        return decode(buf, length, headerEnd, n, onRow)
    }

    /**
     * A freed cell has its first four bytes overwritten, which can take the header size and the
     * first column's serial type with it. The serial types from [firstCol] on are still enough to
     * recognise a full-width row.
     */
    private fun tryHeaderless(buf: ByteArray, length: Int, at: Int, firstCol: Int, onRow: (CarvedRow) -> Unit): Int {
        if (firstCol == 0 && buf[at].toInt() != 0) return -1
        types[0] = 0
        var p = at
        for (n in firstCol until cols.size) {
            val r = readVarint(buf, p, length)
            if (r < 0) return -1
            types[n] = varintValue
            if (!typeAllowed(n, varintValue)) return -1
            p = r
        }
        return decode(buf, length, p, cols.size, onRow)
    }

    private fun typeAllowed(col: Int, t: Long): Boolean {
        if (col == 0) return t == 0L
        if (col == profile.dateIndex) return t == 5L || t == 6L
        if (t == 0L) return true
        if (cols[col].isText) {
            if (t < 13 || t % 2 == 0L) return false
            val size = (t - 13) / 2
            return size <= when (col) {
                profile.bodyIndex -> MAX_BODY
                in profile.addressIndexes -> MAX_ADDRESS
                else -> MAX_TEXT
            }
        }
        return t in 1..6 || t == 8L || t == 9L
    }

    private fun decode(buf: ByteArray, length: Int, bodyStart: Int, n: Int, onRow: (CarvedRow) -> Unit): Int {
        for (c in 0 until n) if (!typeAllowed(c, types[c])) return -1
        var p = bodyStart
        val values = HashMap<String, Any?>(n * 2)
        for (c in 0 until n) {
            val t = types[c]
            val size = serialSize(t)
            if (p + size > length) return -1
            val v: Any? = when {
                t == 0L -> null
                t == 8L -> 0L
                t == 9L -> 1L
                t <= 6L -> readInt(buf, p, size)
                else -> decodeText(buf, p, size) ?: return -1
            }
            values[cols[c].name] = v
            p += size
        }
        val date = values[profile.dateColumn] as? Long ?: return -1
        if (date < MIN_DATE || date > nowMillis + DAY) return -1
        val body = values[profile.bodyColumn] as? String
        val address = profile.addressIndexes.firstNotNullOfOrNull { values[cols[it].name] as? String }
        if (body.isNullOrEmpty() && address.isNullOrEmpty()) return -1
        if (address != null && address.any { it < ' ' }) return -1
        if (profile.typeIndex in 0 until n) {
            val box = values["type"] as? Long
            if (box != null && box !in 0..6) return -1
        }
        onRow(CarvedRow(profile.table, values))
        return p
    }

    private var varintValue = 0L

    /** Returns the offset after the varint, or -1; the value is left in [varintValue]. */
    private fun readVarint(buf: ByteArray, at: Int, limit: Int): Int {
        var v = 0L
        var p = at
        // Serial types here never need more than three bytes.
        while (p < limit && p - at < 3) {
            val b = buf[p++].toInt() and 0xff
            v = (v shl 7) or (b and 0x7f).toLong()
            if (b < 0x80) {
                varintValue = v
                return p
            }
        }
        return -1
    }

    private fun serialSize(t: Long): Int = when (t) {
        0L, 8L, 9L -> 0
        1L -> 1
        2L -> 2
        3L -> 3
        4L -> 4
        5L -> 6
        6L, 7L -> 8
        else -> ((t - 12) / 2).toInt()
    }

    private fun readInt(buf: ByteArray, at: Int, size: Int): Long {
        var v = buf[at].toLong() // sign-extends
        for (k in 1 until size) v = (v shl 8) or (buf[at + k].toLong() and 0xff)
        return v
    }

    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    private fun decodeText(buf: ByteArray, at: Int, size: Int): String? = try {
        val s = decoder.decode(ByteBuffer.wrap(buf, at, size)).toString()
        if (s.indexOf('\u0000') >= 0) null else s
    } catch (e: CharacterCodingException) {
        null
    }

    companion object {
        private const val MAX_BODY = 16_000L
        private const val MAX_ADDRESS = 256L
        private const val MAX_TEXT = 4_096L
        private const val MIN_DATE = 946_684_800_000L // 2000-01-01
        private const val DAY = 86_400_000L
    }
}
