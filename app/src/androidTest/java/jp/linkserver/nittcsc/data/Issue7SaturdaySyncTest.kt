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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #7「同期の失敗」（エラー文言「時間割の曜日・時限が不正です」）の回帰テスト。
 *
 * 土曜授業（dayOfWeek = 6）の時間割を含む同期ペイロードが、
 * 曜日範囲チェックで弾かれて同期全体が失敗しないことを確認する。
 * 修正前はこのテストが IllegalArgumentException で失敗する（Red）。
 * 逆に本当に不正な曜日・時限の行は隔離され（戻り値の隔離件数で確認）、
 * 同じペイロード内の正常行は保持されることも確認する。
 * 全行を黙って捨てる退行や、例外で全体を止める退行では失敗する。
 */
@RunWith(AndroidJUnit4::class)
class Issue7SaturdaySyncTest {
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

    private fun lessonJson(dayOfWeek: Int, slotIndex: Int, subject: String): JSONObject =
        JSONObject()
            .put("academicYear", 2026)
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

    @Test
    fun saturdayLessonSyncPayloadIsAccepted() = runBlocking {
        val quarantined = transfer.applySyncPayload(
            payload(
                JSONArray()
                    .put(lessonJson(dayOfWeek = 5, slotIndex = 0, subject = "金曜の授業"))
                    .put(lessonJson(dayOfWeek = 6, slotIndex = 0, subject = "土曜の授業"))
            )
        )
        // 土曜行は正当なので隔離は0件。
        assertEquals(0, quarantined)
        val imported = database.schedulerDao().getLessonsOnce()
        assertEquals(setOf(5, 6), imported.map { it.dayOfWeek }.toSet())
        assertEquals(
            "土曜の授業",
            imported.single { it.dayOfWeek == 6 }.weeklySubject
        )
    }

    @Test
    fun invalidDayOrSlotRowsAreQuarantinedAndValidRowIsKept() = runBlocking {
        // 不正行があっても例外で全体を止めず、隔離件数を返すのが現行仕様。
        val quarantined = transfer.applySyncPayload(
            payload(
                JSONArray()
                    .put(lessonJson(dayOfWeek = 0, slotIndex = 0, subject = "不正な曜日"))
                    .put(lessonJson(dayOfWeek = 1, slotIndex = 99, subject = "不正な時限"))
                    .put(lessonJson(dayOfWeek = 6, slotIndex = 1, subject = "正常な土曜の授業"))
            )
        )
        assertEquals(2, quarantined)
        // 不正行はDBに入らず、正常行だけが保持される。
        val imported = database.schedulerDao().getLessonsOnce()
        assertEquals(1, imported.size)
        assertEquals(6, imported.single().dayOfWeek)
        assertEquals(1, imported.single().slotIndex)
        assertEquals("正常な土曜の授業", imported.single().weeklySubject)
        assertTrue(imported.none { it.dayOfWeek !in 1..6 || it.slotIndex !in 0..11 })
    }
}
