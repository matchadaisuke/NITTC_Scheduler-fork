package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.TimetableTerm
import jp.linkserver.nittcsc.logic.generateClassSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * Issue #4（土曜授業・休校の自動判定）と #8（イレギュラー時程の自動切り替え）の
 * 回帰テスト。カレンダー読み取り自体ではなく、その判定結果が反映される先の
 * 「実効時間割」と「時程プリセット」の不変条件を固定する。
 * カレンダー判定が DayType / プリセットへ正しく書き込めば、ここが崩れないことが
 * 通知・ウィジェットへ正しく伝わる前提になる。
 */
class IssueRegressionScheduleTest {
    // 2026-11-09 は月曜（既存 EffectiveSchoolScheduleTest と同じ前提）。
    private val friday = LocalDate.of(2026, 11, 13)
    private val saturday = LocalDate.of(2026, 11, 14)
    private val settings = SettingsEntity(
        termStart = LocalDate.of(2026, 4, 1),
        termEnd = LocalDate.of(2027, 3, 31),
        enableSaturdayClasses = true
    )

    private fun lesson(dayOfWeek: Int, subject: String) = LessonEntity(
        academicYear = 2026,
        timetableTerm = TimetableTerm.SECOND,
        dayOfWeek = dayOfWeek,
        slotIndex = 0,
        mode = LessonMode.WEEKLY,
        weeklySubject = subject,
        weeklyTeacher = "",
        aSubject = subject,
        aTeacher = "",
        bSubject = subject,
        bTeacher = ""
    )

    private fun schedule(dayTypes: Map<LocalDate, DayTypeEntity>) = EffectiveSchoolSchedule(
        settings,
        dayTypes,
        listOf(lesson(5, "金曜の授業"), lesson(6, "土曜の授業")),
        emptyMap(),
        emptySet(),
        emptyMap(),
        emptyMap()
    )

    // #4: 「登校」等の予定が無い土曜は、土曜授業設定が有効でも授業日にしない。
    @Test
    fun saturdayWithoutSchoolDayMarkingHasNoLessons() {
        assertTrue(schedule(emptyMap()).lessonsOn(saturday).isEmpty())
    }

    // #4: 「登校」等の予定がある土曜は授業日として土曜の時間割を返す。
    @Test
    fun saturdayMarkedAsSchoolDayUsesSaturdayTimetable() {
        val resolved = schedule(mapOf(saturday to DayTypeEntity(saturday, DayType.A)))
        assertEquals(listOf("土曜の授業"), resolved.lessonsOn(saturday).map { it.content.subject })
    }

    // #4: 平日でも「休日」等の予定がある日は休日扱いで通知対象の授業が無い。
    @Test
    fun weekdayMarkedAsHolidayHasNoLessons() {
        val resolved = schedule(mapOf(friday to DayTypeEntity(friday, DayType.HOLIDAY)))
        assertTrue(resolved.lessonsOn(friday).isEmpty())
        // 印が無い平日は通常どおり授業がある（誤って全平日を休日にしない）。
        assertEquals(
            listOf("金曜の授業"),
            schedule(emptyMap()).lessonsOn(friday).map { it.content.subject }
        )
    }

    // #8: 4時間授業（2コマ）のプリセットが保存・復元で壊れず、時程もその通りになる。
    @Test
    fun fourPeriodPresetRoundTripsAndGeneratesShortenedSlots() {
        val preset = SchedulePreset(
            id = "four-period",
            name = "4時間授業",
            periodsPerDay = 2,
            periodDurationMin = 90,
            breakBetweenPeriodsMin = 10,
            lunchBreakMin = 60,
            lunchAfterPeriod = 2,
            firstPeriodStartHour = 8,
            firstPeriodStartMinute = 40,
            periodLabelStyle = PeriodLabelStyle.PAIR_KOSHI,
            arrivalHour = 8,
            arrivalMinute = 30,
            departureHour = -1,
            departureMinute = -1
        )
        val restored = decodeSchedulePresets(encodeSchedulePresets(listOf(preset))).single()
        assertEquals("4時間授業", restored.name)
        assertEquals(2, restored.periodsPerDay)

        val slots = generateClassSlots(
            restored.periodsPerDay,
            restored.periodDurationMin,
            restored.breakBetweenPeriodsMin,
            restored.lunchBreakMin,
            restored.firstPeriodStartHour,
            restored.firstPeriodStartMinute,
            restored.periodLabelStyle,
            restored.lunchAfterPeriod
        )
        assertEquals(2, slots.size)
        assertEquals(LocalTime.of(8, 40), slots.first().start)
        assertEquals(LocalTime.of(11, 50), slots.last().end)
    }

    // #8: カレンダー判定用の項目が無い旧プリセットJSONも読み込める（後方互換）。
    @Test
    fun legacyPresetJsonWithoutCalendarFieldsStillDecodes() {
        val legacy = """[{"id":"old","name":"通常時程","periodsPerDay":4}]"""
        val restored = decodeSchedulePresets(legacy).single()
        assertEquals("通常時程", restored.name)
        assertEquals(4, restored.periodsPerDay)
        assertTrue(decodeSchedulePresets("").isEmpty())
        assertTrue(decodeSchedulePresets("not json").isEmpty())
    }
}
