package io.github.houmuaier.linenotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ChatScreenTest {
    private val today = LocalDate.of(2026, 11, 22) // a Sunday
    private val zone = ZoneId.of("Asia/Tokyo")

    private fun n(id: String?, text: String? = null, vararg children: UiNode) = UiNode(id, text, children.toList())

    private fun row(meta: String, time: String?, content: UiNode, date: String?): UiNode {
        val parts = listOfNotNull(
            date?.let { n("chat_ui_row_date_indicator", null, n("chat_ui_date_indicator_text", it)) },
            n(
                "chat_ui_row_swipeable_framelayout", null,
                n(
                    "chat_ui_row_contentview_container", null,
                    n(null, null, n(meta, null, *listOfNotNull(time?.let { n("chat_ui_row_timestamp", it) }).toTypedArray()), n("chat_ui_row_message_layout", null, content))
                )
            ),
        )
        return n(null, null, n(null, null, *parts.toTypedArray()))
    }

    private fun text(body: String) = n("chat_ui_row_text_message", null, n("chat_ui_message_text", body))
    private fun own(time: String, body: String, date: String? = null) = row("chat_ui_linear_layout_meta_data", time, text(body), date)
    private fun theirs(time: String, body: String, date: String? = null) = row("chat_ui_row_layout_metadata", time, text(body), date)
    private fun photo(time: String) = row("chat_ui_linear_layout_meta_data", time, n("chat_ui_row_image_balloon_root", null, n("chat_ui_row_image")), null)
    private fun call(time: String, date: String?) =
        row("chat_ui_linear_layout_meta_data", time, n("chat_ui_single_call_root_view", null, n("chat_ui_row_voip_status_message", "x")), date)

    private fun list(vararg rows: UiNode, bottom: Boolean = true): UiNode {
        val children = rows.toMutableList()
        if (bottom) children[children.lastIndex] = children.last().let { UiNode(it.id, it.text, it.children + n("chat_ui_newest_message_bottom_space")) }
        return UiNode("chathistory_message_list", null, children)
    }

    private fun snapshot(vararg rows: UiNode, bottom: Boolean = true, group: Boolean = false) =
        ChatScreen.parse("田中", group, list(*rows, bottom = bottom), today)!!

    private fun at(date: LocalDate, hhmm: String): Long {
        val (h, m) = hhmm.split(":").map { it.toInt() }
        return date.atStartOfDay(zone).plusHours(h.toLong()).plusMinutes(m.toLong()).toInstant().toEpochMilli()
    }

    @Test
    fun readsRowsSidesAndAttachments() {
        val s = snapshot(call("09:00", "今日"), own("10:00", "おはよう"), theirs("10:01", "おはよう！"), photo("10:02"))
        assertEquals(
            listOf(
                ScreenRow(true, 600, "おはよう", today), // the divider above the call carries on to it
                ScreenRow(false, 601, "おはよう！"),
                ScreenRow(true, 602, "[写真]"),
            ),
            s.rows,
        )
        assertTrue(s.atBottom)
        assertEquals(4, s.timed)
        assertNull(ChatScreen.parse("田中", false, null, today))
    }

    @Test
    fun leavesRepliesAndRowsWithoutTimeAlone() {
        val reply = row(
            "chat_ui_linear_layout_meta_data", "10:00",
            n(null, null, n("chat_ui_message_text", "quoted"), n("chat_ui_message_text", "answer")), null,
        )
        val sending = row("chat_ui_linear_layout_meta_data", null, text("送信中"), null)
        assertEquals(emptyList<ScreenRow>(), snapshot(reply, sending).rows)
    }

    @Test
    fun readsTimesAndDates() {
        assertEquals(16 * 60 + 12, ChatScreen.parseTime("16:12"))
        assertEquals(16 * 60 + 12, ChatScreen.parseTime("午後4:12"))
        assertEquals(5, ChatScreen.parseTime("12:05 AM"))
        assertNull(ChatScreen.parseTime("既読"))
        assertEquals(LocalDate.of(2026, 11, 14), ChatScreen.parseDate("11月14日(土)", today))
        assertEquals(LocalDate.of(2026, 11, 21), ChatScreen.parseDate("昨日", today))
        // No year shown: the latest such date up to today whose weekday fits.
        assertEquals(LocalDate.of(2025, 12, 25), ChatScreen.parseDate("12月25日(木)", today))
        assertEquals(LocalDate.of(2020, 12, 25), ChatScreen.parseDate("12月25日(金)", today))
        assertEquals(LocalDate.of(2024, 3, 1), ChatScreen.parseDate("2024年3月1日(金)", today))
        assertNull(ChatScreen.parseDate("おはよう", today))
    }

    @Test
    fun datesRowsByTheDividerAboveThem() {
        val session = ScreenSession("田中", false)
        val first = session.add(
            snapshot(theirs("23:50", "おやすみなさい", "昨日"), own("08:00", "おはよう", "今日"), theirs("08:01", "今日も寒いね"), bottom = false),
            today, 9 * 60, 0L,
        )!!
        val entries = session.entries(first, "c1", zone)
        assertEquals(
            listOf(at(today.minusDays(1), "23:50"), at(today, "08:00"), at(today, "08:01")),
            entries.map { it.minute },
        )
        assertEquals(listOf(false, true, false), entries.map { it.fromMe })
        assertTrue(entries.all { it.key.startsWith("screen:") && it.key.length == 71 })

        // Scrolling down onto rows below joins the same stretch; the old rows keep their keys.
        val again = session.add(snapshot(own("08:00", "おはよう"), theirs("08:01", "今日も寒いね"), own("08:30", "ほんとに"), bottom = false), today, 9 * 60, 1L)!!
        assertEquals(1, session.stretches.size)
        val more = session.entries(again, "c1", zone)
        assertEquals(entries.map { it.key }, more.take(3).map { it.key })
        assertEquals(at(today, "08:30"), more[3].minute)
    }

    @Test
    fun datesMessagesSeenArrivingAndTheRowsAboveThem() {
        val session = ScreenSession("田中", false)
        val s1 = session.add(snapshot(theirs("16:10", "写真送るね"), own("16:11", "ありがとう")), today, 16 * 60 + 12, 0L)!!
        assertEquals(emptyList<ScreenEntry>(), session.entries(s1, "c1", zone)) // no divider in sight: the day is unknown

        val s2 = session.add(snapshot(theirs("16:10", "写真送るね"), own("16:11", "ありがとう"), own("16:12", "届いた")), today, 16 * 60 + 12, 1L)!!
        assertEquals(listOf("16:10", "16:11", "16:12").map { at(today, it) }, session.entries(s2, "c1", zone).map { it.minute })
        // Whole from the end of the first minute shown to now, as the newest message is on screen.
        val now = at(today, "16:12") + 30_000
        assertEquals(at(today, "16:11") to now, session.coverage(s2, zone, now))
    }

    @Test
    fun doesNotTrustOldRowsThatOnlyAppearAtTheBottom() {
        val session = ScreenSession("田中", false)
        session.add(snapshot(theirs("10:00", "一つ目のメッセージ"), own("10:05", "二つ目のメッセージ")), today, 16 * 60, 0L)
        val s = session.add(
            snapshot(theirs("10:00", "一つ目のメッセージ"), own("10:05", "二つ目のメッセージ"), own("10:06", "三つ目")),
            today, 16 * 60, 1L,
        )!!
        // Stamped hours ago: loaded late, not sent just now.
        assertEquals(emptyList<ScreenEntry>(), session.entries(s, "c1", zone))
    }

    @Test
    fun takesOnlyOwnMessagesInAGroupAndClaimsNoCoverage() {
        val session = ScreenSession("同期会", true)
        val s = session.add(
            snapshot(theirs("12:00", "集合は何時？", "今日"), own("12:01", "13時で"), theirs("12:02", "了解"), group = true),
            today, 13 * 60, 0L,
        )!!
        val entries = session.entries(s, "g1", zone)
        assertEquals(listOf("13時で"), entries.map { it.body })
        assertNull(session.coverage(s, zone, 1L))
    }

    @Test
    fun startsANewStretchWhenTheOverlapIsTooThinToTrust() {
        val session = ScreenSession("田中", false)
        session.add(snapshot(own("10:00", "うん"), theirs("10:01", "了解しました、では明日"), bottom = false), today, 11 * 60, 0L)
        session.add(snapshot(theirs("09:00", "はい"), own("10:00", "うん"), bottom = false), today, 11 * 60, 1L)
        assertEquals(2, session.stretches.size)
    }
}
