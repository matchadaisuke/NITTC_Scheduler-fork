package jp.linkserver.nittcsc.data

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 誤 dirty 防止（内容が変わっていない書き込みをしない）の回帰テスト。
 * 起動・復帰のたびに syncDayTypes / initialize が無条件 upsert すると
 * Room の無効化通知で dirtyAt が前進し、同期が不安定になる。
 */
class WriteDiffTest {

    private val date1: LocalDate = LocalDate.of(2026, 4, 6)
    private val date2: LocalDate = LocalDate.of(2026, 4, 7)

    @Test
    fun changedDayTypeRows_identicalRebuildWritesNothing() {
        val existing = listOf(
            DayTypeEntity(date1, DayType.A),
            DayTypeEntity(date2, DayType.B, overrideLessonDayOfWeek = 1)
        ).associateBy { it.date }
        val rebuilt = listOf(
            DayTypeEntity(date1, DayType.A),
            DayTypeEntity(date2, DayType.B, overrideLessonDayOfWeek = 1)
        )
        assertTrue(changedDayTypeRows(existing, rebuilt).isEmpty())
    }

    @Test
    fun changedDayTypeRows_onlyChangedAndNewRowsAreWritten() {
        val existing = listOf(
            DayTypeEntity(date1, DayType.A),
            DayTypeEntity(date2, DayType.B)
        ).associateBy { it.date }
        val newDate = LocalDate.of(2026, 4, 8)
        val rebuilt = listOf(
            DayTypeEntity(date1, DayType.A),
            DayTypeEntity(date2, DayType.HOLIDAY),
            DayTypeEntity(newDate, DayType.A)
        )
        assertEquals(
            listOf(date2, newDate),
            changedDayTypeRows(existing, rebuilt).map { it.date }
        )
    }

    @Test
    fun changedDayTypeRows_overrideOrLabelDifferenceIsAChange() {
        val existing = listOf(
            DayTypeEntity(date1, DayType.HOLIDAY, holidaySpecialLabel = null)
        ).associateBy { it.date }
        val rebuilt = listOf(
            DayTypeEntity(
                date1,
                DayType.HOLIDAY,
                holidaySpecialLabel = HolidaySpecialLabel.entries.first()
            )
        )
        assertEquals(1, changedDayTypeRows(existing, rebuilt).size)
    }

    @Test
    fun changedRows_usesSameContentPredicate() {
        val existing = mapOf(1L to "a", 2L to "b")
        val desired = listOf("A", "b", "c")
        val changed = changedRows(
            existingByKey = existing,
            desired = desired,
            key = { it.lowercase().first().code.toLong() - 'a'.code + 1 },
            sameContent = { e, d -> e.equals(d, ignoreCase = true) }
        )
        assertEquals(listOf("c"), changed)
    }

    @Test
    fun sameContentAs_ignoresOnlyTimestamps() {
        val task = TaskEntity(
            id = 1, subject = "数学", title = "宿題",
            dueDate = date1, createdDate = date1, updatedAt = 100L
        )
        assertTrue(task.sameContentAs(task.copy(updatedAt = 999L)))
        assertFalse(task.sameContentAs(task.copy(title = "別の宿題", updatedAt = 999L)))
        assertFalse(task.sameContentAs(task.copy(isCompleted = true)))

        val plan = PlanEntity(
            id = 1, subject = "", title = "予定",
            dueDate = date1, createdDate = date1, updatedAt = 100L
        )
        assertTrue(plan.sameContentAs(plan.copy(updatedAt = 999L)))
        assertFalse(plan.sameContentAs(plan.copy(dueHour = 9)))

        val note = LessonNoteEntity(date1, 0, "メモ", updatedAt = 100L)
        assertTrue(note.sameContentAs(note.copy(updatedAt = 999L)))
        assertFalse(note.sameContentAs(note.copy(text = "別のメモ")))

        val changedLesson = ChangedLessonEntity(date1, 0, "英語", "佐藤", createdAt = 100L)
        assertTrue(changedLesson.sameContentAs(changedLesson.copy(createdAt = 999L)))
        assertFalse(changedLesson.sameContentAs(changedLesson.copy(subject = "国語")))

        val schedule = ExamDayScheduleEntity(date1, examName = "中間", updatedAt = 100L)
        assertTrue(schedule.sameContentAs(schedule.copy(updatedAt = 999L)))
        assertFalse(schedule.sameContentAs(schedule.copy(examName = "期末")))

        val examLesson = ExamLessonEntity(
            date = date1, slotIndex = 0,
            startHour = 9, startMinute = 0, endHour = 9, endMinute = 50,
            subject = "数学", updatedAt = 100L
        )
        assertTrue(examLesson.sameContentAs(examLesson.copy(updatedAt = 999L)))
        assertFalse(examLesson.sameContentAs(examLesson.copy(memo = "持ち物")))

        val exclusion = LessonNotificationExclusionEntity(
            id = 1, subject = "数学", teacher = "山田", matchTeacher = true, createdAt = 100L
        )
        assertTrue(
            exclusion.sameContentAs(exclusion.copy(id = 2, createdAt = 999L))
        )
        assertFalse(exclusion.sameContentAs(exclusion.copy(matchTeacher = false)))
    }
}
