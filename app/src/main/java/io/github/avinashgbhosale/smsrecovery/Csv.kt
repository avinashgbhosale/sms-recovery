package io.github.avinashgbhosale.smsrecovery

import io.github.avinashgbhosale.smsrecovery.core.RecoveredMessage
import io.github.avinashgbhosale.smsrecovery.core.Source
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Csv {
    fun render(messages: List<RecoveredMessage>): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("date,sender,direction,found_in,text\r\n")
        for (m in messages) {
            val direction = when (m.box) {
                1 -> "received"
                2 -> "sent"
                else -> ""
            }
            val source = if (m.source == Source.RECEIVE_LOG) "receive log" else "free space"
            sb.append(listOf(format.format(Date(m.date)), m.address, direction, source, m.body).joinToString(",", transform = ::cell))
            sb.append("\r\n")
        }
        return sb.toString()
    }

    private fun cell(value: String): String {
        // A leading =, +, - or @ would be run as a formula by spreadsheet apps.
        val safe = if (value.isNotEmpty() && value[0] in "=+-@\t\r") "'$value" else value
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
}
