package jp.linkserver.nittcsc.widget

import jp.linkserver.nittcsc.data.DayType
import jp.linkserver.nittcsc.data.DayTypeEntity
import jp.linkserver.nittcsc.data.EffectiveSchoolSchedule
import jp.linkserver.nittcsc.data.LessonEntity
import jp.linkserver.nittcsc.data.LessonMode
import jp.linkserver.nittcsc.data.SettingsEntity
import jp.linkserver.nittcsc.data.lessonKey
import jp.linkserver.nittcsc.logic.CLASS_SLOTS
import jp.linkserver.nittcsc.logic.TimetableTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** ウィジェットの土曜・学期判定が実効時間割（通知側）と一致することを固定する。 */
class WidgetDataHelperTest {
    private val monday = LocalDate.of(2026, 11, 9)
    private val saturday = LocalDate.of(2026, 11, 14)
    private val sunday = LocalDate.of(2026, 11, 15)
    private val afterTerm = LocalDate.of(2026, 11, 16)

    private fun lesson(dayOfWeek: Int, subject: String) = LessonEntity(
        academicYear = 2026,
        timetableTerm = TimetableTerm.SECOND,
        dayOfWeek = dayOfWeek,
        slotIndex = 0,
        mode = LessonMode.WEEKLY,
        weeklySubject = subject,
        weeklyTeacher = "担当",
        aSubject = "",
        aTeacher = "",
        bSubject = "",
        bTeacher = ""
    )

    private val lessons = listOf(
        lesson(1, "数学"),
        lesson(2, "英語"),
        lesson(6, "土曜数学")
    )

    private fun data(
        enableSaturdayClasses: Boolean,
        dayTypes: List<DayTypeEntity> = emptyList(),
        cancelled: Set<Pair<LocalDate, Int>> = emptySet(),
        termEnd: LocalDate = saturday
    ): WidgetData {
        val settings = SettingsEntity(
            termStart = monday,
            termEnd = termEnd,
            enableSaturdayClasses = enableSaturdayClasses
        )
        // load() と同じく、行の無い土曜は補完してから実効時間割へ渡す。
        val filledDayTypes = dayTypes +
            WidgetDataHelper.missingSaturdayClassDays(settings, dayTypes, emptyList())
        val dayTypeEntities = filledDayTypes.associateBy { it.date }
        val base = WidgetData(
            today = monday,
            settings = settings,
            classSlots = CLASS_SLOTS,
            dayType = DayType.A,
            dayTypeEntities = dayTypeEntities,
            dayTypeMap = filledDayTypes.associate { it.date to it.dayType },
            cancelledLessons = cancelled,
            changedLessons = emptyMap(),
            lessons = lessons.associateBy { it.lessonKey() },
            examDaySchedules = emptyMap(),
            examLessons = emptyMap(),
            incompleteTasks = emptyList(),
            incompletePlans = emptyList()
        )
        return base.copy(
            dayType = WidgetDataHelper.dayTypeForDate(base, monday),
            effectiveSchedule = EffectiveSchoolSchedule(
                settings = settings,
                dayTypes = dayTypeEntities,
                lessons = lessons,
                changed = emptyMap(),
                cancelled = cancelled,
                examSchedules = emptyMap(),
                exams = emptyMap()
            )
        )
    }

    @Test
    fun saturdayWithoutStoredRowFollowsSaturdaySetting() {
        val disabled = data(enableSaturdayClasses = false)
        assertNull(WidgetDataHelper.resolveLesson(disabled, saturday, 0))
        assertEquals(DayType.HOLIDAY, WidgetDataHelper.dayTypeForDate(disabled, saturday))
        assertEquals(DayType.HOLIDAY, WidgetDataHelper.defaultDayType(saturday, false))

        val enabled = data(enableSaturdayClasses = true)
        assertEquals(
            "土曜数学",
            WidgetDataHelper.resolveLesson(enabled, saturday, 0)?.subject
        )
        assertEquals(DayType.A, WidgetDataHelper.dayTypeForDate(enabled, saturday))
        assertEquals(DayType.A, WidgetDataHelper.defaultDayType(saturday, true))
    }

    @Test
    fun outsideTermHasNoLessonsEvenWithStoredRow() {
        val data = data(
            enableSaturdayClasses = true,
            dayTypes = listOf(DayTypeEntity(afterTerm, DayType.A))
        )
        assertNull(WidgetDataHelper.resolveLesson(data, afterTerm, 0))
        assertEquals(DayType.HOLIDAY, WidgetDataHelper.dayTypeForDate(data, afterTerm))
        assertTrue(WidgetDataHelper.isOutsideTerm(data.settings, afterTerm))
        // 学期最終日（土曜）は通常どおり表示される。
        assertEquals(
            "土曜数学",
            WidgetDataHelper.resolveLesson(data, saturday, 0)?.subject
        )
    }

    @Test
    fun sundayTransferMatchesEffectiveSchedule() {
        assertEquals("土", WidgetDataHelper.dayLabel(6))
        assertEquals("日", WidgetDataHelper.dayLabel(7))
        assertEquals(DayType.HOLIDAY, WidgetDataHelper.defaultDayType(sunday, true))
        // 振替行の無い日曜は休日、火曜振替の日曜は実効時間割どおり火曜の授業。
        val plain = data(enableSaturdayClasses = true, termEnd = sunday)
        assertNull(WidgetDataHelper.resolveLesson(plain, sunday, 0))
        val transferred = data(
            enableSaturdayClasses = true,
            dayTypes = listOf(
                DayTypeEntity(
                    date = sunday,
                    dayType = DayType.A,
                    overrideLessonDayOfWeek = 2
                )
            ),
            termEnd = sunday
        )
        assertEquals(
            "英語",
            WidgetDataHelper.resolveLesson(transferred, sunday, 0)?.subject
        )
    }

    @Test
    fun cancelledLessonIsShownForStrikethroughButNotEffective() {
        val data = data(
            enableSaturdayClasses = false,
            cancelled = setOf(monday to 0)
        )
        // 実効時間割（通知）には無く、ウィジェット表示用にだけ元の授業が返る。
        assertTrue(data.effectiveLessonsOn(monday).isEmpty())
        assertEquals(
            "数学",
            WidgetDataHelper.resolveLesson(data, monday, 0)?.subject
        )
    }
}
