package jp.linkserver.nittcsc.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCategoryPreferencesTest {
    @Test
    fun datasetKeysMapToCategories() {
        assertEquals(SyncCategory.TIMETABLE, SyncCategory.fromDatasetKey("lessons"))
        assertEquals(SyncCategory.TIMETABLE, SyncCategory.fromDatasetKey("lessons/2026/FIRST"))
        assertEquals(SyncCategory.DAY_TYPES, SyncCategory.fromDatasetKey("dayTypes"))
        assertEquals(SyncCategory.LESSON_CHANGES, SyncCategory.fromDatasetKey("cancelledLessons"))
        assertEquals(SyncCategory.LESSON_CHANGES, SyncCategory.fromDatasetKey("changedLessons"))
        assertEquals(SyncCategory.SETTINGS, SyncCategory.fromDatasetKey("settings"))
        assertEquals(
            SyncCategory.NOTIFICATION_EXCLUSIONS,
            SyncCategory.fromDatasetKey("lessonNotificationExclusions")
        )
        assertEquals(
            SyncCategory.CALENDAR_AUTOMATION,
            SyncCategory.fromDatasetKey("calendarAutomation")
        )
        assertNull(SyncCategory.fromDatasetKey("unknownFutureDataset"))
    }

    @Test
    fun preferenceKeysAndDatasetKeysAreUnique() {
        val preferenceKeys = SyncCategory.entries.map { it.preferenceKey }
        assertEquals(preferenceKeys.size, preferenceKeys.toSet().size)
        val datasetKeys = SyncCategory.entries.flatMap { it.datasetKeys }
        assertEquals(datasetKeys.size, datasetKeys.toSet().size)
        assertTrue(SyncCategory.entries.all { it.datasetKeys.isNotEmpty() })
    }
}
