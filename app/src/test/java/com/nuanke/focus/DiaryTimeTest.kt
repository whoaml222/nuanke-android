package com.nuanke.focus

import com.nuanke.focus.diary.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DiaryTimeTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun `creation captures date time and audit timestamp from one instant at midnight`() {
        val before = Instant.parse("2026-10-04T15:59:59.999Z")
        val entry = DiaryEntry.create(Clock.fixed(before, zone))
        assertEquals("2026-10-04", entry.date)
        assertEquals("23:59", entry.time)
        assertEquals(before.toEpochMilli(), entry.createdAt)
        assertEquals(entry.createdAt, entry.updatedAt)
        val after = DiaryEntry.create(Clock.fixed(before.plusMillis(1), zone))
        assertEquals("2026-10-05", after.date)
        assertEquals("00:00", after.time)
    }

    @Test fun `default creation uses current device local minute`() {
        val before = java.time.LocalDateTime.now().withSecond(0).withNano(0)
        val entry = DiaryEntry.create()
        val after = java.time.LocalDateTime.now().withSecond(0).withNano(0)
        val recorded = java.time.LocalDateTime.parse("${entry.date}T${entry.time}")
        assertFalse(recorded.isBefore(before))
        assertFalse(recorded.isAfter(after))
    }

    @Test fun `manual time survives later edits and zone changes`() {
        val entry = DiaryEntry.create(Clock.fixed(Instant.parse("2026-10-04T02:23:00Z"), zone))
        assertEquals("10:23", entry.time)
        val edited = entry.copy(date = "2026-09-20", time = "22:05", body = "后来补写的内容").withRecordedTime(ZoneId.of("UTC"))
        assertEquals("22:05", edited.time)
        assertEquals("2026-09-20", edited.date)
        assertEquals(entry.createdAt, edited.createdAt)
    }

    @Test fun `old json fills time from creation rather than update and retains backdated date`() {
        val created = Instant.parse("2026-09-30T02:23:00Z").toEpochMilli()
        val old = Json.decodeFromString<DiaryEntry>("""{"id":"00000000-0000-0000-0000-000000000001","date":"2026-09-01","createdAt":$created,"updatedAt":${created + 36000000}}""")
        assertNull(old.time)
        val filled = old.withRecordedTime(zone).validated()
        assertEquals("10:23", filled.time)
        assertEquals("2026-09-01", filled.date)
        assertEquals(old.createdAt, filled.createdAt)
        assertEquals(old.updatedAt, filled.updatedAt)
        assertSame(filled, filled.withRecordedTime(ZoneId.of("America/New_York")))
    }

    @Test fun `time validation requires exact 24 hour minute format but accepts legacy null`() {
        listOf("00:00", "09:05", "12:00", "23:59").forEach { DiaryEntry(time = it).validated() }
        DiaryEntry(time = null).validated()
        listOf("", "9:05", "24:00", "10:60", "10:23:00", "10：23", "-1:00", " 10:23", "１０:２３").forEach {
            assertThrows(IllegalArgumentException::class.java) { DiaryEntry(time = it).validated() }
        }
    }

    @Test fun `legacy omitted default date comes from creation not the day of decoding`() {
        val instant = Instant.parse("2020-08-15T02:23:00Z")
        val old = Json.decodeFromString<DiaryEntry>("""{"id":"00000000-0000-0000-0000-000000000001","createdAt":${instant.toEpochMilli()}}""")
        assertEquals(instant.atZone(ZoneId.systemDefault()).toLocalDate().toString(), old.date)
        assertTrue(old.date.startsWith("2020-08-"))
        assertEquals("10:23", old.withRecordedTime(zone).time)
    }

    @Test fun `list ordering follows selected date and time not creation or modification order`() {
        val morning = DiaryEntry(date = "2026-10-04", time = "10:23", createdAt = 9000)
        val evening = DiaryEntry(date = morning.date, time = "22:23", createdAt = 1000)
        val previous = DiaryEntry(date = "2026-10-03", time = "23:59", createdAt = 99000)
        val next = DiaryEntry(date = "2026-10-05", time = "00:00", createdAt = 0)
        assertEquals(listOf(next, evening, morning, previous), listOf(morning, previous, evening, next).sortedWith(DiaryEntry.NEWEST_FIRST))
    }

    @Test fun `encrypted backups preserve custom times and accept old entries without time`() {
        val custom = DiaryEntry(date = "2026-09-01", time = "00:05", body = "夜里的记录")
        val legacy = DiaryEntry(date = "2026-09-02", createdAt = Instant.parse("2026-09-02T02:23:00Z").toEpochMilli())
        val archive = DiaryArchive(entries = listOf(custom, legacy))
        val password = "private-backup-test".toCharArray()
        val bytes = DiaryCrypto.backup(archive, password) { error("no images") }
        val restored = DiaryCrypto.restore(bytes, password).first.entries
        assertEquals(custom, restored.first())
        assertNull(restored.last().time)
        assertEquals("10:23", restored.last().withRecordedTime(zone).time)
    }
}
