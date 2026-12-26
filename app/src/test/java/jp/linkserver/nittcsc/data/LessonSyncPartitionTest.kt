package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.logic.TimetableTerm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LessonSyncPartitionTest {
    @Test
    fun `partition keys distinguish academic years and terms`() {
        val first = LessonSyncPartition(2026, TimetableTerm.FIRST).datasetKey
        val second = LessonSyncPartition(2026, TimetableTerm.SECOND).datasetKey
        val nextYear = LessonSyncPartition(2027, TimetableTerm.FIRST).datasetKey
        assertEquals("lessons/2026/FIRST", first)
        assertEquals(LessonSyncPartition(2026, TimetableTerm.SECOND), lessonSyncPartition(second))
        assertEquals(LessonSyncPartition(2027, TimetableTerm.FIRST), lessonSyncPartition(nextYear))
        assertNull(lessonSyncPartition("lessons/2026/THIRD"))
        assertNull(lessonSyncPartition("lessons"))
    }

    private fun payload(
        secondTermStart: String,
        excluded: List<String> = emptyList(),
        withSettings: Boolean = false
    ): JSONObject = JSONObject().apply {
        put(SECOND_TERM_START_SYNC_KEY, secondTermStart)
        if (excluded.isNotEmpty()) put("excludedDatasets", JSONArray(excluded))
        if (withSettings) put(SchedulerRepository.DATASET_SETTINGS, JSONObject())
    }

    @Test
    fun `second term start mismatch is exempt when settings or lessons are excluded`() {
        // 適用側（applySyncPayload）も同じ述語で免除する。ここがずれると
        // マージは通るのに適用で全ロールバックする恒常失敗になる。
        assertTrue(
            isSecondTermStartMismatchExempt(
                excludedDatasets = setOf(SchedulerRepository.DATASET_SETTINGS),
                settingsCarried = false
            )
        )
        assertTrue(
            isSecondTermStartMismatchExempt(
                excludedDatasets = setOf(SchedulerRepository.DATASET_LESSONS),
                settingsCarried = false
            )
        )
        assertTrue(
            isSecondTermStartMismatchExempt(
                excludedDatasets = emptySet(),
                settingsCarried = true
            )
        )
        assertFalse(
            isSecondTermStartMismatchExempt(
                excludedDatasets = setOf(SchedulerRepository.DATASET_TASKS),
                settingsCarried = false
            )
        )
    }

    @Test
    fun `merge check exempts mismatch when either side excludes settings`() {
        // 送信側が settings 無効化（excludedDatasets に明示）
        requireMatchingSecondTermStart(
            payload("10-1"),
            payload("9-15", excluded = listOf(SchedulerRepository.DATASET_SETTINGS))
        )
        // 受信側が settings 無効化
        requireMatchingSecondTermStart(
            payload("10-1", excluded = listOf(SchedulerRepository.DATASET_SETTINGS)),
            payload("9-15")
        )
        // 時間割を同期しない場合
        requireMatchingSecondTermStart(
            payload("10-1"),
            payload("9-15", excluded = listOf(SchedulerRepository.DATASET_LESSONS))
        )
        // settings を運ぶ経路
        requireMatchingSecondTermStart(
            payload("10-1"),
            payload("9-15", withSettings = true)
        )
    }

    @Test
    fun `merge check still requires matching date without exemption`() {
        requireMatchingSecondTermStart(payload("10-1"), payload("10-1"))
        assertThrows(IllegalArgumentException::class.java) {
            requireMatchingSecondTermStart(payload("10-1"), payload("9-15"))
        }
    }
}
