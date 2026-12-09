package io.github.houmuaier.linenotify

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * A view of LINE's chat screen, reduced to what reading messages needs. Built
 * from the accessibility tree of the message list only; the input box is
 * never part of it.
 */
data class UiNode(
    val id: String?,
    val text: String?,
    val children: List<UiNode> = emptyList(),
) {
    fun find(id: String): UiNode? = if (this.id == id) this else children.firstNotNullOfOrNull { it.find(id) }

    fun count(id: String): Int = (if (this.id == id) 1 else 0) + children.sumOf { it.count(id) }

    fun any(predicate: (String) -> Boolean): Boolean =
        (id != null && predicate(id)) || children.any { it.any(predicate) }
}

/** One message row as shown: the time to the minute, no date. [dateMark] is the day divider above it. */
data class ScreenRow(val fromMe: Boolean, val minuteOfDay: Int, val body: String, val dateMark: LocalDate? = null) {
    fun sameMessage(other: ScreenRow) = fromMe == other.fromMe && minuteOfDay == other.minuteOfDay && body == other.body
}

/**
 * What one look at the chat screen showed. [atBottom] is true when the newest
 * message is on screen. [timed] counts the rows that carried a time, read or
 * not: none at all on a full list means LINE's screen changed.
 */
data class ChatSnapshot(
    val chat: String,
    val isGroup: Boolean,
    val rows: List<ScreenRow>,
    val atBottom: Boolean,
    val containers: Int,
    val timed: Int,
)

object ChatScreen {
    const val LIST = "chathistory_message_list"
    const val TITLE = "header_title"
    const val MEMBER_COUNT = "header_title_count"

    private val TIME = Regex("""^(午前|午後|AM|PM)?\s*(\d{1,2}):(\d{2})\s*(AM|PM)?$""", RegexOption.IGNORE_CASE)
    private val JP_DATE = Regex("""^(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日\s*(?:\((.)\))?""")
    private val NUM_DATE = Regex("""^(?:(\d{4})[./])?(\d{1,2})[./](\d{1,2})\s*(?:\((.)\))?""")
    private const val WEEKDAYS = "月火水木金土日"

    /** Reads the rows of a chat screen, or null when [list] is not one. */
    fun parse(title: String?, hasMemberCount: Boolean, list: UiNode?, today: LocalDate): ChatSnapshot? {
        if (title.isNullOrBlank() || list == null) return null
        val rows = ArrayList<ScreenRow>()
        var pendingMark: LocalDate? = null
        var timed = 0
        for (container in list.children) {
            container.find("chat_ui_date_indicator_text")?.text?.let { parseDate(it, today) }?.let { pendingMark = it }
            val time = container.find("chat_ui_row_timestamp")?.text?.let(::parseTime) ?: continue
            timed++
            val mine = container.find("chat_ui_linear_layout_meta_data") != null
            val theirs = container.find("chat_ui_row_layout_metadata") != null
            if (mine == theirs) continue
            // A row not read (a call, an unknown kind) passes its day divider on to the next one: same day.
            val body = bodyOf(container) ?: continue
            rows += ScreenRow(mine, time, body, pendingMark)
            pendingMark = null
        }
        return ChatSnapshot(
            chat = title.trim(),
            isGroup = hasMemberCount,
            rows = rows,
            atBottom = list.find("chat_ui_newest_message_bottom_space") != null,
            containers = list.children.size,
            timed = timed,
        )
    }

    /** The text of a row, or what LINE's history writes for an attachment. Null for anything else. */
    fun bodyOf(row: UiNode): String? {
        val texts = row.count("chat_ui_message_text")
        if (texts > 1) return null // a reply quoting another message: which text is which is not known yet
        if (texts == 1) return row.find("chat_ui_message_text")?.text?.trim()?.takeIf { it.isNotEmpty() }
        if (row.find("chat_ui_row_image_balloon_root") != null || row.find("chathistory_row_msg_grid_image_root") != null) {
            return "[写真]"
        }
        if (row.find("chat_ui_row_video_balloon_root") != null) return "[動画]"
        if (row.find("chat_ui_row_message_layout")?.any { "sticker" in it } == true) return "[スタンプ]"
        return null
    }

    /** "16:12", "午後4:12", "4:12 PM" as minutes since midnight. */
    fun parseTime(text: String): Int? {
        val m = TIME.matchEntire(text.trim()) ?: return null
        var hour = m.groupValues[2].toInt()
        val minute = m.groupValues[3].toInt()
        val half = (m.groupValues[1].ifEmpty { m.groupValues[4] }).uppercase()
        if (half == "午後" || half == "PM") { if (hour < 12) hour += 12 } else if ((half == "午前" || half == "AM") && hour == 12) hour = 0
        if (hour > 23 || minute > 59) return null
        return hour * 60 + minute
    }

    /** A day divider. Without a year, the latest such date not after [today] whose weekday fits. */
    fun parseDate(text: String, today: LocalDate): LocalDate? {
        val t = text.trim()
        when (t) {
            "今日", "Today" -> return today
            "昨日", "Yesterday" -> return today.minusDays(1)
        }
        val m = JP_DATE.find(t) ?: NUM_DATE.find(t) ?: return null
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val weekday = m.groupValues[4].takeIf { it.isNotEmpty() }?.let { WEEKDAYS.indexOf(it) }?.takeIf { it >= 0 }
            ?.let { DayOfWeek.of(it + 1) }
        val years = m.groupValues[1].takeIf { it.isNotEmpty() }?.let { listOf(it.toInt()) }
            ?: (today.year downTo today.year - 7).toList()
        for (year in years) {
            val date = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: continue
            if (date.isAfter(today)) continue
            if (weekday != null && date.dayOfWeek != weekday) continue
            return date
        }
        return null
    }
}

/** A message read off the screen, dated, ready to queue. */
data class ScreenEntry(val key: String, val minute: Long, val fromMe: Boolean, val body: String)

/**
 * The rows of one chat seen while it was open, joined across scrolls into
 * stretches that are known to be continuous. A row's date comes from the day
 * divider above it, or, for a message that arrived while the chat was open,
 * from the clock; it carries to the rows above it until a divider.
 */
class ScreenSession(val chat: String, val isGroup: Boolean) {

    class Row(val row: ScreenRow, var mark: LocalDate?, var anchor: LocalDate? = null)

    class Stretch {
        val importId: String = UUID.randomUUID().toString()
        val rows = ArrayList<Row>()
        var atBottom = false
        var seenAt = 0L
    }

    val stretches = ArrayList<Stretch>()

    /** Joins a snapshot to the stretch it overlaps, or starts a new one. */
    fun add(snapshot: ChatSnapshot, today: LocalDate, nowMinuteOfDay: Int, nowMs: Long): Stretch? {
        val s = snapshot.rows
        if (s.isEmpty()) return null
        var best: Stretch? = null
        var bestOffset = 0
        var bestOverlap = 0
        for (t in stretches) {
            for (k in -(s.size - 1) until t.rows.size) {
                val overlap = overlap(t, s, k) ?: continue
                if (overlap > bestOverlap || (overlap == bestOverlap && best != null && t.seenAt > best.seenAt)) {
                    best = t; bestOffset = k; bestOverlap = overlap
                }
            }
        }
        val stretch: Stretch
        if (best == null) {
            stretch = Stretch()
            s.forEach { stretch.rows += Row(it, it.dateMark) }
            stretches += stretch
            if (stretches.size > MAX_STRETCHES) stretches.removeAt(0)
        } else {
            stretch = best
            val oldEnd = stretch.rows.size
            val wasAtBottom = stretch.atBottom
            // Rows above what was known (scrolled up), in order.
            val before = (0 until maxOf(0, -bestOffset)).map { Row(s[it], s[it].dateMark) }
            for (j in s.indices) {
                val i = j + bestOffset
                if (i in 0 until oldEnd && s[j].dateMark != null && stretch.rows[i].mark == null) stretch.rows[i].mark = s[j].dateMark
            }
            // Rows below (scrolled down, or newly arrived).
            for (j in s.indices) {
                if (j + bestOffset >= oldEnd) {
                    val row = Row(s[j], s[j].dateMark)
                    // Seen arriving at the bottom while the chat was open, stamped a few minutes ago at most: sent just now.
                    val age = (nowMinuteOfDay - s[j].minuteOfDay + DAY_MINUTES) % DAY_MINUTES
                    if (wasAtBottom && snapshot.atBottom && (age <= LIVE_MINUTES || age == DAY_MINUTES - 1)) {
                        row.anchor = if (s[j].minuteOfDay <= nowMinuteOfDay + 1) today else today.minusDays(1)
                    }
                    stretch.rows += row
                }
            }
            stretch.rows.addAll(0, before)
        }
        val endsHere = best == null || maxOf(bestOffset, 0) + s.size >= stretch.rows.size
        while (stretch.rows.size > MAX_ROWS) stretch.rows.removeAt(0)
        stretch.atBottom = snapshot.atBottom && endsHere
        if (stretch.atBottom) stretches.filter { it !== stretch }.forEach { it.atBottom = false }
        stretch.seenAt = nowMs
        return stretch
    }

    /** How many rows agree when [s] starts at index [k] of [t]; null when they disagree or too few agree to trust. */
    private fun overlap(t: Stretch, s: List<ScreenRow>, k: Int): Int? {
        var n = 0
        var last: ScreenRow? = null
        for (j in s.indices) {
            val i = j + k
            if (i < 0 || i >= t.rows.size) continue
            if (!t.rows[i].row.sameMessage(s[j])) return null
            n++
            last = s[j]
        }
        if (n >= 2) return n
        // A single shared row is trusted only when its text is distinctive.
        return if (n == 1 && last!!.body.length >= 8) 1 else null
    }

    /** The date of each row of [stretch], or null where it cannot be told yet. */
    fun dates(stretch: Stretch): List<LocalDate?> {
        val rows = stretch.rows
        val dates = arrayOfNulls<LocalDate>(rows.size)
        var current: LocalDate? = null
        for (i in rows.indices) {
            val mark = rows[i].mark
            if (mark != null) current = mark
            else if (i > 0 && rows[i].row.minuteOfDay < rows[i - 1].row.minuteOfDay) current = null // a new day without a divider: lost track
            dates[i] = current
        }
        for (i in rows.indices.reversed()) {
            val anchor = rows[i].anchor ?: continue
            var j = i
            while (j >= 0) {
                if (dates[j] == null) dates[j] = anchor
                else if (dates[j] != anchor) break
                if (rows[j].mark != null) break
                if (j > 0 && rows[j - 1].row.minuteOfDay > rows[j].row.minuteOfDay) break
                j--
            }
        }
        return dates.toList()
    }

    /**
     * The dated rows of [stretch] as entries. In a group only the user's own
     * messages are given: who wrote the others is not read yet.
     */
    fun entries(stretch: Stretch, chatKey: String, zone: ZoneId): List<ScreenEntry> {
        val dates = dates(stretch)
        val seen = HashMap<String, Int>()
        val out = ArrayList<ScreenEntry>()
        for ((i, r) in stretch.rows.withIndex()) {
            val date = dates[i] ?: continue
            val minute = date.atStartOfDay(zone).plusMinutes(r.row.minuteOfDay.toLong()).toInstant().toEpochMilli()
            val identity = "$chatKey\u0000$minute\u0000${r.row.fromMe}\u0000${r.row.body}"
            val occurrence = seen.merge(identity, 1, Int::plus)!! - 1
            if (isGroup && !r.row.fromMe) continue
            out += ScreenEntry("screen:" + sha256Hex("$identity\u0000$occurrence"), minute, r.row.fromMe, r.row.body)
        }
        return out
    }

    /**
     * The stretch of time [stretch] shows whole, for a 1:1 chat whose rows are
     * all dated: from the end of its first minute (earlier messages of that
     * minute may be above the screen) to its last minute, or to [nowMs] when
     * it reaches the newest message.
     */
    fun coverage(stretch: Stretch, zone: ZoneId, nowMs: Long): Pair<Long, Long>? {
        if (isGroup || stretch.rows.size < 2) return null
        val dates = dates(stretch)
        if (dates.any { it == null }) return null
        fun minuteOf(i: Int) = dates[i]!!.atStartOfDay(zone).plusMinutes(stretch.rows[i].row.minuteOfDay.toLong()).toInstant().toEpochMilli()
        val from = minuteOf(0) + 60_000
        val until = if (stretch.atBottom) nowMs else minuteOf(stretch.rows.lastIndex)
        return if (until > from) from to until else null
    }

    private companion object {
        const val MAX_STRETCHES = 20
        const val MAX_ROWS = 3000
        const val DAY_MINUTES = 24 * 60
        const val LIVE_MINUTES = 5
    }
}
