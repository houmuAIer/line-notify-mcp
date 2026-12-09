package io.github.houmuaier.linenotify

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryParserTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, tokyo).toInstant().toEpochMilli()

    private val direct = listOf(
        "﻿[LINE] 田中とのトーク履歴",
        "保存日時：2026/11/22 10:05",
        "",
        "2026/11/20(金)",
        "10:15\t田中\tこんにちは",
        "10:15\t山田\t\"二行の",
        "\"\"引用\"\"つき\"",
        "10:16\t田中\t[スタンプ]",
        "",
        "2026/11/21(土)",
        "09:00\t田中が退出しました。",
        "09:01\t山田\tOK",
        "09:01\t山田\tOK",
    ).joinToString("\r\n")

    @Test
    fun readsAOneToOneHistory() {
        val h = HistoryParser.parse(direct, tokyo)!!
        assertEquals("田中", h.chatName)
        assertTrue(h.direct)
        assertEquals(at(2026, 11, 22, 10, 5), h.savedAt)
        assertEquals(
            listOf(
                HistoryLine(at(2026, 11, 20, 10, 15), "田中", "こんにちは", false),
                HistoryLine(at(2026, 11, 20, 10, 15), "山田", "二行の\n\"引用\"つき", false),
                HistoryLine(at(2026, 11, 20, 10, 16), "田中", "[スタンプ]", false),
                HistoryLine(at(2026, 11, 21, 9, 0), "", "田中が退出しました。", true),
                HistoryLine(at(2026, 11, 21, 9, 1), "山田", "OK", false),
                HistoryLine(at(2026, 11, 21, 9, 1), "山田", "OK", false),
            ),
            h.lines
        )
        assertEquals(listOf("山田", "田中"), h.senders)
    }

    @Test
    fun guessesTheUserInAOneToOneChat() {
        val h = HistoryParser.parse(direct, tokyo)!!
        assertEquals("山田", HistoryParser.guessSelf(h, null))
        assertEquals("山田", HistoryParser.guessSelf(h, "山田"))
        assertEquals("山田", HistoryParser.guessSelf(h, "別の名前"))
    }

    @Test
    fun entriesMarkTheUserAndKeepStableDistinctKeys() {
        val h = HistoryParser.parse(direct, tokyo)!!
        val entries = HistoryParser.entries(h, "c1", "山田")
        assertEquals(listOf(false, true, false, false, true, true), entries.map { it.fromMe })
        assertTrue(entries[3].system)
        assertTrue(entries.all { it.key.startsWith("export:") && it.key.length == 71 })
        assertNotEquals(entries[4].key, entries[5].key) // two "OK" in one minute stay two
        assertEquals(entries.map { it.key }, HistoryParser.entries(h, "c1", "山田").map { it.key })
        assertNotEquals(entries[0].key, HistoryParser.entries(h, "c2", "山田")[0].key)
        assertTrue(entries.all { it.minute % 60_000 == 0L })
    }

    @Test
    fun readsAGroupWithTwelveHourTimesAndUnquotedContinuations() {
        val text = listOf(
            "[LINE] 家族のトーク履歴",
            "2026.11.20 金曜日",
            "午前9:05\t母\t夕飯は？",
            "午後1:30\t父\t寿司",
            "それと天ぷら",
            "午前12:10\t母\t遅いね",
        ).joinToString("\n")
        val h = HistoryParser.parse(text, tokyo)!!
        assertEquals("家族", h.chatName)
        assertFalse(h.direct)
        assertNull(h.savedAt)
        assertEquals(
            listOf(at(2026, 11, 20, 9, 5), at(2026, 11, 20, 13, 30), at(2026, 11, 20, 0, 10)),
            h.lines.map { it.minute }
        )
        assertEquals("寿司\nそれと天ぷら", h.lines[1].body)
        assertNull(HistoryParser.guessSelf(h, null))
    }

    @Test
    fun readsTheEnglishForm() {
        val text = listOf(
            "[LINE] Chat history with Tanaka",
            "Saved on: 2026/11/22 10:05",
            "",
            "Fri, 11/20/2026",
            "10:15 AM\tTanaka\tHi",
            "1:02 PM\tMe\tHello",
        ).joinToString("\n")
        val h = HistoryParser.parse(text, tokyo)!!
        assertEquals("Tanaka", h.chatName)
        assertTrue(h.direct)
        assertEquals(listOf(at(2026, 11, 20, 10, 15), at(2026, 11, 20, 13, 2)), h.lines.map { it.minute })
    }

    @Test
    fun anUnclosedQuoteDoesNotSwallowLaterMessages() {
        val text = listOf(
            "[LINE] 田中とのトーク履歴",
            "2026/11/20(金)",
            "10:15\t田中\t\"始まりだけ",
            "10:16\t山田\t次",
        ).joinToString("\n")
        val h = HistoryParser.parse(text, tokyo)!!
        assertEquals(listOf("\"始まりだけ", "次"), h.lines.map { it.body })
    }

    @Test
    fun rejectsTextThatIsNotAHistory() {
        assertNull(HistoryParser.parse("https://example.com/page", tokyo))
        assertNull(HistoryParser.parse("", tokyo))
        assertNull(HistoryParser.parse("[LINE] 田中とのトーク履歴\n保存日時：2026/11/22 10:05\n", tokyo))
    }
}
