package jp.linkserver.nittcsc.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import jp.linkserver.nittcsc.data.DayType
import jp.linkserver.nittcsc.data.DayTypeEntity
import jp.linkserver.nittcsc.data.HolidaySpecialLabel
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Issue #4 の判定ロジックの回帰テスト。 */
class CalendarDayOverrideTest {

    private val tokyo: ZoneId = ZoneId.of("Asia/Tokyo")
    private val config = CalendarDayOverrideConfig(enabled = true)

    // 2026-12-19 は土曜、2026-12-21 は月曜。
    private val saturday: LocalDate = LocalDate.of(2026, 12, 19)
    private val monday: LocalDate = LocalDate.of(2026, 12, 21)

    private fun allDay(title: String, date: LocalDate): CalendarEventSnapshot {
        val begin = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return CalendarEventSnapshot(
            title = title,
            beginMillis = begin,
            endMillis = begin + 24L * 60 * 60 * 1000,
            allDay = true,
        )
    }

    private fun timed(
        title: String,
        date: LocalDate,
        startHour: Int,
        endHour: Int,
    ): CalendarEventSnapshot {
        val begin = date.atTime(startHour, 0).atZone(tokyo).toInstant().toEpochMilli()
        val end = date.atTime(endHour, 0).atZone(tokyo).toInstant().toEpochMilli()
        return CalendarEventSnapshot(title, begin, end, allDay = false)
    }

    @Test
    fun `saturday without school event is not a school day when readable`() {
        assertFalse(
            CalendarDayOverride.isSchoolDay(
                date = saturday,
                isNationalHoliday = false,
                manualIsSchoolDay = null,
                calendarSignal = null,
                calendarReadable = true,
            ),
        )
    }

    @Test
    fun `saturday with school signal is a school day`() {
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("登校日", saturday)),
            config,
            tokyo,
        )
        assertEquals(CalendarDaySignal.SCHOOL, signals[saturday])
        assertTrue(
            CalendarDayOverride.isSchoolDay(
                saturday, false, null, signals[saturday], calendarReadable = true,
            ),
        )
    }

    @Test
    fun `weekday holiday signal wins over weekday default`() {
        val signals = CalendarDayOverride.signalsByDate(
            listOf(timed("臨時休日", monday, 9, 10)),
            config,
            tokyo,
        )
        assertEquals(CalendarDaySignal.HOLIDAY, signals[monday])
        assertFalse(
            CalendarDayOverride.isSchoolDay(
                monday, false, null, signals[monday], calendarReadable = true,
            ),
        )
    }

    @Test
    fun `holiday signal wins when both match same day`() {
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("登校", saturday), allDay("休日", saturday)),
            config,
            tokyo,
        )
        assertEquals(CalendarDaySignal.HOLIDAY, signals[saturday])
    }

    @Test
    fun `manual setting wins over calendar signal`() {
        assertTrue(
            CalendarDayOverride.isSchoolDay(
                monday, false, manualIsSchoolDay = true,
                calendarSignal = CalendarDaySignal.HOLIDAY,
                calendarReadable = true,
            ),
        )
        assertFalse(
            CalendarDayOverride.isSchoolDay(
                saturday, false, manualIsSchoolDay = false,
                calendarSignal = CalendarDaySignal.SCHOOL,
                calendarReadable = true,
            ),
        )
    }

    @Test
    fun `school signal overrides national holiday but holiday stays off`() {
        assertTrue(
            CalendarDayOverride.isSchoolDay(
                monday, isNationalHoliday = true, manualIsSchoolDay = null,
                calendarSignal = CalendarDaySignal.SCHOOL,
                calendarReadable = true,
            ),
        )
        assertFalse(
            CalendarDayOverride.isSchoolDay(
                monday, isNationalHoliday = true, manualIsSchoolDay = null,
                calendarSignal = null,
                calendarReadable = true,
            ),
        )
    }

    @Test
    fun `unreadable calendar falls back to legacy saturday school`() {
        assertTrue(
            CalendarDayOverride.isSchoolDay(
                saturday, false, null, calendarSignal = null,
                calendarReadable = false,
            ),
        )
    }

    @Test
    fun `invalid regex is rejected at validation and ignored at runtime`() {
        assertEquals("invalid_regex", CalendarDayOverride.validatePattern("[登校"))
        assertNull(CalendarDayOverride.validatePattern("登校|出校"))
        assertNull(CalendarDayOverride.validatePattern(""))
        val broken = config.copy(schoolPattern = "[登校")
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("登校", saturday), allDay("休日", monday)),
            broken,
            tokyo,
        )
        assertNull(signals[saturday])
        assertEquals(CalendarDaySignal.HOLIDAY, signals[monday])
    }

    @Test
    fun `empty matching regex is rejected at validation and ignored at runtime`() {
        for (pattern in listOf("休日|", "()", ".*", "^")) {
            assertEquals("matches_empty", CalendarDayOverride.validatePattern(pattern))
            assertNull(CalendarDayOverride.compileOrNull(pattern))
        }
        val broken = config.copy(holidayPattern = "休日|")
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("通常授業", monday)),
            broken,
            tokyo,
        )
        assertNull(signals[monday])
    }

    @Test
    fun `regex patterns are supported`() {
        val regexConfig = config.copy(
            schoolPattern = "^(登校|出校)日?$",
            holidayPattern = "休(日|校)",
        )
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("出校日", saturday), allDay("休校", monday)),
            regexConfig,
            tokyo,
        )
        assertEquals(CalendarDaySignal.SCHOOL, signals[saturday])
        assertEquals(CalendarDaySignal.HOLIDAY, signals[monday])
    }

    @Test
    fun `all day event does not leak into next day in tokyo`() {
        val dates = CalendarDayOverride.datesTouched(allDay("登校", saturday), tokyo)
        assertEquals(listOf(saturday), dates)
    }

    @Test
    fun `timed event ending at midnight does not touch next day`() {
        val begin = saturday.atTime(22, 0).atZone(tokyo).toInstant().toEpochMilli()
        val end = saturday.plusDays(1).atStartOfDay(tokyo).toInstant().toEpochMilli()
        val dates = CalendarDayOverride.datesTouched(
            CalendarEventSnapshot("登校", begin, end, allDay = false),
            tokyo,
        )
        assertEquals(listOf(saturday), dates)
    }

    @Test
    fun `disabled config produces no signals`() {
        val signals = CalendarDayOverride.signalsByDate(
            listOf(allDay("登校", saturday)),
            config.copy(enabled = false),
            tokyo,
        )
        assertTrue(signals.isEmpty())
    }

    // ── オーバーレイ（実コード接続点） ──────────────────────────────

    private fun state(
        signals: Map<LocalDate, CalendarDaySignal> = emptyMap(),
        readable: Boolean = true,
        enabled: Boolean = true,
    ) = CalendarDayOverrideState(
        config = config.copy(enabled = enabled),
        signals = signals,
        readable = readable,
    )

    private fun resolve(
        stored: DayTypeEntity?,
        date: LocalDate,
        state: CalendarDayOverrideState,
        enableSaturdayClasses: Boolean = true,
        isLongBreak: Boolean = false,
    ) = CalendarDayOverride.resolveDayTypeEntity(
        stored, date, state, enableSaturdayClasses, isLongBreak,
    ).dayType

    @Test
    fun `overlay turns saturday without signal into holiday and keeps signal saturday`() {
        val stored = DayTypeEntity(saturday, DayType.A)
        assertEquals(DayType.HOLIDAY, resolve(stored, saturday, state()))
        assertEquals(
            DayType.A,
            resolve(stored, saturday, state(mapOf(saturday to CalendarDaySignal.SCHOOL))),
        )
        assertEquals(
            DayType.HOLIDAY,
            resolve(stored, saturday, state(mapOf(saturday to CalendarDaySignal.HOLIDAY))),
        )
    }

    @Test
    fun `overlay makes saturday school even when saturday classes setting is off`() {
        val stored = DayTypeEntity(saturday, DayType.HOLIDAY)
        assertEquals(
            DayType.A,
            resolve(
                stored, saturday,
                state(mapOf(saturday to CalendarDaySignal.SCHOOL)),
                enableSaturdayClasses = false,
            ),
        )
        assertEquals(
            DayType.HOLIDAY,
            resolve(stored, saturday, state(), enableSaturdayClasses = false),
        )
    }

    @Test
    fun `overlay weekday holiday signal and national holiday school signal`() {
        // 2026-12-23 は水曜（祝日ではない）。祝日ケースは isHoliday 依存を避け、
        // 保存行 HOLIDAY + 平日で「手動休日」と区別できないため、ここでは
        // 実際の祝日 2027-01-01（金曜・元日）を使う。
        val wednesday = LocalDate.of(2026, 12, 23)
        assertEquals(
            DayType.HOLIDAY,
            resolve(
                DayTypeEntity(wednesday, DayType.A), wednesday,
                state(mapOf(wednesday to CalendarDaySignal.HOLIDAY)),
            ),
        )
        val newYearsDay = LocalDate.of(2027, 1, 1)
        assertEquals(
            DayType.A,
            resolve(
                DayTypeEntity(newYearsDay, DayType.HOLIDAY), newYearsDay,
                state(mapOf(newYearsDay to CalendarDaySignal.SCHOOL)),
            ),
        )
        assertEquals(
            DayType.HOLIDAY,
            resolve(DayTypeEntity(newYearsDay, DayType.HOLIDAY), newYearsDay, state()),
        )
    }

    @Test
    fun `overlay never overrides manual settings`() {
        // B日
        assertEquals(
            DayType.B,
            resolve(
                DayTypeEntity(monday, DayType.B), monday,
                state(mapOf(monday to CalendarDaySignal.HOLIDAY)),
            ),
        )
        // 振替
        val override = DayTypeEntity(
            monday, DayType.A,
            overrideLessonDayOfWeek = 2, overrideLessonDayType = DayType.A,
        )
        assertEquals(
            DayType.A,
            resolve(override, monday, state(mapOf(monday to CalendarDaySignal.HOLIDAY))),
        )
        // 試験等の特別ラベル
        val exam = DayTypeEntity(
            monday, DayType.HOLIDAY, holidaySpecialLabel = HolidaySpecialLabel.MIDTERM,
        )
        assertEquals(
            DayType.HOLIDAY,
            resolve(exam, monday, state(mapOf(monday to CalendarDaySignal.SCHOOL))),
        )
        // 本来は授業日の日に手で付けた休日
        assertEquals(
            DayType.HOLIDAY,
            resolve(
                DayTypeEntity(monday, DayType.HOLIDAY), monday,
                state(mapOf(monday to CalendarDaySignal.SCHOOL)),
            ),
        )
        // 長期休暇は登校信号でも覆さない
        assertEquals(
            DayType.HOLIDAY,
            resolve(
                DayTypeEntity(monday, DayType.HOLIDAY), monday,
                state(mapOf(monday to CalendarDaySignal.SCHOOL)),
                isLongBreak = true,
            ),
        )
    }

    @Test
    fun `overlay falls back when disabled or unreadable`() {
        val stored = DayTypeEntity(saturday, DayType.A)
        assertEquals(DayType.A, resolve(stored, saturday, state(readable = false)))
        assertEquals(DayType.A, resolve(stored, saturday, state(enabled = false)))
        assertEquals(
            DayType.A,
            resolve(
                DayTypeEntity(monday, DayType.A), monday,
                state(mapOf(monday to CalendarDaySignal.HOLIDAY), readable = false),
            ),
        )
    }

    @Test
    fun `overlay synthesizes missing rows inside term`() {
        val result = CalendarDayOverride.applyCalendarDayOverride(
            dayTypes = emptyList(),
            state = state(mapOf(saturday to CalendarDaySignal.SCHOOL)),
            enableSaturdayClasses = true,
            longBreakRanges = emptyList(),
            termStart = saturday,
            termEnd = monday,
        ).associateBy { it.date }
        assertEquals(DayType.A, result[saturday]?.dayType)
        assertEquals(DayType.HOLIDAY, result[saturday.plusDays(1)]?.dayType)
        assertEquals(DayType.A, result[monday]?.dayType)
    }

    @Test
    fun `app created events are excluded from signals`() {
        val own = "jp.linkserver.nittcsc"
        val byPackage = allDay("登校", saturday).copy(customAppPackage = own)
        val byUri = allDay("登校", saturday)
            .copy(customAppUri = "nittcsc://calendar/lesson/auto/2026-12-19/0")
        val byDescription = allDay("登校", saturday)
            .copy(description = "[NITTC_SCHEDULER_TIMETABLE_AUTO_SYNC]\nNITTC Scheduler")
        val taskEvent = allDay("休日", monday)
            .copy(description = "NITTC Scheduler - 課題\n担当: x")
        val userEvent = allDay("登校日", saturday)
            .copy(description = "学校行事", customAppPackage = "com.google.android.calendar")
        assertTrue(CalendarDayOverride.isAppCreatedEvent(byPackage, own))
        assertTrue(CalendarDayOverride.isAppCreatedEvent(byUri, own))
        assertTrue(CalendarDayOverride.isAppCreatedEvent(byDescription, own))
        assertTrue(CalendarDayOverride.isAppCreatedEvent(taskEvent, own))
        assertFalse(CalendarDayOverride.isAppCreatedEvent(userEvent, own))
    }

    @Test
    fun `signals encode and decode round trip`() {
        val signals = mapOf(
            saturday to CalendarDaySignal.SCHOOL,
            monday to CalendarDaySignal.HOLIDAY,
        )
        assertEquals(
            signals,
            CalendarDayOverride.decodeSignals(CalendarDayOverride.encodeSignals(signals)),
        )
        assertTrue(CalendarDayOverride.decodeSignals("").isEmpty())
        assertTrue(CalendarDayOverride.decodeSignals("broken,,1:X").isEmpty())
    }
}
