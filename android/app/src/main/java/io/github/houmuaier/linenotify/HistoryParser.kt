package io.github.houmuaier.linenotify

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** One line of a chat history: a message, or a system line such as "X left" (no sender). */
data class HistoryLine(val minute: Long, val sender: String, val body: String, val system: Boolean)

/**
 * A chat history as LINE writes it with "トーク履歴を送信". [chatName] is the
 * name in the header; [direct] is true for a one-to-one chat ("…とのトーク履歴").
 */
data class ChatHistory(val chatName: String, val direct: Boolean, val savedAt: Long?, val lines: List<HistoryLine>) {
    /** Everyone who wrote in it, the most frequent first. */
    val senders: List<String>
        get() = lines.filter { !it.system && it.sender.isNotEmpty() }
            .groupingBy { it.sender }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key }
}

/** An entry ready to upload. */
data class HistoryEntry(val key: String, val minute: Long, val sender: String, val fromMe: Boolean, val system: Boolean, val body: String)

/**
 * Reads LINE's chat-history text file. The format is not documented and has
 * varied between versions; this accepts the forms seen so far:
 *
 * ```
 * [LINE] 田中とのトーク履歴
 * 保存日時：2026/11/22 10:00
 *
 * 2026/11/20(金)
 * 10:15	田中	こんにちは
 * 10:16	山田	"二行の
 * メッセージ"
 * 10:20		田中が退出しました。
 * ```
 *
 * Times are local to the phone that saved it, to the minute.
 */
object HistoryParser {
    private val HEADER_DIRECT = Regex("""^\[LINE]\s*(.+?)とのトーク履歴\s*$""")
    private val HEADER_GROUP = Regex("""^\[LINE]\s*(.+?)のトーク履歴\s*$""")
    private val HEADER_EN = Regex("""^\[LINE]\s*Chat history (with|in) (.+?)\s*$""", RegexOption.IGNORE_CASE)
    private val HEADER_ANY = Regex("""^\[LINE]\s*(.+?)\s*$""")
    private val SAVED = Regex("""^(保存日時|Saved on)\s*[:：]\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val DATE_TIME = Regex("""(\d{4})[/.\-](\d{1,2})[/.\-](\d{1,2})\D+?(\d{1,2}):(\d{2})""")
    private val DATE = Regex("""^(\d{4})[/.\-](\d{1,2})[/.\-](\d{1,2})(?!\d)[^\t]{0,20}$""")
    private val DATE_EN = Regex("""^[A-Za-z]{3},\s*(\d{1,2})/(\d{1,2})/(\d{4})\s*$""")
    private val MESSAGE = Regex("""^(午前|午後|AM|PM)?\s?(\d{1,2}):(\d{2})(?:\s?(AM|PM))?\t(.*)$""", RegexOption.IGNORE_CASE)

    /** Null when the text is not a LINE chat history. */
    fun parse(text: String, zone: ZoneId): ChatHistory? {
        val rows = text.removePrefix("﻿").split(Regex("\r\n|\n|\r"))
        val headerIndex = rows.indexOfFirst { it.isNotBlank() }
        if (headerIndex < 0) return null
        val header = rows[headerIndex].trim()
        val (name, direct) = HEADER_DIRECT.find(header)?.let { it.groupValues[1] to true }
            ?: HEADER_EN.find(header)?.let { it.groupValues[2] to it.groupValues[1].equals("with", ignoreCase = true) }
            ?: HEADER_GROUP.find(header)?.let { it.groupValues[1] to false }
            ?: HEADER_ANY.find(header)?.let { it.groupValues[1] to false }
            ?: return null

        var savedAt: Long? = null
        var date: LocalDate? = null
        val lines = ArrayList<HistoryLine>()
        var i = headerIndex + 1
        while (i < rows.size) {
            val row = rows[i]
            i++
            if (row.isBlank()) continue
            if (date == null && savedAt == null) {
                SAVED.find(row.trim())?.let { m ->
                    savedAt = DATE_TIME.find(m.groupValues[2])?.let { dt ->
                        val (y, mo, d, h, mi) = dt.destructured
                        toMillis(LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt()), zone)
                    }
                }
                if (savedAt != null) continue
            }
            val newDate = dateOf(row.trim())
            if (newDate != null) {
                date = newDate
                continue
            }
            val m = MESSAGE.find(row)
            val day = date
            if (m == null || day == null) {
                // A line of a multi-line message that LINE did not quote.
                if (lines.isNotEmpty() && day != null) {
                    val last = lines.removeAt(lines.lastIndex)
                    lines += last.copy(body = last.body + "\n" + row)
                }
                continue
            }
            var hour = m.groupValues[2].toInt()
            val minute = m.groupValues[3].toInt()
            val half = (m.groupValues[1].ifEmpty { m.groupValues[4] }).uppercase()
            if ((half == "午後" || half == "PM") && hour < 12) hour += 12
            if ((half == "午前" || half == "AM") && hour == 12) hour = 0
            if (hour > 23 || minute > 59) continue
            val at = toMillis(day.atTime(hour, minute), zone)

            // "time<TAB>sender<TAB>text"; a system line has no sender ("time<TAB>text" or "time<TAB><TAB>text").
            val parts = m.groupValues[5].split('\t', limit = 2)
            val sender = if (parts.size == 2) parts[0].trim() else ""
            val system = sender.isEmpty()
            var body = if (parts.size == 2) parts[1] else parts[0]

            // A multi-line message is written in double quotes, with inner quotes doubled.
            if (body.startsWith("\"") && !closesQuote(body.substring(1))) {
                // Stops at the next message line, so an unmatched quote cannot swallow the rest of the file.
                val end = (i until rows.size).firstOrNull { j -> closesQuote(rows[j]) || MESSAGE.containsMatchIn(rows[j]) }
                if (end != null && closesQuote(rows[end]) && !MESSAGE.containsMatchIn(rows[end])) {
                    val whole = (listOf(body) + rows.subList(i, end + 1)).joinToString("\n")
                    body = whole.substring(1, whole.length - 1).replace("\"\"", "\"")
                    i = end + 1
                }
            }
            if (body.isEmpty()) continue
            lines += HistoryLine(at, sender, body, system)
        }
        if (lines.isEmpty()) return null
        return ChatHistory(name.trim(), direct, savedAt, lines)
    }

    /** True when the text ends with an odd number of quotes, that is, with a closing quote. */
    private fun closesQuote(text: String): Boolean {
        val trimmed = text.trimEnd()
        val trailing = trimmed.length - trimmed.trimEnd('"').length
        return trailing % 2 == 1
    }

    private fun dateOf(row: String): LocalDate? {
        DATE.find(row)?.let { m ->
            val (y, mo, d) = m.destructured
            return runCatching { LocalDate.of(y.toInt(), mo.toInt(), d.toInt()) }.getOrNull()
        }
        DATE_EN.find(row)?.let { m ->
            val (mo, d, y) = m.destructured
            return runCatching { LocalDate.of(y.toInt(), mo.toInt(), d.toInt()) }.getOrNull()
        }
        return null
    }

    private fun toMillis(time: LocalDateTime, zone: ZoneId): Long {
        val ms = time.atZone(zone).toInstant().toEpochMilli()
        return ms - Math.floorMod(ms, 60_000L)
    }

    /**
     * The name the user goes by in this history: the remembered one if it
     * appears, else, in a one-to-one chat, the only writer who is not the other person.
     */
    fun guessSelf(history: ChatHistory, remembered: String?): String? {
        val senders = history.senders
        if (remembered != null && remembered in senders) return remembered
        if (history.direct) senders.filter { it != history.chatName }.singleOrNull()?.let { return it }
        return null
    }

    /**
     * Turns the lines into entries with keys that stay the same when the same
     * history is imported again: two identical lines in one minute are told
     * apart by their order.
     */
    fun entries(history: ChatHistory, chatKey: String, selfName: String?): List<HistoryEntry> {
        val seen = HashMap<String, Int>()
        return history.lines.map { line ->
            val identity = "$chatKey\u0000${line.minute}\u0000${line.sender}\u0000${line.body}"
            val occurrence = seen.merge(identity, 1, Int::plus)!! - 1
            HistoryEntry(
                key = "export:" + sha256Hex("$identity\u0000$occurrence"),
                minute = line.minute,
                sender = line.sender,
                fromMe = !line.system && selfName != null && line.sender == selfName,
                system = line.system,
                body = line.body,
            )
        }
    }
}
