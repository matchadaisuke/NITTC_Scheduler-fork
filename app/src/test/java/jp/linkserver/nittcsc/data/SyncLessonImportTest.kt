package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.logic.TimetableTerm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #5/#7 回帰テスト。
 * 土曜(6)の時間割行は ensureLessonRows が常に生成して同期ペイロードに含めるため、
 * これを不正と判定すると競合マージが毎回失敗し、同じリモートで連鎖する。
 */
class SyncLessonImportTest {
    private val partition = LessonSyncPartition(2026, TimetableTerm.FIRST)

    private fun row(
        dayOfWeek: Int,
        slotIndex: Int,
        academicYear: Int = 2026,
        term: String = "FIRST",
        subject: String = "数学"
    ): JSONObject = JSONObject()
        .put("academicYear", academicYear)
        .put("timetableTerm", term)
        .put("dayOfWeek", dayOfWeek)
        .put("slotIndex", slotIndex)
        .put("mode", "WEEKLY")
        .put("weeklySubject", subject)

    @Test
    fun saturdayLessonPositionIsValid() {
        assertTrue(isValidSyncLessonPosition(dayOfWeek = 6, slotIndex = 0))
        assertTrue(isValidSyncLessonPosition(dayOfWeek = 1, slotIndex = 11))
        assertFalse(isValidSyncLessonPosition(dayOfWeek = 7, slotIndex = 0))
        assertFalse(isValidSyncLessonPosition(dayOfWeek = 0, slotIndex = 0))
        assertFalse(isValidSyncLessonPosition(dayOfWeek = 6, slotIndex = 12))
        assertFalse(isValidSyncLessonPosition(dayOfWeek = 6, slotIndex = -1))
    }

    @Test
    fun saturdayRowsAreImportedNotRejected() {
        val arr = JSONArray()
            .put(row(dayOfWeek = 5, slotIndex = 0))
            .put(row(dayOfWeek = 6, slotIndex = 0, subject = "土曜授業"))
            .put(row(dayOfWeek = 6, slotIndex = 1, subject = ""))
        val parsed = parseSyncLessons(arr, partition)
        assertEquals(0, parsed.quarantinedCount)
        assertEquals(listOf(5, 6, 6), parsed.lessons.map { it.dayOfWeek })
        assertEquals("土曜授業", parsed.lessons[1].weeklySubject)
    }

    @Test
    fun invalidRowsAreQuarantinedWithoutDroppingValidRows() {
        val arr = JSONArray()
            .put(row(dayOfWeek = 6, slotIndex = 0))
            .put(row(dayOfWeek = 7, slotIndex = 0)) // 日曜: 表現できない
            .put(row(dayOfWeek = 2, slotIndex = 99)) // 時限範囲外
            .put(row(dayOfWeek = 2, slotIndex = 0, academicYear = 2025)) // 年度不一致
            .put(row(dayOfWeek = 2, slotIndex = 0, term = "SECOND")) // 学期不一致
            .put("not-an-object")
        val parsed = parseSyncLessons(arr, partition)
        assertEquals(5, parsed.quarantinedCount)
        assertEquals(1, parsed.lessons.size)
        assertEquals(6, parsed.lessons.single().dayOfWeek)
    }

    private fun existingLesson(dayOfWeek: Int, slotIndex: Int, subject: String) =
        LessonEntity(
            id = (dayOfWeek * 100 + slotIndex).toLong(),
            academicYear = 2026,
            timetableTerm = TimetableTerm.FIRST,
            dayOfWeek = dayOfWeek,
            slotIndex = slotIndex,
            mode = LessonMode.WEEKLY,
            weeklySubject = subject,
            weeklyTeacher = "",
            aSubject = subject,
            aTeacher = "",
            bSubject = subject,
            bTeacher = ""
        )

    @Test
    fun allRowsQuarantinedKeepsExistingPartition() {
        // 年度不一致などで全行隔離されても、既存パーティションは消えない。
        val existing = listOf(
            existingLesson(dayOfWeek = 1, slotIndex = 0, subject = "既存の数学"),
            existingLesson(dayOfWeek = 6, slotIndex = 0, subject = "既存の土曜授業")
        )
        val parsed = parseSyncLessons(
            JSONArray()
                .put(row(dayOfWeek = 1, slotIndex = 0, academicYear = 2025))
                .put(row(dayOfWeek = 6, slotIndex = 0, academicYear = 2025)),
            partition
        )
        assertEquals(2, parsed.quarantinedCount)
        val stored = mergeImportedLessonsPreservingExistingOnQuarantine(
            existing = existing,
            imported = parsed.lessons,
            quarantinedCount = parsed.quarantinedCount
        )
        assertEquals(
            listOf("既存の数学", "既存の土曜授業"),
            stored.map { it.weeklySubject }
        )
    }

    @Test
    fun partialQuarantineKeepsRowsNotOverwrittenByValidRows() {
        val existing = listOf(
            existingLesson(dayOfWeek = 1, slotIndex = 0, subject = "旧・数学"),
            existingLesson(dayOfWeek = 2, slotIndex = 0, subject = "保持される英語")
        )
        val parsed = parseSyncLessons(
            JSONArray()
                .put(row(dayOfWeek = 1, slotIndex = 0, subject = "新・数学"))
                .put(row(dayOfWeek = 7, slotIndex = 0, subject = "不正な日曜行")),
            partition
        )
        assertEquals(1, parsed.quarantinedCount)
        val stored = mergeImportedLessonsPreservingExistingOnQuarantine(
            existing = existing,
            imported = parsed.lessons,
            quarantinedCount = parsed.quarantinedCount
        )
        // 正常行は上書きし、ペイロードに無い既存行は削除とみなさず保持する。
        assertEquals(
            mapOf(1 to "新・数学", 2 to "保持される英語"),
            stored.associate { it.dayOfWeek to it.weeklySubject }
        )
    }

    @Test
    fun noQuarantineReflectsDeletions() {
        // 隔離が無ければ従来どおり全置換で、行が無いことは削除として反映される。
        val existing = listOf(
            existingLesson(dayOfWeek = 1, slotIndex = 0, subject = "数学"),
            existingLesson(dayOfWeek = 2, slotIndex = 0, subject = "削除される英語")
        )
        val parsed = parseSyncLessons(
            JSONArray().put(row(dayOfWeek = 1, slotIndex = 0, subject = "数学")),
            partition
        )
        assertEquals(0, parsed.quarantinedCount)
        val stored = mergeImportedLessonsPreservingExistingOnQuarantine(
            existing = existing,
            imported = parsed.lessons,
            quarantinedCount = parsed.quarantinedCount
        )
        assertEquals(listOf(1), stored.map { it.dayOfWeek })
    }

    @Test
    fun parsingSamePayloadTwiceIsIdempotent() {
        val arr = JSONArray()
            .put(row(dayOfWeek = 6, slotIndex = 0))
            .put(row(dayOfWeek = 7, slotIndex = 0))
        val first = parseSyncLessons(arr, partition)
        val second = parseSyncLessons(JSONArray(arr.toString()), partition)
        assertEquals(first.quarantinedCount, second.quarantinedCount)
        assertEquals(
            first.lessons.map { Triple(it.dayOfWeek, it.slotIndex, it.weeklySubject) },
            second.lessons.map { Triple(it.dayOfWeek, it.slotIndex, it.weeklySubject) }
        )
    }
}
