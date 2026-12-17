package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.TimetableTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class ConvertersTest {

    private val converters = Converters()

    @Test
    fun knownValuesRoundTrip() {
        assertEquals("2026-04-01", converters.fromLocalDate(LocalDate.of(2026, 4, 1)))
        assertEquals(LocalDate.of(2026, 4, 1), converters.toLocalDate("2026-04-01"))
        assertEquals(DayType.B, converters.toDayType(converters.fromDayType(DayType.B)))
        assertEquals(DayType.HOLIDAY, converters.toNullableDayType(converters.fromNullableDayType(DayType.HOLIDAY)))
        assertEquals(LessonMode.ALTERNATING, converters.toLessonMode(converters.fromLessonMode(LessonMode.ALTERNATING)))
        assertEquals(TimetableTerm.SECOND, converters.toTimetableTerm(converters.fromTimetableTerm(TimetableTerm.SECOND)))
        assertEquals(
            LessonStartNotificationChipMode.CHRONOMETER,
            converters.toLessonStartNotificationChipMode(
                converters.fromLessonStartNotificationChipMode(LessonStartNotificationChipMode.CHRONOMETER)
            )
        )
        assertEquals(
            PeriodLabelStyle.KOMA,
            converters.toPeriodLabelStyle(converters.fromPeriodLabelStyle(PeriodLabelStyle.KOMA))
        )
    }

    @Test
    fun nullValuesStayNull() {
        assertNull(converters.fromLocalDate(null))
        assertNull(converters.toLocalDate(null))
        assertNull(converters.fromNullableDayType(null))
        assertNull(converters.toNullableDayType(null))
    }

    @Test
    fun unknownEnumValuesFallBackToDefaultsInsteadOfCrashing() {
        // 将来バージョンで追加された値・破損値を旧バージョンで読むケース。
        assertEquals(DayType.A, converters.toDayType("UNKNOWN_DAY_TYPE"))
        assertEquals(LessonMode.WEEKLY, converters.toLessonMode("UNKNOWN_LESSON_MODE"))
        assertEquals(TimetableTerm.FIRST, converters.toTimetableTerm("THIRD"))
        assertEquals(
            LessonStartNotificationChipMode.MINUTE_TEXT,
            converters.toLessonStartNotificationChipMode("UNKNOWN_CHIP_MODE")
        )
        assertEquals(PeriodLabelStyle.PAIR_KOSHI, converters.toPeriodLabelStyle("UNKNOWN_STYLE"))
    }

    @Test
    fun unknownNullableEnumValueBecomesNull() {
        assertNull(converters.toNullableDayType("UNKNOWN_DAY_TYPE"))
        assertNull(converters.toNullableDayType(""))
    }

    @Test
    fun emptyAndBlankEnumValuesFallBackToDefaults() {
        assertEquals(DayType.A, converters.toDayType(""))
        assertEquals(LessonMode.WEEKLY, converters.toLessonMode("  "))
    }

    @Test
    fun corruptDateFallsBackToTodayInsteadOfCrashing() {
        // 非null列でもnullを返すと読み取り側でクラッシュするため、今日へ寄せる。
        val fallback = converters.toLocalDate("not-a-date")
        assertNotNull(fallback)
        assertEquals(LocalDate.now(), fallback)
        assertEquals(LocalDate.now(), converters.toLocalDate(""))
        assertEquals(LocalDate.now(), converters.toLocalDate("2026-13-40"))
    }
}
