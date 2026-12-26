package jp.linkserver.nittcsc.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同一内容判定（実装B）の回帰テスト。
 *
 * 取り込み（import / applySyncPayload）で正規化される表現差や、発行元だけが
 * 違う calendarAutomation を「別内容」と判定すると、取り込み直後の誤dirtyで
 * 再アップロードし相手端末と無限ピンポンする。逆に本物の差分（削除・値変更）を
 * 同一と判定すると dirty が消えて更新が失われるため、両方向を固定する。
 */
class SyncContentCanonicalTest {

    private fun same(local: String, remote: String): Boolean =
        isSameSyncContent(JSONObject(local), remote)

    @Test
    fun arrayOrderDoesNotAffectSameness() {
        val local = """{"version":20,"tasks":[
            {"subject":"数学","title":"宿題","dueDate":"2026-12-20","createdDate":"2026-12-01"},
            {"subject":"英語","title":"単語","dueDate":"2026-12-20","createdDate":"2026-12-01"}
        ]}"""
        val remote = """{"version":20,"tasks":[
            {"subject":"英語","title":"単語","dueDate":"2026-12-20","createdDate":"2026-12-01"},
            {"subject":"数学","title":"宿題","dueDate":"2026-12-20","createdDate":"2026-12-01"}
        ]}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun emptyBlankAndNullOptionalFieldsEqualMissingKey() {
        val local = """{"version":20,"tasks":[
            {"subject":"数学","title":"宿題","teacher":"","description":"  ",
             "dueDate":"2026-12-20","createdDate":"2026-12-01","completedDate":null}
        ],"lessons":[
            {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":0,
             "mode":"WEEKLY","weeklySubject":"数学","weeklyTeacher":"","weeklyLocation":"",
             "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""}
        ]}"""
        val remote = """{"version":20,"tasks":[
            {"subject":"数学","title":"宿題",
             "dueDate":"2026-12-20","createdDate":"2026-12-01"}
        ],"lessons":[
            {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":0,
             "mode":"WEEKLY","weeklySubject":"数学","weeklyTeacher":"",
             "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""}
        ]}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun importDefaultsEqualExplicitDefaultValues() {
        // 取り込み時に既定値が補われ、再exportで明示される項目。
        val local = """{"version":20,"tasks":[
            {"subject":"数学","title":"宿題","dueDate":"2026-12-20","createdDate":"2026-12-01",
             "dueHour":23,"dueMinute":59,"isCompleted":false,"priority":0,
             "useTeacherMatching":false,"reminderEnabled":false,
             "reminderHour":20,"reminderMinute":0}
        ],"lessons":[
            {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":0,
             "mode":"WEEKLY","weeklySubject":"数学","weeklyTeacher":"",
             "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""}
        ]}"""
        val remote = """{"version":20,"tasks":[
            {"subject":"数学","title":"宿題","dueDate":"2026-12-20","createdDate":"2026-12-01"}
        ],"lessons":[
            {"academicYear":2026,"dayOfWeek":1,"slotIndex":0,"weeklySubject":"数学"}
        ]}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun settingsDefaultsAndDeviceLocalKeysDoNotAffectSameness() {
        val local = """{"version":20,"settings":{
            "termStart":"2026-04-01","termEnd":"2027-03-31","activeAcademicYear":2026,
            "periodsPerDay":4,"periodDurationMin":90,"useKosenMode":true,
            "periodLabelStyle":"PAIR_KOSHI","enableLessonNotes":true,
            "addTasksToCalendar":true,"syncLessonsToCalendar":true,
            "lessonCalendarSyncStart":"2026-04-01","hfToken":"secret"
        }}"""
        val remote = """{"version":20,"settings":{
            "termStart":"2026-04-01","termEnd":"2027-03-31","activeAcademicYear":2026,
            "addTasksToCalendar":false
        }}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun importTrimmingAndDroppedRowsDoNotAffectSameness() {
        val local = """{"version":20,
            "changedLessons":[{"date":"2026-12-21","slotIndex":0,"subject":"数学",
                "teacher":"田中","createdAt":100}],
            "lessonNotes":[{"date":"2026-12-21","slotIndex":1,"text":"メモ","updatedAt":100}],
            "lessonNotificationExclusions":[
                {"subject":"数学","matchTeacher":false,"createdAt":100}]
        }"""
        val remote = """{"version":20,
            "changedLessons":[
                {"date":"2026-12-21","slotIndex":0,"subject":" 数学 ","teacher":" 田中 ",
                 "location":" ","createdAt":100},
                {"date":"2026-12-21","slotIndex":2,"subject":"  ","teacher":"","createdAt":100}
            ],
            "lessonNotes":[
                {"date":"2026-12-21","slotIndex":1,"text":" メモ ","updatedAt":100},
                {"date":"2026-12-21","slotIndex":3,"text":" ","updatedAt":100}
            ],
            "lessonNotificationExclusions":[
                {"subject":" 数学 ","teacher":" ","matchTeacher":false,"createdAt":100},
                {"subject":" ","matchTeacher":true,"createdAt":100}
            ]
        }"""
        assertTrue(same(local, remote))
    }

    @Test
    fun rowsFilledByImportNormalizationEqualMissingRows() {
        // ensureLessonRows が足す空行と、syncDayTypes が足す A 既定行。
        val local = """{"version":20,
            "lessons":[
                {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":0,
                 "mode":"WEEKLY","weeklySubject":"数学","weeklyTeacher":"",
                 "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""},
                {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":1,
                 "mode":"WEEKLY","weeklySubject":"","weeklyTeacher":"",
                 "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""}
            ],
            "dayTypes":[
                {"date":"2026-12-21","dayType":"B"},
                {"date":"2026-12-22","dayType":"A"}
            ]
        }"""
        val remote = """{"version":20,
            "lessons":[
                {"academicYear":2026,"timetableTerm":"FIRST","dayOfWeek":1,"slotIndex":0,
                 "mode":"WEEKLY","weeklySubject":"数学","weeklyTeacher":"",
                 "aSubject":"","aTeacher":"","bSubject":"","bTeacher":""}
            ],
            "dayTypes":[{"date":"2026-12-21","dayType":"B"}]
        }"""
        assertTrue(same(local, remote))
    }

    @Test
    fun calendarAutomationPublisherDifferenceDoesNotAffectSameness() {
        val local = """{"version":20,"calendarAutomation":{
            "sourceDeviceId":"device-a","generatedAt":1000,"dayReadable":true,
            "daySignals":"20000:S,20001:H","dayRangeStart":"2026-12-21",
            "dayRangeEnd":"2026-12-22","scheduleDate":"2026-12-21",
            "scheduleKind":"MATCHED","schedulePresetId":"",
            "dayDecisionIssued":true,"scheduleDecisionIssued":true
        }}"""
        val remote = """{"version":20,"calendarAutomation":{
            "sourceDeviceId":"device-b","generatedAt":1000,"dayReadable":true,
            "daySignals":"20001:H,20000:S","dayRangeStart":"2026-12-21",
            "dayRangeEnd":"2026-12-22","scheduleDate":"2026-12-21",
            "scheduleKind":"MATCHED"
        }}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun emptyCalendarAutomationEqualsMissingKey() {
        assertTrue(same(
            """{"version":20,"calendarAutomation":{}}""",
            """{"version":20}"""
        ))
        assertTrue(same(
            """{"version":20,"calendarAutomation":{
                "sourceDeviceId":"","generatedAt":0,"dayReadable":false,
                "daySignals":"","dayDecisionIssued":false,
                "scheduleDecisionIssued":false}}""",
            """{"version":20}"""
        ))
    }

    @Test
    fun embeddedJsonStringKeyOrderDoesNotAffectSameness() {
        val local = JSONObject().put("version", 20).put(
            "settings",
            JSONObject()
                .put("termStart", "2026-04-01").put("termEnd", "2027-03-31")
                .put("schedulePresetsJson", """[{"id":"p1","name":"通常","periodsPerDay":4}]""")
                .put("lessonNotificationConfigJson", "")
        )
        val remote = JSONObject().put("version", 20).put(
            "settings",
            JSONObject()
                .put("termStart", "2026-04-01").put("termEnd", "2027-03-31")
                .put("schedulePresetsJson", """[ { "periodsPerDay" : 4, "name" : "通常", "id" : "p1" } ]""")
                .put("lessonNotificationConfigJson", "{}")
        ).toString()
        assertTrue(isSameSyncContent(local, remote))
    }

    @Test
    fun numericRepresentationDoesNotAffectSameness() {
        assertTrue(same(
            """{"version":20,"tasks":[{"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01","priority":1}]}""",
            """{"version":20.0,"tasks":[{"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01","priority":1.0}]}"""
        ))
    }

    @Test
    fun duplicatePrimaryKeyRowsResolveToLastRow() {
        val local = """{"version":20,"dayTypes":[{"date":"2026-12-21","dayType":"B"}]}"""
        val remote = """{"version":20,"dayTypes":[
            {"date":"2026-12-21","dayType":"A"},
            {"date":"2026-12-21","dayType":"B"}
        ]}"""
        assertTrue(same(local, remote))
    }

    @Test
    fun genuineDifferencesAreNotSame() {
        // 値変更
        assertFalse(same(
            """{"version":20,"tasks":[{"subject":"数学","title":"宿題2",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}""",
            """{"version":20,"tasks":[{"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}"""
        ))
        // 全削除（空配列）はキー欠落（送らない・保持する）と同一ではない。
        assertFalse(same(
            """{"version":20,"tasks":[]}""",
            """{"version":20}"""
        ))
        assertFalse(same(
            """{"version":20,"tasks":[]}""",
            """{"version":20,"tasks":[{"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}"""
        ))
        // B / 休日は既定行ではないので、欠落と同一にしない。
        assertFalse(same(
            """{"version":20,"dayTypes":[{"date":"2026-12-21","dayType":"B"}]}""",
            """{"version":20,"dayTypes":[]}"""
        ))
        assertFalse(same(
            """{"version":20,"dayTypes":[{"date":"2026-12-21","dayType":"HOLIDAY"}]}""",
            """{"version":20,"dayTypes":[]}"""
        ))
        // 同一内容の課題が2件あること自体は差分（重複を潰さない）。
        val task = """{"subject":"数学","title":"宿題","dueDate":"2026-12-20",
            "createdDate":"2026-12-01"}"""
        assertFalse(same(
            """{"version":20,"tasks":[$task,$task]}""",
            """{"version":20,"tasks":[$task]}"""
        ))
        // calendarAutomation の鮮度（generatedAt）差は再発行として送る。
        assertFalse(same(
            """{"version":20,"calendarAutomation":{"sourceDeviceId":"a",
                "generatedAt":2000,"dayReadable":true,"daySignals":"20000:S"}}""",
            """{"version":20,"calendarAutomation":{"sourceDeviceId":"a",
                "generatedAt":1000,"dayReadable":true,"daySignals":"20000:S"}}"""
        ))
        // 非既定の設定値差
        assertFalse(same(
            """{"version":20,"settings":{"termStart":"2026-04-01",
                "termEnd":"2027-03-31","periodsPerDay":5}}""",
            """{"version":20,"settings":{"termStart":"2026-04-01",
                "termEnd":"2027-03-31","periodsPerDay":4}}"""
        ))
    }

    @Test
    fun deviceLocalLessonIdDoesNotAffectSameness() {
        // lessonId は端末ローカルな行ID。端末ごとに値が違っても同一内容。
        assertTrue(same(
            """{"version":20,"tasks":[{"lessonId":42,"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}""",
            """{"version":20,"tasks":[{"lessonId":7,"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}"""
        ))
    }

    private fun syncPayload(
        deviceId: String,
        tasksUpdatedAt: Long,
        taskTitle: String = "宿題",
        excluded: String = "[]",
    ): JSONObject = JSONObject(
        """{"syncProtocolVersion":7,"secondTermStart":"10-1",
            "device":{"deviceId":"$deviceId","deviceName":"端末$deviceId"},
            "excludedDatasets":$excluded,
            "metadata":{"tasks":{"updatedAt":$tasksUpdatedAt,
                "updatedByDeviceId":"$deviceId"}},
            "tasks":[{"subject":"数学","title":"$taskTitle",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}],
            "calendarAutomation":{}}"""
    )

    @Test
    fun envelopeSamenessIgnoresPublisherAndLocalSelection() {
        val snapshot = """{"version":20,"tasks":[{"subject":"数学","title":"宿題",
            "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}"""
        assertTrue(isSameSyncEnvelopeContent(
            localPayload = JSONObject(snapshot),
            localSyncPayload = syncPayload("device-a", tasksUpdatedAt = 100),
            remotePayload = snapshot,
            remoteSyncPayload = syncPayload(
                "device-b", tasksUpdatedAt = 100, excluded = """["plans"]"""
            ),
        ))
    }

    @Test
    fun envelopeSamenessDetectsSyncPayloadOnlyDifferences() {
        val snapshot = """{"version":20,"tasks":[{"subject":"数学","title":"宿題",
            "dueDate":"2026-12-20","createdDate":"2026-12-01"}]}"""
        // スナップショット同一でも、メタ時刻が進んでいれば送る。
        assertFalse(isSameSyncEnvelopeContent(
            localPayload = JSONObject(snapshot),
            localSyncPayload = syncPayload("device-a", tasksUpdatedAt = 200),
            remotePayload = snapshot,
            remoteSyncPayload = syncPayload("device-b", tasksUpdatedAt = 100),
        ))
        // スナップショット同一でも、syncPayload のデータセット差があれば送る。
        assertFalse(isSameSyncEnvelopeContent(
            localPayload = JSONObject(snapshot),
            localSyncPayload = syncPayload("device-a", 100, taskTitle = "宿題2"),
            remotePayload = snapshot,
            remoteSyncPayload = syncPayload("device-b", tasksUpdatedAt = 100),
        ))
        // リモートに syncPayload が無ければ、形式回復のため送る。
        assertFalse(isSameSyncEnvelopeContent(
            localPayload = JSONObject(snapshot),
            localSyncPayload = syncPayload("device-a", tasksUpdatedAt = 100),
            remotePayload = snapshot,
            remoteSyncPayload = null,
        ))
    }

    @Test
    fun datasetSamenessUsesSameNormalization() {
        assertTrue(isSameSyncDatasetContent(
            "calendarAutomation",
            JSONObject("""{"sourceDeviceId":"a","generatedAt":1000,
                "dayReadable":true,"daySignals":"20001:H,20000:S"}"""),
            JSONObject("""{"sourceDeviceId":"b","generatedAt":1000,
                "dayReadable":true,"daySignals":"20000:S,20001:H"}"""),
        ))
        assertTrue(isSameSyncDatasetContent(
            "tasks",
            JSONArray("""[{"subject":"数学","title":"宿題","teacher":"",
                "dueDate":"2026-12-20","createdDate":"2026-12-01","dueHour":23}]"""),
            JSONArray("""[{"subject":"数学","title":"宿題",
                "dueDate":"2026-12-20","createdDate":"2026-12-01"}]"""),
        ))
        // 空配列（全削除）とキー欠落は同一ではない。
        assertFalse(isSameSyncDatasetContent("tasks", JSONArray(), null))
        assertTrue(isSameSyncDatasetContent("calendarAutomation", JSONObject(), null))
    }

    @Test
    fun datasetContentHashIgnoresKeyOrderAndDefaults() {
        val received = JSONObject(
            """{"periodsPerDay":4,"termStart":"2026-04-01","termEnd":"2027-03-31"}"""
        )
        val reExported = JSONObject(
            """{"termEnd":"2027-03-31","termStart":"2026-04-01",
                "periodsPerDay":4,"useKosenMode":true,"enableLessonNotes":true}"""
        )
        assertEquals(
            syncDatasetContentHash("settings", received),
            syncDatasetContentHash("settings", reExported),
        )
        assertNotEquals(
            syncDatasetContentHash("settings", received),
            syncDatasetContentHash(
                "settings",
                JSONObject(received.toString()).put("periodsPerDay", 5),
            ),
        )
    }

    @Test
    fun legacyContentHashIsDetectedForMigration() {
        // 旧形式: JSONObject.toString().hashCode() の10進文字列
        assertEquals(true, isLegacySyncDatasetContentHash("123456789"))
        assertEquals(true, isLegacySyncDatasetContentHash("-987654321"))
        assertEquals(true, isLegacySyncDatasetContentHash(""))
        // 新形式: 64桁小文字hex
        assertEquals(false, isLegacySyncDatasetContentHash(syncDatasetContentHash("settings", JSONObject())))
        assertEquals(false, isLegacySyncDatasetContentHash(null))
    }
}
