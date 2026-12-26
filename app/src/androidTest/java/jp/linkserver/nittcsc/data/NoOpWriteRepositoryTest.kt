package jp.linkserver.nittcsc.data

import android.content.Context
import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import jp.linkserver.nittcsc.logic.ExportRange
import jp.linkserver.nittcsc.logic.TimetableTerm
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 誤 dirty 回帰テスト: 起動・復帰・同一内容の保存で、同期監視テーブルへの
 * 書き込み（Room 無効化通知）が発生しないこと。無効化通知は
 * CloudFileSyncManager で local dirty 化＋dirtyAt 前進になるため、
 * ここで通知が出る＝起動のたびに dirtyAt が進む不具合の再発。
 */
@RunWith(AndroidJUnit4::class)
class NoOpWriteRepositoryTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: SchedulerDao
    private lateinit var repository: SchedulerRepository
    private val invalidated = CopyOnWriteArrayList<Set<String>>()

    // CloudFileSyncManager が dirty 化の対象にする監視テーブル。
    private val watchedTables = arrayOf(
        "settings", "day_types", "long_breaks", "lessons",
        "cancelled_lessons", "changed_lessons", "lesson_notes",
        "exam_day_schedules", "exam_lessons",
        "lesson_notification_exclusions", "tasks", "plans"
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            // 無効化通知を同期配送にして、書き込み直後に判定できるようにする。
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        dao = database.schedulerDao()
        repository = SchedulerRepository(database, UiDesignPreferences(context))
        database.invalidationTracker.addObserver(
            object : InvalidationTracker.Observer(watchedTables) {
                override fun onInvalidated(tables: Set<String>) {
                    invalidated += tables
                }
            }
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun clearEvents() {
        // 遅れて届く通知を取りこぼさないよう少し待ってから消す。
        Thread.sleep(100)
        invalidated.clear()
    }

    private fun assertNoWrites(what: String) {
        Thread.sleep(100)
        assertTrue("$what で書き込みが発生した: $invalidated", invalidated.isEmpty())
    }

    @Test
    fun startupAndResumePathsWriteNothingWhenUnchanged() = runBlocking {
        val today = LocalDate.of(2026, 11, 2)
        repository.initialize(today)
        val metaBefore = dao.getAllSyncDatasetMeta()
            .associate { it.datasetKey to it.lastUpdatedAt }

        clearEvents()
        // 起動（ViewModel init）と復帰（MainActivity onResume）の再実行。
        repository.initialize(today)
        assertFalse(repository.refreshAcademicYear(today))
        assertFalse(repository.syncDayTypes())
        repository.generateLessons(ExportRange.ThisWeek, today)
        assertNoWrites("initialize/refreshAcademicYear/syncDayTypes/generateLessons")

        val metaAfter = dao.getAllSyncDatasetMeta()
            .associate { it.datasetKey to it.lastUpdatedAt }
        assertEquals(metaBefore, metaAfter)
    }

    @Test
    fun sameValueWritesDoNotInvalidate() = runBlocking {
        val today = LocalDate.of(2026, 11, 2)
        repository.initialize(today)
        val settings = checkNotNull(dao.getSettings())
        val dayType = checkNotNull(dao.getDayType(LocalDate.of(2026, 11, 2)))
        repository.upsertLesson(
            2026, TimetableTerm.FIRST, 1, 0,
            LessonDraft(weeklySubject = "数学", weeklyTeacher = "山田")
        )
        val task = repository.upsertTask(
            TaskEntity(
                subject = "数学", title = "宿題",
                dueDate = today, createdDate = today
            )
        )
        val examSchedule = ExamDayScheduleEntity(date = today, examName = "中間")
        val examLesson = ExamLessonEntity(
            date = today, slotIndex = 0,
            startHour = 9, startMinute = 0, endHour = 9, endMinute = 50,
            subject = "数学"
        )
        repository.saveExamDaySchedule(examSchedule, listOf(examLesson))
        repository.upsertLessonNotificationExclusion("数学", "山田", matchTeacher = true)

        clearEvents()
        repository.toggleDrawerNavigation(settings.useDrawerNavigation)
        repository.toggleSaturdayClasses(settings.enableSaturdayClasses)
        repository.upsertDayType(dayType.date, dayType.dayType)
        repository.upsertLesson(
            2026, TimetableTerm.FIRST, 1, 0,
            LessonDraft(weeklySubject = "数学", weeklyTeacher = "山田")
        )
        repository.setLessonCancelled(today, 0, cancelled = false)
        repository.deleteChangedLesson(today, 0)
        repository.deleteLessonNote(today, 0)
        repository.upsertLessonNote(today, 0, "   ")
        // updatedAt だけが違う再保存。
        val savedAgain = repository.upsertTask(task.copy(updatedAt = task.updatedAt + 10_000))
        assertEquals(task.updatedAt, savedAgain.updatedAt)
        repository.markTaskAsIncomplete(task.id)
        repository.deleteTask(task.id + 999)
        repository.saveExamDaySchedule(
            examSchedule.copy(updatedAt = examSchedule.updatedAt + 10_000),
            listOf(examLesson.copy(updatedAt = examLesson.updatedAt + 10_000))
        )
        repository.upsertLessonNotificationExclusion("数学", "山田", matchTeacher = true)
        repository.deleteLessonNotificationExclusion(999_999)
        assertNoWrites("同一内容の保存")
    }

    @Test
    fun realChangesStillWrite() = runBlocking {
        val today = LocalDate.of(2026, 11, 2)
        repository.initialize(today)
        val settings = checkNotNull(dao.getSettings())

        clearEvents()
        repository.toggleDrawerNavigation(!settings.useDrawerNavigation)
        Thread.sleep(100)
        assertTrue(invalidated.any { "settings" in it })

        // 自動休日（日曜）を手で A 日に崩すと syncDayTypes が実際に直す。
        val sunday = LocalDate.of(2026, 11, 1)
        dao.upsertDayType(DayTypeEntity(sunday, DayType.A))
        clearEvents()
        assertTrue(repository.syncDayTypes())
        Thread.sleep(100)
        assertTrue(invalidated.any { "day_types" in it })
        assertEquals(DayType.HOLIDAY, dao.getDayType(sunday)?.dayType)
    }
}
