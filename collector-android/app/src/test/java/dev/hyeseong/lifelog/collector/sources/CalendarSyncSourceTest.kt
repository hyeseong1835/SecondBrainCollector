package dev.hyeseong.lifelog.collector.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class CalendarSyncSourceTest {
    @Test
    fun detects_holidays_and_samsung_shared_family_calendars() {
        assertTrue(CalendarSyncSource.detectHoliday("대한민국 공휴일", "ko.south_korea#holiday@group.v.calendar.google.com"))
        assertTrue(CalendarSyncSource.detectHoliday("Holidays in South Korea", "user@gmail.com"))
        assertFalse(CalendarSyncSource.detectHoliday("내 캘린더", "user@samsung.com"))

        assertTrue(CalendarSyncSource.detectFamily("가족 공유 캘린더", "user@samsung.com", "com.osp.app.signin"))
        assertTrue(CalendarSyncSource.detectFamily("Family", "user@gmail.com", "com.google"))
        assertTrue(CalendarSyncSource.detectFamily("Shared Calendar", "user@samsung.com", "com.osp.app.signin"))
        assertTrue(CalendarSyncSource.detectFamily("일정", "user@samsung.com", "com.osp.app.signin", "group_1234@samsung.com"))
        assertFalse(CalendarSyncSource.detectFamily("내 캘린더", "user@samsung.com", "com.osp.app.signin", "user@samsung.com"))
    }

    @Test
    fun formats_color_hex_with_fallback() {
        assertEquals("#E57373", CalendarSyncSource.formatColorHex(0xFFE57373.toInt()))
        assertEquals("#1E88E5", CalendarSyncSource.formatColorHex(0xFF1E88E5.toInt()))
        assertEquals("#E05A6D", CalendarSyncSource.formatColorHex(0, isHoliday = true))
        assertEquals("#10B981", CalendarSyncSource.formatColorHex(0, isFamily = true))
    }

    @Test
    fun all_day_utc_bounds_normalize_to_kst_midnight_exclusive_end_for_api() {
        val kst = ZoneId.of("Asia/Seoul")
        // 2026-12-25 종일 일정: CalendarProvider는 UTC 00:00 ~ 다음날 UTC 00:00으로 저장
        val start = LocalDate.of(2026, 12, 25).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val end = LocalDate.of(2026, 12, 26).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val (sIso, eIso) = CalendarSyncSource.resolveEventInstants(start, end, allDay = true, zone = kst)
        assertEquals("2026-12-24T15:00:00Z", sIso) // 2026-12-25 00:00 KST
        assertEquals("2026-12-25T15:00:00Z", eIso) // 2026-12-26 00:00 KST (exclusive -> API MapExternal subtracts 1 day -> 12-25)

        // 2026-12-17 ~ 2026-12-24 8일 휴가: endMs는 12-25 00:00Z
        val vacStart = LocalDate.of(2026, 12, 17).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val vacEnd = LocalDate.of(2026, 12, 25).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val (vs, ve) = CalendarSyncSource.resolveEventInstants(vacStart, vacEnd, allDay = true, zone = kst)
        assertEquals("2026-12-16T15:00:00Z", vs) // 2026-12-17 00:00 KST
        assertEquals("2026-12-24T15:00:00Z", ve) // 2026-12-25 00:00 KST (exclusive -> 12-24)
    }

    @Test
    fun timed_event_preserves_exact_utc_instants() {
        val begin = Instant.parse("2026-12-17T09:30:00Z").toEpochMilli()
        val end = Instant.parse("2026-12-17T11:30:00Z").toEpochMilli()
        val (sIso, eIso) = CalendarSyncSource.resolveEventInstants(begin, end, allDay = false)
        assertEquals("2026-12-17T09:30:00Z", sIso)
        assertEquals("2026-12-17T11:30:00Z", eIso)
    }

    @Test
    fun builds_sync_payload_matching_secondbrain_api_schema() {
        val ev = ExternalCalendarEvent(
            calendarId = "5",
            eventKey = "99:1797465600000",
            calendarName = "가족 공유",
            accountName = "fam@samsung.com",
            accountType = "com.osp.app.signin",
            colorHex = "#C8A2A0",
            title = "장원혁 휴가",
            description = "",
            location = "",
            startsAt = "2026-12-16T15:00:00Z",
            endsAt = "2026-12-24T15:00:00Z",
            allDay = true,
            isHoliday = false,
            isFamily = true,
        )
        val payload = CalendarSyncSource.buildSyncPayload(
            sourceDevice = "s26u",
            windowStart = Instant.parse("2026-12-08T15:00:00Z"),
            windowEnd = Instant.parse("2027-03-16T15:00:00Z"),
            syncedCalendarIds = listOf("5"),
            events = listOf(ev),
        )
        assertEquals("s26u", payload.getString("sourceDevice"))
        assertEquals("2026-12-08T15:00:00Z", payload.getString("windowStart"))
        assertEquals("2027-03-16T15:00:00Z", payload.getString("windowEnd"))
        assertEquals("5", payload.getJSONArray("syncedCalendarIds").getString(0))
        val firstEv = payload.getJSONArray("events").getJSONObject(0)
        assertEquals("5", firstEv.getString("calendarId"))
        assertEquals("99:1797465600000", firstEv.getString("eventKey"))
        assertEquals("장원혁 휴가", firstEv.getString("title"))
        assertEquals("2026-12-16T15:00:00Z", firstEv.getString("startsAt"))
        assertEquals("2026-12-24T15:00:00Z", firstEv.getString("endsAt"))
        assertTrue(firstEv.getBoolean("isFamily"))
        assertTrue(firstEv.getBoolean("allDay"))
    }

    @Test
    fun excludes_server_managed_two_way_google_calendars_and_keeps_local() {
        val cals = listOf(
            DeviceCalendar(15L, "혜성 일정", "hyeseong1835@gmail.com", "com.google", "hyeseong1835@gmail.com", "#A1877E", true, false, false),
            DeviceCalendar(13L, "예진 일정", "hyeseong1835@gmail.com", "com.google", "yejin@gmail.com", "#4CB7C5", true, false, false),
            DeviceCalendar(3L, "공휴일", "local.samsungholiday", "local.samsungholiday", "", "#D75F64", true, true, false),
        )
        val filtered = CalendarSyncSource.filterManagedCalendars(cals, setOf("15"))
        assertEquals(listOf(13L, 3L), filtered.map { it.id })
        assertEquals(cals, CalendarSyncSource.filterManagedCalendars(cals, emptySet()))
    }
}
