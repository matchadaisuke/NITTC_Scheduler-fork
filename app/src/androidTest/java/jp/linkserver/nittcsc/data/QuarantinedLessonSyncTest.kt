package jp.linkserver.nittcsc.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.linkserver.nittcsc.logic.TimetableTerm
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 不正行隔離でパーティションが全消しになり、空の時間割が他端末へ
 * 伝播しないことの回帰テスト（PDCA Check A [高]1）。
 */
@RunWith(AndroidJUnit4::class)
class QuarantinedLessonSyncTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: SchedulerRepository
    private lateinit var transfer: SchedulerDataTransfer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = SchedulerRepository(database, UiDesignPreferences(context))
        transfer = SchedulerDataTransfer(repository, database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun existingLesson(dayOfWeek: Int, slotIndex: Int, subject: String) =
        LessonEntity(
            academicYear = 2026,
            timetableTerm = TimetableTerm.SECOND,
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

    private fun lessonJson(
        dayOfWeek: Int,
        slotIndex: Int,
        subject: String,
        academicYear: Int = 2026
    ): JSONObject = JSONObject()
        .put("academicYear", academicYear)
        .put("timetableTerm", TimetableTerm.SECOND.name)
        .put("dayOfWeek", dayOfWeek)
        .put("slotIndex", slotIndex)
        .put("mode", LessonMode.WEEKLY.name)
        .put("weeklySubject", subject)
        .put("weeklyTeacher", "")
        .put("aSubject", subject)
        .put("aTeacher", "")
        .put("bSubject", subject)
        .put("bTeacher", "")

    private fun payload(lessons: JSONArray): JSONObject = JSONObject()
        .put("syncProtocolVersion", CURRENT_SYNC_PROTOCOL_VERSION)
        .put(SECOND_TERM_START_SYNC_KEY, "10-1")
        .put(LessonSyncPartition(2026, TimetableTerm.SECOND).datasetKey, lessons)

    private suspend fun seedExisting() {
        val dao = database.schedulerDao()
        dao.upsertLesson(existingLesson(dayOfWeek = 1, slotIndex = 0, subject = "既存の数学"))
        dao.upsertLesson(existingLesson(dayOfWeek = 6, slotIndex = 0, subject = "既存の土曜授業"))
    }

    @Test
    fun allRowsQuarantinedByYearMismatchKeepsExistingPartition() = runBlocking {
        seedExisting()
        val quarantined = transfer.applySyncPayload(
            payload(
                JSONArray()
                    .put(lessonJson(dayOfWeek = 1, slotIndex = 0, subject = "旧年度", academicYear = 2025))
                    .put(lessonJson(dayOfWeek = 6, slotIndex = 0, subject = "旧年度土曜", academicYear = 2025))
            )
        )
        assertEquals(2, quarantined)
        val stored = database.schedulerDao().getLessonsOnce()
        assertEquals(
            mapOf(1 to "既存の数学", 6 to "既存の土曜授業"),
            stored.associate { it.dayOfWeek to it.weeklySubject }
        )
    }

    @Test
    fun partialQuarantineOverwritesValidRowAndKeepsOthers() = runBlocking {
        seedExisting()
        val quarantined = transfer.applySyncPayload(
            payload(
                JSONArray()
                    .put(lessonJson(dayOfWeek = 1, slotIndex = 0, subject = "新しい数学"))
                    .put(lessonJson(dayOfWeek = 7, slotIndex = 0, subject = "不正な日曜行"))
            )
        )
        assertEquals(1, quarantined)
        val stored = database.schedulerDao().getLessonsOnce()
        assertEquals(
            mapOf(1 to "新しい数学", 6 to "既存の土曜授業"),
            stored.associate { it.dayOfWeek to it.weeklySubject }
        )
    }

    @Test
    fun snapshotImportWithAllInvalidLessonsKeepsExistingRows() = runBlocking {
        seedExisting()
        // 旧export版(19)のスナップショットでも読み込め、全行不正なら既存を保持する。
        val snapshot = JSONObject()
            .put("version", 19)
            .put("schema", "nittc-scheduler")
            .put(
                "lessons",
                JSONArray()
                    .put(lessonJson(dayOfWeek = 7, slotIndex = 0, subject = "不正な日曜行"))
                    .put(lessonJson(dayOfWeek = 1, slotIndex = 99, subject = "不正な時限"))
            )
        transfer.importAllData(snapshot.toString())
        val stored = database.schedulerDao().getLessonsOnce()
        assertEquals(
            mapOf(1 to "既存の数学", 6 to "既存の土曜授業"),
            stored.associate { it.dayOfWeek to it.weeklySubject }
        )
    }
}
