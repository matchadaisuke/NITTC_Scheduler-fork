package jp.linkserver.nittcsc.data

import androidx.room.withTransaction
import jp.linkserver.nittcsc.InternalFeatureFlags
import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.TimetableTerm
import jp.linkserver.nittcsc.logic.importedExamTimetableEnabled
import jp.linkserver.nittcsc.logic.academicYearForDate
import jp.linkserver.nittcsc.sync.SyncCategory
import jp.linkserver.nittcsc.sync.SyncCategoryPreferences
import jp.linkserver.nittcsc.sync.isLegacySyncDatasetContentHash
import jp.linkserver.nittcsc.sync.syncDatasetContentHash
import java.time.DayOfWeek
import java.time.LocalDate

internal class SchedulerDataTransfer(
    private val repository: SchedulerRepository,
    private val db: AppDatabase
) {
    private val dao: SchedulerDao = db.schedulerDao()

    private companion object {
        // 時程プリセットへの calendarPattern / isCalendarDefault 追加に伴い 19 -> 20。
        // calendarAutomation は任意の追加キーで、旧版は未知キーとして無視できる。
        // export version を上げると旧版が MEGA スナップショット自体を読めなくなるため
        // 20 のまま据え置く（同期形式の互換性は SKTTP プロトコル版数で担保する）。
        const val CURRENT_EXPORT_VERSION = 20
        const val MIN_SUPPORTED_IMPORT_VERSION = 1
        const val DATASET_TASKS = SchedulerRepository.DATASET_TASKS
        const val DATASET_PLANS = SchedulerRepository.DATASET_PLANS
        const val DATASET_LESSONS = SchedulerRepository.DATASET_LESSONS
        const val DATASET_DAY_TYPES = SchedulerRepository.DATASET_DAY_TYPES
        const val DATASET_LONG_BREAKS = SchedulerRepository.DATASET_LONG_BREAKS
        const val DATASET_CANCELLED_LESSONS = SchedulerRepository.DATASET_CANCELLED_LESSONS
        const val DATASET_CHANGED_LESSONS = SchedulerRepository.DATASET_CHANGED_LESSONS
        const val DATASET_LESSON_NOTES = SchedulerRepository.DATASET_LESSON_NOTES
        const val DATASET_EXAM_TIMETABLES = SchedulerRepository.DATASET_EXAM_TIMETABLES
        const val DATASET_CALENDAR_AUTOMATION = SchedulerRepository.DATASET_CALENDAR_AUTOMATION
        const val DATASET_SETTINGS = SchedulerRepository.DATASET_SETTINGS
        const val DATASET_NOTIFICATION_EXCLUSIONS =
            SchedulerRepository.DATASET_NOTIFICATION_EXCLUSIONS
        val SYNC_DATASET_KEYS = SchedulerRepository.SYNC_DATASET_KEYS
    }

    /** 同期対象として有効なデータセットか（端末ローカルのカテゴリ選択）。 */
    private fun isDatasetEnabled(datasetKey: String): Boolean {
        val context = repository.appContext ?: return true
        return SyncCategoryPreferences.isDatasetEnabled(context, datasetKey)
    }

    /** 無効化されたカテゴリのデータセットをペイロードから取り除く（キー欠落＝触らない）。 */
    private fun removeDisabledDatasets(root: org.json.JSONObject, snapshotKeys: Boolean) {
        val context = repository.appContext ?: return
        val metadata = root.optJSONObject("metadata")
        for (category in SyncCategory.entries) {
            if (SyncCategoryPreferences.isEnabled(context, category)) continue
            for (key in category.datasetKeys) {
                if (key == DATASET_LESSONS) {
                    root.lessonPartitionKeys().forEach { root.remove(it); metadata?.remove(it) }
                    root.remove("lessons")
                } else if (key == DATASET_EXAM_TIMETABLES && snapshotKeys) {
                    root.remove("examDaySchedules")
                    root.remove("examLessons")
                } else {
                    root.remove(key)
                }
                metadata?.remove(key)
            }
        }
    }

    suspend fun exportAllData(forSync: Boolean = false): String {
        val settings = dao.getSettings()
        val lessons = dao.getLessonsOnce()
        val longBreaks = dao.getLongBreaksOnce()
        val dayTypes = dao.getDayTypesOnce()
        val tasks = dao.getTasksOnce()
        val plans = dao.getPlansOnce()
        val cancelledLessons = dao.getCancelledLessonsOnce()
        val changedLessons = dao.getChangedLessonsOnce()
        val lessonNotes = dao.getLessonNotesOnce()
        val examDaySchedules = dao.getExamDaySchedulesOnce()
        val examLessons = dao.getExamLessonsOnce()
        val lessonNotificationExclusions = dao.getLessonNotificationExclusionsOnce()

        val root = org.json.JSONObject()
        root.put("version", CURRENT_EXPORT_VERSION)
        root.put("exportedAt", LocalDate.now().toString())
        root.put("schema", "nittc-scheduler")

        if (settings != null) {
            val settingsJson = exportedSettingsJson(settings)
            if (forSync) removeDeviceLocalSettings(settingsJson)
            root.put("settings", settingsJson)
        }

        root.put("lessons", org.json.JSONArray().also { arr ->
            lessons.forEach { lesson ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("academicYear", lesson.academicYear)
                    obj.put("timetableTerm", lesson.timetableTerm.name)
                    obj.put("dayOfWeek", lesson.dayOfWeek)
                    obj.put("slotIndex", lesson.slotIndex)
                    obj.put("mode", lesson.mode.name)
                    obj.put("weeklySubject", lesson.weeklySubject)
                    obj.put("weeklyTeacher", lesson.weeklyTeacher)
                    if (lesson.weeklyLocation != null) obj.put("weeklyLocation", lesson.weeklyLocation)
                    obj.put("aSubject", lesson.aSubject)
                    obj.put("aTeacher", lesson.aTeacher)
                    if (lesson.aLocation != null) obj.put("aLocation", lesson.aLocation)
                    obj.put("bSubject", lesson.bSubject)
                    obj.put("bTeacher", lesson.bTeacher)
                    if (lesson.bLocation != null) obj.put("bLocation", lesson.bLocation)
                })
            }
        })

        root.put("longBreaks", org.json.JSONArray().also { arr ->
            longBreaks.forEach { lb ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("name", lb.name)
                    obj.put("startDate", lb.startDate.toString())
                    obj.put("endDate", lb.endDate.toString())
                })
            }
        })

        root.put("dayTypes", org.json.JSONArray().also { arr ->
            dayTypes.forEach { dt ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", dt.date.toString())
                    obj.put("dayType", dt.dayType.name)
                    if (dt.overrideLessonDayOfWeek != null) obj.put("overrideLessonDayOfWeek", dt.overrideLessonDayOfWeek)
                    if (dt.overrideLessonDayType != null) obj.put("overrideLessonDayType", dt.overrideLessonDayType.name)
                    if (dt.holidaySpecialLabel != null) obj.put("holidaySpecialLabel", dt.holidaySpecialLabel.name)
                })
            }
        })

        root.put("tasks", org.json.JSONArray().also { arr ->
            tasks.forEach { task ->
                arr.put(org.json.JSONObject().also { obj ->
                    if (task.lessonId != null) obj.put("lessonId", task.lessonId)
                    obj.put("subject", task.subject)
                    if (task.teacher != null) obj.put("teacher", task.teacher)
                    obj.put("title", task.title)
                    if (task.description != null) obj.put("description", task.description)
                    obj.put("dueDate", task.dueDate.toString())
                    obj.put("dueHour", task.dueHour)
                    obj.put("dueMinute", task.dueMinute)
                    obj.put("isCompleted", task.isCompleted)
                    if (task.completedDate != null) obj.put("completedDate", task.completedDate.toString())
                    obj.put("createdDate", task.createdDate.toString())
                    obj.put("priority", task.priority)
                    obj.put("useTeacherMatching", task.useTeacherMatching)
                    obj.put("reminderEnabled", task.reminderEnabled)
                    if (task.reminderDate != null) obj.put("reminderDate", task.reminderDate.toString())
                    obj.put("reminderHour", task.reminderHour)
                    obj.put("reminderMinute", task.reminderMinute)
                })
            }
        })

        root.put("plans", org.json.JSONArray().also { arr ->
            plans.forEach { plan ->
                arr.put(org.json.JSONObject().also { obj ->
                    if (plan.lessonId != null) obj.put("lessonId", plan.lessonId)
                    obj.put("subject", plan.subject)
                    if (plan.teacher != null) obj.put("teacher", plan.teacher)
                    obj.put("title", plan.title)
                    if (plan.description != null) obj.put("description", plan.description)
                    obj.put("dueDate", plan.dueDate.toString())
                    obj.put("dueHour", plan.dueHour)
                    obj.put("dueMinute", plan.dueMinute)
                    obj.put("isCompleted", plan.isCompleted)
                    if (plan.completedDate != null) obj.put("completedDate", plan.completedDate.toString())
                    obj.put("createdDate", plan.createdDate.toString())
                    obj.put("priority", plan.priority)
                    obj.put("useTeacherMatching", plan.useTeacherMatching)
                    obj.put("reminderEnabled", plan.reminderEnabled)
                    if (plan.reminderDate != null) obj.put("reminderDate", plan.reminderDate.toString())
                    obj.put("reminderHour", plan.reminderHour)
                    obj.put("reminderMinute", plan.reminderMinute)
                })
            }
        })

        root.put("cancelledLessons", org.json.JSONArray().also { arr ->
            cancelledLessons.forEach { cl ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", cl.date.toString())
                    obj.put("slotIndex", cl.slotIndex)
                    obj.put("createdAt", cl.createdAt)
                })
            }
        })

        root.put("changedLessons", org.json.JSONArray().also { arr ->
            changedLessons.forEach { changed ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", changed.date.toString())
                    obj.put("slotIndex", changed.slotIndex)
                    obj.put("subject", changed.subject)
                    obj.put("teacher", changed.teacher)
                    if (changed.location != null) obj.put("location", changed.location)
                    obj.put("createdAt", changed.createdAt)
                })
            }
        })

        root.put("lessonNotes", org.json.JSONArray().also { arr ->
            lessonNotes.forEach { note ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", note.date.toString())
                    obj.put("slotIndex", note.slotIndex)
                    obj.put("text", note.text)
                    obj.put("updatedAt", note.updatedAt)
                })
            }
        })

        root.put("examDaySchedules", org.json.JSONArray().also { arr ->
            examDaySchedules.forEach { schedule ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", schedule.date.toString())
                    obj.put("arrivalHour", schedule.arrivalHour)
                    obj.put("arrivalMinute", schedule.arrivalMinute)
                    obj.put("examName", schedule.examName)
                    obj.put("updatedAt", schedule.updatedAt)
                })
            }
        })

        root.put("examLessons", org.json.JSONArray().also { arr ->
            examLessons.forEach { lesson ->
                arr.put(examLessonToJson(lesson))
            }
        })

        // カレンダー判定結果。同一内容判定（アップロード要否）に含めるため
        // スナップショット側にも載せる。受信側は鮮度・発行元チェックを通す。
        calendarAutomationExportJson()?.let { root.put(DATASET_CALENDAR_AUTOMATION, it) }

        root.put("lessonNotificationExclusions", org.json.JSONArray().also { arr ->
            lessonNotificationExclusions.forEach { exclusion ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("subject", exclusion.subject)
                    if (exclusion.teacher != null) obj.put("teacher", exclusion.teacher)
                    obj.put("matchTeacher", exclusion.matchTeacher)
                    obj.put("createdAt", exclusion.createdAt)
                })
            }
        })

        // 同期用スナップショットでは無効化データセットを送らない。
        // バックアップ用途（forSync=false）は全データを保持する。
        if (forSync) removeDisabledDatasets(root, snapshotKeys = true)
        return root.toString(2)
    }

    /**
     * [includeSettings] は MEGA 同期専用。ローカル/Nearby 同期は設定を移行しない
     * 境界（AGENTS.md）を守るため、既定では settings データセットを含めない。
     */
    suspend fun exportSyncPayload(includeSettings: Boolean = false): org.json.JSONObject {
        val settings = dao.getSettings()
        val lessons = dao.getLessonsOnce()
        val lessonGroups = lessons.groupBy {
            LessonSyncPartition(it.academicYear, it.timetableTerm).datasetKey
        }
        val longBreaks = dao.getLongBreaksOnce()
        val dayTypes = dao.getDayTypesOnce()
        val tasks = dao.getTasksOnce()
        val plans = dao.getPlansOnce()
        val changedLessons = dao.getChangedLessonsOnce()
        val lessonNotes = dao.getLessonNotesOnce()
        val examDaySchedules = dao.getExamDaySchedulesOnce()
        val examLessons = dao.getExamLessonsOnce()
        val profile = dao.getSyncProfile()
        val datasetMetaByKey = dao.getAllSyncDatasetMeta().associateBy { it.datasetKey }
        val lessonPartitionKeys = (
            lessonGroups.keys + datasetMetaByKey.keys.filter { lessonSyncPartition(it) != null }
        ).toSortedSet()

        val root = org.json.JSONObject().putCurrentSyncProtocolVersion()
        root.put(
            SECOND_TERM_START_SYNC_KEY,
            "${settings?.secondTermStartMonth ?: 10}-${settings?.secondTermStartDay ?: 1}"
        )
        root.put("device", org.json.JSONObject().also { d ->
            d.put("deviceId", profile?.deviceId ?: "")
            d.put("deviceName", profile?.deviceName ?: "")
        })

        val meta = org.json.JSONObject()
        (SYNC_DATASET_KEYS.filter { it != DATASET_LESSONS } + lessonPartitionKeys).forEach { key ->
            val datasetMeta = datasetMetaByKey[key]
            meta.put(key, org.json.JSONObject().also { m ->
                // メタ欠落は最古(0)として扱う。export時刻を付けると初期状態の
                // 端末が「今編集した」ことになり相手の本物の編集に勝ってしまう。
                m.put("updatedAt", datasetMeta?.lastUpdatedAt?.takeIf { it > 0L } ?: 0L)
                m.put("updatedByDeviceId", datasetMeta?.lastUpdatedByDeviceId ?: (profile?.deviceId ?: ""))
            })
        }
        root.put("metadata", meta)

        lessonPartitionKeys.forEach { key ->
            val group = lessonGroups[key].orEmpty()
            root.put(key, org.json.JSONArray().also { arr ->
            group.forEach { lesson ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("academicYear", lesson.academicYear)
                    obj.put("timetableTerm", lesson.timetableTerm.name)
                    obj.put("dayOfWeek", lesson.dayOfWeek)
                    obj.put("slotIndex", lesson.slotIndex)
                    obj.put("mode", lesson.mode.name)
                    obj.put("weeklySubject", lesson.weeklySubject)
                    obj.put("weeklyTeacher", lesson.weeklyTeacher)
                    if (lesson.weeklyLocation != null) obj.put("weeklyLocation", lesson.weeklyLocation)
                    obj.put("aSubject", lesson.aSubject)
                    obj.put("aTeacher", lesson.aTeacher)
                    if (lesson.aLocation != null) obj.put("aLocation", lesson.aLocation)
                    obj.put("bSubject", lesson.bSubject)
                    obj.put("bTeacher", lesson.bTeacher)
                    if (lesson.bLocation != null) obj.put("bLocation", lesson.bLocation)
                })
            }
            })
        }

        root.put(DATASET_LONG_BREAKS, org.json.JSONArray().also { arr ->
            longBreaks.forEach { lb ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("name", lb.name)
                    obj.put("startDate", lb.startDate.toString())
                    obj.put("endDate", lb.endDate.toString())
                })
            }
        })

        root.put(DATASET_DAY_TYPES, org.json.JSONArray().also { arr ->
            dayTypes.forEach { dt ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", dt.date.toString())
                    obj.put("dayType", dt.dayType.name)
                    if (dt.overrideLessonDayOfWeek != null) obj.put("overrideLessonDayOfWeek", dt.overrideLessonDayOfWeek)
                    if (dt.overrideLessonDayType != null) obj.put("overrideLessonDayType", dt.overrideLessonDayType.name)
                    if (dt.holidaySpecialLabel != null) obj.put("holidaySpecialLabel", dt.holidaySpecialLabel.name)
                })
            }
        })

        root.put(DATASET_TASKS, org.json.JSONArray().also { arr ->
            tasks.forEach { task ->
                arr.put(org.json.JSONObject().also { obj ->
                    if (task.lessonId != null) obj.put("lessonId", task.lessonId)
                    obj.put("subject", task.subject)
                    if (task.teacher != null) obj.put("teacher", task.teacher)
                    obj.put("title", task.title)
                    if (task.description != null) obj.put("description", task.description)
                    obj.put("dueDate", task.dueDate.toString())
                    obj.put("dueHour", task.dueHour)
                    obj.put("dueMinute", task.dueMinute)
                    obj.put("isCompleted", task.isCompleted)
                    if (task.completedDate != null) obj.put("completedDate", task.completedDate.toString())
                    obj.put("createdDate", task.createdDate.toString())
                    obj.put("priority", task.priority)
                    obj.put("useTeacherMatching", task.useTeacherMatching)
                    obj.put("reminderEnabled", task.reminderEnabled)
                    if (task.reminderDate != null) obj.put("reminderDate", task.reminderDate.toString())
                    obj.put("reminderHour", task.reminderHour)
                    obj.put("reminderMinute", task.reminderMinute)
                })
            }
        })

        root.put(DATASET_PLANS, org.json.JSONArray().also { arr ->
            plans.forEach { plan ->
                arr.put(org.json.JSONObject().also { obj ->
                    if (plan.lessonId != null) obj.put("lessonId", plan.lessonId)
                    obj.put("subject", plan.subject)
                    if (plan.teacher != null) obj.put("teacher", plan.teacher)
                    obj.put("title", plan.title)
                    if (plan.description != null) obj.put("description", plan.description)
                    obj.put("dueDate", plan.dueDate.toString())
                    obj.put("dueHour", plan.dueHour)
                    obj.put("dueMinute", plan.dueMinute)
                    obj.put("isCompleted", plan.isCompleted)
                    if (plan.completedDate != null) obj.put("completedDate", plan.completedDate.toString())
                    obj.put("createdDate", plan.createdDate.toString())
                    obj.put("priority", plan.priority)
                    obj.put("useTeacherMatching", plan.useTeacherMatching)
                    obj.put("reminderEnabled", plan.reminderEnabled)
                    if (plan.reminderDate != null) obj.put("reminderDate", plan.reminderDate.toString())
                    obj.put("reminderHour", plan.reminderHour)
                    obj.put("reminderMinute", plan.reminderMinute)
                })
            }
        })

        val cancelledLessons = dao.getCancelledLessonsOnce()
        root.put(DATASET_CANCELLED_LESSONS, org.json.JSONArray().also { arr ->
            cancelledLessons.forEach { cl ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", cl.date.toString())
                    obj.put("slotIndex", cl.slotIndex)
                    obj.put("createdAt", cl.createdAt)
                })
            }
        })

        root.put(DATASET_CHANGED_LESSONS, org.json.JSONArray().also { arr ->
            changedLessons.forEach { changed ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", changed.date.toString())
                    obj.put("slotIndex", changed.slotIndex)
                    obj.put("subject", changed.subject)
                    obj.put("teacher", changed.teacher)
                    if (changed.location != null) obj.put("location", changed.location)
                    obj.put("createdAt", changed.createdAt)
                })
            }
        })

        root.put(DATASET_LESSON_NOTES, org.json.JSONArray().also { arr ->
            lessonNotes.forEach { note ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("date", note.date.toString())
                    obj.put("slotIndex", note.slotIndex)
                    obj.put("text", note.text)
                    obj.put("updatedAt", note.updatedAt)
                })
            }
        })

        root.put(DATASET_EXAM_TIMETABLES, org.json.JSONObject().also { exam ->
            exam.put("days", org.json.JSONArray().also { arr ->
                examDaySchedules.forEach { schedule ->
                    arr.put(org.json.JSONObject().also { obj ->
                        obj.put("date", schedule.date.toString())
                        obj.put("arrivalHour", schedule.arrivalHour)
                        obj.put("arrivalMinute", schedule.arrivalMinute)
                        obj.put("examName", schedule.examName)
                        obj.put("updatedAt", schedule.updatedAt)
                    })
                }
            })
            exam.put("lessons", org.json.JSONArray().also { arr ->
                examLessons.forEach { lesson -> arr.put(examLessonToJson(lesson)) }
            })
        })

        // 設定もデータセットとして運ぶ（MEGAマージ経路で古い設定が巻き戻る防止）。
        // 変更検知は内容ハッシュで行い、変わった場合のみメタ時刻を進める。
        if (includeSettings && settings != null) {
            // 端末固有項目は同期データセットに含めない。含めると受信側で保持した
            // 自端末値との差分を「自分の設定変更」と誤認してメタ時刻が進んでしまう。
            val settingsJson = exportedSettingsJson(settings).also(::removeDeviceLocalSettings)
            root.put(DATASET_SETTINGS, settingsJson)
            touchMetaIfContentChanged(DATASET_SETTINGS, settingsJson, meta)
        }
        val exclusionsJson = org.json.JSONArray().also { arr ->
            dao.getLessonNotificationExclusionsOnce().forEach { exclusion ->
                arr.put(org.json.JSONObject().also { obj ->
                    obj.put("subject", exclusion.subject)
                    if (exclusion.teacher != null) obj.put("teacher", exclusion.teacher)
                    obj.put("matchTeacher", exclusion.matchTeacher)
                    obj.put("createdAt", exclusion.createdAt)
                })
            }
        }
        root.put(DATASET_NOTIFICATION_EXCLUSIONS, exclusionsJson)
        touchMetaIfContentChanged(
            DATASET_NOTIFICATION_EXCLUSIONS, exclusionsJson, meta
        )

        root.put(
            DATASET_CALENDAR_AUTOMATION,
            calendarAutomationExportJson() ?: org.json.JSONObject()
        )

        if (!includeSettings) {
            root.remove(DATASET_SETTINGS)
            meta.remove(DATASET_SETTINGS)
        }
        removeDisabledDatasets(root, snapshotKeys = false)
        // 無効化で省略したデータセットを明示する（キー欠落＝削除ではないことの
        // 表明。受信側はこれで自分の選択を変更してはならない）。
        repository.appContext?.let { context ->
            val excluded = SyncCategory.entries
                .filter { !SyncCategoryPreferences.isEnabled(context, it) }
                .flatMap { it.datasetKeys }
            if (excluded.isNotEmpty()) {
                root.put("excludedDatasets", org.json.JSONArray(excluded))
            }
        }
        return root
    }

    /**
     * この端末が発行するカレンダー判定結果。未発行なら null。
     * 発行元IDは同期プロフィールの deviceId で上書きする（受信側の自己判定用）。
     */
    private suspend fun calendarAutomationExportJson(): org.json.JSONObject? {
        val context = repository.appContext ?: return null
        val issued = CalendarAutomationSyncStore.localIssued(context)
        if (issued != null && issued.hasContent) {
            val deviceId = dao.getSyncProfile()?.deviceId.orEmpty()
            return CalendarAutomationSyncStore.encode(
                issued.copy(sourceDeviceId = deviceId.ifBlank { issued.sourceDeviceId })
            )
        }
        // 自端末で発行していない場合は受信済み判定を発行元そのままで中継する。
        // 対称同期（Nearby検証等）で両端末の内容を一致させるためで、
        // 自端末の判定として再発行するわけではない（generatedAtも進めない）。
        val received = CalendarAutomationSyncStore.remoteReceived(context) ?: return null
        if (!received.hasContent) return null
        return CalendarAutomationSyncStore.encode(received)
    }

    /**
     * 設定・通知除外のように書き込み箇所が分散するデータセットの変更検知。
     * 前回export時の内容ハッシュと比較し、変わっていればメタ時刻を進める。
     * 初回はハッシュを記録するだけで時刻は進めない（初期状態が勝たないため）。
     */
    private fun recordDatasetContentHash(datasetKey: String, content: Any?) {
        val context = repository.appContext ?: return
        // 文字列ハッシュはキー順・既定値の明示有無で変わり、受信内容を
        // 記録しても再exportで一致しなかった。正規形ハッシュで記録する。
        context.getSharedPreferences("sync_dataset_hashes", android.content.Context.MODE_PRIVATE)
            .edit().putString(datasetKey, syncDatasetContentHash(datasetKey, content)).apply()
    }

    private suspend fun touchMetaIfContentChanged(
        datasetKey: String,
        content: Any?,
        meta: org.json.JSONObject,
    ) {
        val context = repository.appContext ?: return
        val prefs = context.getSharedPreferences("sync_dataset_hashes", android.content.Context.MODE_PRIVATE)
        val hash = syncDatasetContentHash(datasetKey, content)
        val previous = prefs.getString(datasetKey, null)
        if (previous == hash) return
        prefs.edit().putString(datasetKey, hash).apply()
        // 旧形式ハッシュ（hashCode文字列）からの移行直後は形式差で必ず
        // 不一致になるため、初回記録と同様にメタ時刻を進めない。
        if (previous == null || isLegacySyncDatasetContentHash(previous)) return
        repository.touchSyncDatasetMeta(datasetKey)
        val updatedAt = dao.getAllSyncDatasetMeta()
            .firstOrNull { it.datasetKey == datasetKey }?.lastUpdatedAt ?: 0L
        meta.put(datasetKey, org.json.JSONObject().also { m ->
            m.put("updatedAt", updatedAt)
            m.put("updatedByDeviceId", dao.getSyncProfile()?.deviceId ?: "")
        })
    }

    /** 同期では運ばない端末固有の設定項目を取り除く。 */
    private fun removeDeviceLocalSettings(settingsJson: org.json.JSONObject) {
        settingsJson.remove("addTasksToCalendar")
        settingsJson.remove("syncLessonsToCalendar")
        settingsJson.remove("lessonCalendarSyncStart")
        settingsJson.remove("lessonCalendarSyncEnd")
    }

    /** 受信したカレンダー判定結果を端末ローカルへ保存する（再発行しない）。 */
    private suspend fun applyCalendarAutomation(obj: org.json.JSONObject?) {
        val context = repository.appContext ?: return
        if (obj == null || obj.length() == 0) return
        val incoming = CalendarAutomationSyncStore.decode(obj)
        val ownDeviceId = dao.getSyncProfile()?.deviceId.orEmpty()
        CalendarAutomationSyncStore.saveRemoteReceived(context, incoming, ownDeviceId)
    }

    /**
     * 同期ペイロードを1トランザクションで適用する。
     * 戻り値は隔離した（取り込まなかった）不正な時間割行の件数。
     * 不正行が1件あるだけで全体が失敗し、次回も同じリモートで失敗し続ける
     * （連鎖）ことを避けるため、不正行だけを隔離して残りは適用する。
     *
     * ただし隔離が起きたパーティションでは「ペイロードに無い行＝削除された行」と
     * 信頼できない（年度・学期不一致で全行隔離されると空の時間割になる）。
     * そのため隔離時は、正常行で上書きされない既存ローカル行を保持し、
     * 空になった内容が他端末へ伝播しないようにする（呼び出し側は隔離件数を
     * 見て、保持した内容を再アップロードしてリモートを回復させる）。
     */
    suspend fun applySyncPayload(
        rawPayload: org.json.JSONObject,
        acceptSettings: Boolean = false,
    ): Int = db.withTransaction {
        requireCurrentSyncProtocol(rawPayload)
        // 受信側で無効化したデータセットは取り込まない。
        // settings は MEGA 経路（acceptSettings=true）でのみ受け取る。
        val payload = org.json.JSONObject(rawPayload.toString()).also {
            if (!acceptSettings) {
                it.remove(DATASET_SETTINGS)
                it.optJSONObject("metadata")?.remove(DATASET_SETTINGS)
            }
            removeDisabledDatasets(it, snapshotKeys = false)
        }
        val settings = dao.getSettings()
        // 後期開始日の免除条件はマージ前検証（requireMatchingSecondTermStart）と
        // 同じ述語を使う。送信側の excludedDatasets に加え、受信側で無効化した
        // カテゴリも免除対象にする。特に settings 無効化時は、ペイロードから
        // settings が除去された後でも免除しないと、後期開始日が違うだけで
        // 全データセットがロールバックし続ける恒常失敗になる。
        // settingsCarried は「除去後に残り実際に適用される settings」を見る
        // （acceptSettings=false で除去された settings は後期開始日を更新しない）。
        val excludedDatasets = payload.excludedSyncDatasets() + buildSet {
            if (!isDatasetEnabled(DATASET_LESSONS)) add(DATASET_LESSONS)
            if (!isDatasetEnabled(DATASET_SETTINGS)) add(DATASET_SETTINGS)
        }
        if (payload.lessonPartitionKeys().isNotEmpty() &&
            !isSecondTermStartMismatchExempt(
                excludedDatasets = excludedDatasets,
                settingsCarried = payload.has(DATASET_SETTINGS)
            )
        ) {
            require(
                payload.optString(SECOND_TERM_START_SYNC_KEY) ==
                    "${settings?.secondTermStartMonth ?: 10}-${settings?.secondTermStartDay ?: 1}"
            ) { "後期開始日の設定が端末間で異なります。両方の端末で同じ日付を設定してください。" }
        }
        val touchedDatasets = mutableSetOf<String>()

        var quarantinedLessonRows = 0
        payload.lessonPartitionKeys().sorted().forEach { key ->
            val partition = checkNotNull(lessonSyncPartition(key))
            val parsed = parseSyncLessons(payload.getJSONArray(key), partition)
            quarantinedLessonRows += parsed.quarantinedCount
            touchedDatasets += key
            // 隔離時は削除前に既存行を退避し、上書きされない行を保持する。
            // 全行隔離（年度不一致など）でも既存パーティションは消えない。
            val existing = if (parsed.quarantinedCount > 0) {
                dao.getLessonsOnce().filter {
                    it.academicYear == partition.academicYear &&
                        it.timetableTerm == partition.term
                }
            } else {
                emptyList()
            }
            val lessonsToStore = mergeImportedLessonsPreservingExistingOnQuarantine(
                existing = existing,
                imported = parsed.lessons,
                quarantinedCount = parsed.quarantinedCount
            )
            dao.deleteLessonsForPartition(partition.academicYear, partition.term)
            lessonsToStore.forEach { dao.upsertLesson(it) }
        }

        payload.optJSONArray(DATASET_LONG_BREAKS)?.let { arr ->
            touchedDatasets += DATASET_LONG_BREAKS
            dao.deleteAllLongBreaks()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val startDate = runCatching { java.time.LocalDate.parse(obj.optString("startDate")) }.getOrNull() ?: continue
                val endDate = runCatching { java.time.LocalDate.parse(obj.optString("endDate")) }.getOrNull() ?: continue
                dao.upsertLongBreak(LongBreakEntity(name = obj.optString("name", ""), startDate = startDate, endDate = endDate))
            }
        }

        payload.optJSONArray(DATASET_DAY_TYPES)?.let { arr ->
            touchedDatasets += DATASET_DAY_TYPES
            dao.deleteAllDayTypes()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val date = runCatching { java.time.LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                val dayType = runCatching { DayType.valueOf(obj.optString("dayType", "A")) }.getOrElse { DayType.A }
                // 表示側 DayOfWeek.of() が例外を投げないよう 1..6 のみ受け付ける。
                val overrideDow = if (obj.has("overrideLessonDayOfWeek")) {
                    obj.optInt("overrideLessonDayOfWeek").takeIf { it in 1..6 }
                } else {
                    null
                }
                val overrideDt = if (obj.has("overrideLessonDayType")) runCatching { DayType.valueOf(obj.optString("overrideLessonDayType")) }.getOrNull() else null
                val holidaySpecialLabel = if (obj.has("holidaySpecialLabel")) runCatching {
                    HolidaySpecialLabel.valueOf(obj.optString("holidaySpecialLabel"))
                }.getOrNull() else null
                dao.upsertDayType(
                    DayTypeEntity(
                        date = date,
                        dayType = dayType,
                        overrideLessonDayOfWeek = overrideDow,
                        overrideLessonDayType = overrideDt,
                        holidaySpecialLabel = if (dayType == DayType.HOLIDAY) holidaySpecialLabel else null
                    )
                )
            }
        }

        payload.optJSONArray(DATASET_TASKS)?.let { arr ->
            touchedDatasets += DATASET_TASKS
            // カレンダーイベントIDは端末固有のため同期されず、既存ローカル値を保持する。
            val existingTasks = dao.getTasksOnce().toMutableList()
            dao.deleteAllTasks()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val dueDate = runCatching { java.time.LocalDate.parse(obj.optString("dueDate")) }.getOrNull() ?: continue
                val createdDate = runCatching { java.time.LocalDate.parse(obj.optString("createdDate")) }.getOrElse { LocalDate.now() }
                val completedDate = if (obj.has("completedDate")) runCatching { java.time.LocalDate.parse(obj.optString("completedDate")) }.getOrNull() else null
                val reminderDate = if (obj.has("reminderDate")) runCatching { java.time.LocalDate.parse(obj.optString("reminderDate")) }.getOrNull() else null
                val taskSubject = obj.optString("subject", "")
                val taskTitle = obj.optString("title", "")
                val preservedTask = existingTasks.firstOrNull {
                    it.subject == taskSubject && it.title == taskTitle &&
                        it.dueDate == dueDate && it.createdDate == createdDate
                }?.also { existingTasks.remove(it) }
                dao.upsertTask(TaskEntity(
                    lessonId = if (obj.has("lessonId")) obj.optLong("lessonId") else null,
                    subject = taskSubject,
                    teacher = obj.optString("teacher", "").takeIf { it.isNotBlank() },
                    title = taskTitle,
                    description = obj.optString("description", "").takeIf { it.isNotBlank() },
                    dueDate = dueDate,
                    dueHour = obj.optInt("dueHour", 23),
                    dueMinute = obj.optInt("dueMinute", 59),
                    isCompleted = obj.optBoolean("isCompleted", false),
                    completedDate = completedDate,
                    createdDate = createdDate,
                    updatedAt = System.currentTimeMillis(),
                    priority = obj.optInt("priority", 0),
                    useTeacherMatching = obj.optBoolean("useTeacherMatching", false),
                    calendarEventId = preservedTask?.calendarEventId,
                    reminderEnabled = obj.optBoolean("reminderEnabled", false),
                    reminderDate = reminderDate,
                    reminderHour = obj.optInt("reminderHour", 20),
                    reminderMinute = obj.optInt("reminderMinute", 0),
                    reminderCalendarEventId = preservedTask?.reminderCalendarEventId
                ))
            }
        }

        payload.optJSONArray(DATASET_PLANS)?.let { arr ->
            touchedDatasets += DATASET_PLANS
            val existingPlans = dao.getPlansOnce().toMutableList()
            dao.deleteAllPlans()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val dueDate = runCatching { java.time.LocalDate.parse(obj.optString("dueDate")) }.getOrNull() ?: continue
                val createdDate = runCatching { java.time.LocalDate.parse(obj.optString("createdDate")) }.getOrElse { LocalDate.now() }
                val completedDate = if (obj.has("completedDate")) runCatching { java.time.LocalDate.parse(obj.optString("completedDate")) }.getOrNull() else null
                val reminderDate = if (obj.has("reminderDate")) runCatching { java.time.LocalDate.parse(obj.optString("reminderDate")) }.getOrNull() else null
                val planSubject = obj.optString("subject", "")
                val planTitle = obj.optString("title", "")
                val preservedPlan = existingPlans.firstOrNull {
                    it.subject == planSubject && it.title == planTitle &&
                        it.dueDate == dueDate && it.createdDate == createdDate
                }?.also { existingPlans.remove(it) }
                dao.upsertPlan(PlanEntity(
                    lessonId = if (obj.has("lessonId")) obj.optLong("lessonId") else null,
                    subject = planSubject,
                    teacher = obj.optString("teacher", "").takeIf { it.isNotBlank() },
                    title = planTitle,
                    description = obj.optString("description", "").takeIf { it.isNotBlank() },
                    dueDate = dueDate,
                    dueHour = obj.optInt("dueHour", 23),
                    dueMinute = obj.optInt("dueMinute", 59),
                    isCompleted = obj.optBoolean("isCompleted", false),
                    completedDate = completedDate,
                    createdDate = createdDate,
                    updatedAt = System.currentTimeMillis(),
                    priority = obj.optInt("priority", 0),
                    useTeacherMatching = obj.optBoolean("useTeacherMatching", false),
                    calendarEventId = preservedPlan?.calendarEventId,
                    reminderEnabled = obj.optBoolean("reminderEnabled", false),
                    reminderDate = reminderDate,
                    reminderHour = obj.optInt("reminderHour", 20),
                    reminderMinute = obj.optInt("reminderMinute", 0),
                    reminderCalendarEventId = preservedPlan?.reminderCalendarEventId
                ))
            }
        }

        payload.optJSONArray(DATASET_CANCELLED_LESSONS)?.let { arr ->
            touchedDatasets += DATASET_CANCELLED_LESSONS
            dao.deleteAllCancelledLessons()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val date = runCatching { java.time.LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                val slotIndex = obj.optInt("slotIndex", -1)
                if (slotIndex !in 0..11) continue
                dao.upsertCancelledLesson(CancelledLessonEntity(
                    date = date,
                    slotIndex = slotIndex,
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                ))
            }
        }

        payload.optJSONArray(DATASET_CHANGED_LESSONS)?.let { arr ->
            touchedDatasets += DATASET_CHANGED_LESSONS
            dao.deleteAllChangedLessons()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val date = runCatching { java.time.LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                val slotIndex = obj.optInt("slotIndex", -1)
                val subject = obj.optString("subject", "").trim()
                if (slotIndex !in 0..11 || subject.isBlank()) continue
                dao.upsertChangedLesson(
                    ChangedLessonEntity(
                        date = date,
                        slotIndex = slotIndex,
                        subject = subject,
                        teacher = obj.optString("teacher", "").trim(),
                        location = obj.optString("location", "").takeIf { it.isNotBlank() },
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        }

        payload.optJSONArray(DATASET_LESSON_NOTES)?.let { arr ->
            touchedDatasets += DATASET_LESSON_NOTES
            dao.deleteAllLessonNotes()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val date = runCatching { java.time.LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                val slotIndex = obj.optInt("slotIndex", -1)
                val text = obj.optString("text", "").trim()
                if (slotIndex !in 0..11 || text.isBlank()) continue
                dao.upsertLessonNote(
                    LessonNoteEntity(
                        date = date,
                        slotIndex = slotIndex,
                        text = text,
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
        }

        payload.optJSONObject(DATASET_EXAM_TIMETABLES)?.let { exam ->
            touchedDatasets += DATASET_EXAM_TIMETABLES
            dao.deleteAllExamLessons()
            dao.deleteAllExamDaySchedules()
            exam.optJSONArray("days")?.let { days ->
                for (i in 0 until days.length()) {
                    val obj = days.optJSONObject(i) ?: continue
                    val date = runCatching { LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                    dao.upsertExamDaySchedule(
                        ExamDayScheduleEntity(
                            date = date,
                            arrivalHour = obj.optInt("arrivalHour", 8).coerceIn(0, 23),
                            arrivalMinute = obj.optInt("arrivalMinute", 30).coerceIn(0, 59),
                            examName = obj.optString("examName", "").trim(),
                            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            val importedLessons = mutableListOf<ExamLessonEntity>()
            exam.optJSONArray("lessons")?.let { lessons ->
                for (i in 0 until lessons.length()) {
                    examLessonFromJson(lessons.optJSONObject(i))?.let(importedLessons::add)
                }
            }
            if (importedLessons.isNotEmpty()) {
                dao.upsertExamLessons(importedLessons)
            }
        }

        payload.optJSONObject(DATASET_SETTINGS)?.let { obj ->
            touchedDatasets += DATASET_SETTINGS
            // 受信内容を次回exportで「自分の変更」と誤認しないようハッシュを合わせる。
            recordDatasetContentHash(DATASET_SETTINGS, obj)
            val existing = dao.getSettings()
            val imported = runCatching {
                importedSettingsEntity(obj, CURRENT_EXPORT_VERSION, existing?.hfToken)
            }.getOrNull()
            if (imported != null && existing != null) {
                // 端末固有の設定は受信で上書きしない。
                dao.upsertSettings(
                    imported.copy(
                        pendingLegacyTimetableYear = existing.pendingLegacyTimetableYear,
                        initialSetupCompleted = existing.initialSetupCompleted,
                        addTasksToCalendar = existing.addTasksToCalendar,
                        syncLessonsToCalendar = existing.syncLessonsToCalendar,
                        lessonCalendarSyncStart = existing.lessonCalendarSyncStart,
                        lessonCalendarSyncEnd = existing.lessonCalendarSyncEnd,
                    )
                )
            } else if (imported != null) {
                dao.upsertSettings(imported)
            }
        }

        payload.optJSONArray(DATASET_NOTIFICATION_EXCLUSIONS)?.let { arr ->
            touchedDatasets += DATASET_NOTIFICATION_EXCLUSIONS
            recordDatasetContentHash(DATASET_NOTIFICATION_EXCLUSIONS, arr)
            dao.deleteAllLessonNotificationExclusions()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subject = obj.optString("subject", "").trim()
                if (subject.isBlank()) continue
                dao.upsertLessonNotificationExclusion(
                    LessonNotificationExclusionEntity(
                        subject = subject,
                        teacher = obj.optString("teacher", "").trim().takeIf { it.isNotBlank() },
                        matchTeacher = obj.optBoolean("matchTeacher", false),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        }

        payload.optJSONObject(DATASET_CALENDAR_AUTOMATION)?.let { obj ->
            touchedDatasets += DATASET_CALENDAR_AUTOMATION
            applyCalendarAutomation(obj)
        }

        val now = System.currentTimeMillis()
        val metadata = payload.optJSONObject("metadata")
        if (touchedDatasets.isNotEmpty()) {
            // メタ欠落は「時刻不明」であり現在時刻ではない。既存メタを保持し、
            // 無ければ 0 とする（欠落を now に膨らませると古い内容が勝ってしまう）。
            val existingMeta = dao.getAllSyncDatasetMeta().associateBy { it.datasetKey }
            dao.upsertSyncDatasetMetaList(
                touchedDatasets.map { key ->
                    val entry = metadata?.optJSONObject(key)
                    val incomingUpdatedAt = entry?.optLong(
                        "updatedAt", existingMeta[key]?.lastUpdatedAt ?: 0L
                    ) ?: (existingMeta[key]?.lastUpdatedAt ?: 0L)
                    SyncDatasetMetaEntity(
                        datasetKey = key,
                        lastUpdatedAt = repository.clampFutureMetaTimestamp(incomingUpdatedAt, now),
                        lastUpdatedByDeviceId = entry?.optString(
                            "updatedByDeviceId", existingMeta[key]?.lastUpdatedByDeviceId ?: ""
                        ) ?: (existingMeta[key]?.lastUpdatedByDeviceId ?: "")
                    )
                }
            )
        }
        quarantinedLessonRows
    }

    suspend fun importAllData(
        json: String,
        requireSettings: Boolean = false,
        fromCloudSnapshot: Boolean = false,
    ) {
        val root = org.json.JSONObject(json)

        val importVersion = if (root.has("version") && !root.isNull("version")) {
            root.optInt("version", -1)
        } else {
            1
        }

        when {
            importVersion == -1 -> throw IllegalArgumentException("versionフィールドの形式が不正です")
            importVersion < MIN_SUPPORTED_IMPORT_VERSION -> throw IllegalArgumentException("古すぎるJSON形式のためインポートできません")
            importVersion > CURRENT_EXPORT_VERSION -> throw IllegalArgumentException("このアプリでは新しすぎるJSON形式です")
        }

        val normalizedRoot = normalizeImportRoot(root, importVersion)
        require(!requireSettings || normalizedRoot.optJSONObject("settings") != null)

        // hfToken はエクスポート対象外。JSON内に含まれていても（旧版バックアップ等）
        // 取り込まず、端末側の既存トークンを保持する。設定行が無い端末では null のまま。
        val existingHfToken = dao.getSettings()?.hfToken

        val settingsEntity = normalizedRoot.optJSONObject("settings")?.let {
            importedSettingsEntity(it, importVersion, existingHfToken)
        }

        val importedAcademicYear = settingsEntity?.activeAcademicYear
            ?: academicYearForDate(LocalDate.now())
        val lessonEntities = mutableListOf<LessonEntity>()
        var quarantinedImportLessonRows = 0
        normalizedRoot.optJSONArray("lessons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                val dayOfWeek = obj?.optInt("dayOfWeek", -1) ?: -1
                val slotIndex = obj?.optInt("slotIndex", -1) ?: -1
                // 土曜(6)は正当。表現できない曜日・時限は取り込まず隔離する。
                // ここで通すと同期ペイロードへ再出力され、統合失敗の原因になる。
                // 隔離が起きた場合は後段で既存ローカル行を保持し、全行隔離で
                // 時間割が空になって他端末へ伝播することを防ぐ。
                if (obj == null || !isValidSyncLessonPosition(dayOfWeek, slotIndex)) {
                    quarantinedImportLessonRows++
                    continue
                }
                lessonEntities += LessonEntity(
                    id = 0,
                    academicYear = obj.optInt("academicYear", importedAcademicYear)
                        .takeIf { it > 0 } ?: importedAcademicYear,
                    timetableTerm = runCatching {
                        TimetableTerm.valueOf(
                            obj.optString("timetableTerm", TimetableTerm.FIRST.name)
                        )
                    }.getOrDefault(TimetableTerm.FIRST),
                    dayOfWeek = dayOfWeek,
                    slotIndex = slotIndex,
                    mode = try {
                        LessonMode.valueOf(obj.optString("mode", "WEEKLY"))
                    } catch (_: Exception) { LessonMode.WEEKLY },
                    weeklySubject = obj.optString("weeklySubject", ""),
                    weeklyTeacher = obj.optString("weeklyTeacher", ""),
                    weeklyLocation = obj.optString("weeklyLocation", "").takeIf { it.isNotEmpty() },
                    aSubject = obj.optString("aSubject", ""),
                    aTeacher = obj.optString("aTeacher", ""),
                    aLocation = obj.optString("aLocation", "").takeIf { it.isNotEmpty() },
                    bSubject = obj.optString("bSubject", ""),
                    bTeacher = obj.optString("bTeacher", ""),
                    bLocation = obj.optString("bLocation", "").takeIf { it.isNotEmpty() }
                )
            }
        }

        val longBreakEntities = mutableListOf<LongBreakEntity>()
        normalizedRoot.optJSONArray("longBreaks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                longBreakEntities += LongBreakEntity(
                    id = 0,
                    name = obj.getString("name"),
                    startDate = LocalDate.parse(obj.getString("startDate")),
                    endDate = LocalDate.parse(obj.getString("endDate"))
                )
            }
        }

        val dayTypeEntities = mutableListOf<DayTypeEntity>()
        normalizedRoot.optJSONArray("dayTypes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                try {
                    dayTypeEntities += DayTypeEntity(
                        date = LocalDate.parse(obj.getString("date")),
                        dayType = DayType.valueOf(obj.getString("dayType")),
                        overrideLessonDayOfWeek = obj.optInt("overrideLessonDayOfWeek", -1).takeIf { it in 1..6 },
                        overrideLessonDayType = obj.optString("overrideLessonDayType", "")
                            .takeIf { it.isNotBlank() }
                            ?.let { DayType.valueOf(it) },
                        holidaySpecialLabel = obj.optString("holidaySpecialLabel", "")
                            .takeIf { it.isNotBlank() }
                            ?.let { HolidaySpecialLabel.valueOf(it) }
                    )
                } catch (_: Exception) { }
            }
        }

        val taskEntities = mutableListOf<TaskEntity>()
        normalizedRoot.optJSONArray("tasks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                try {
                    taskEntities += TaskEntity(
                        id = 0,
                        lessonId = if (obj.has("lessonId") && !obj.isNull("lessonId")) obj.getLong("lessonId") else null,
                        subject = obj.optString("subject", ""),
                        teacher = if (obj.has("teacher") && !obj.isNull("teacher")) obj.getString("teacher") else null,
                        title = obj.optString("title", ""),
                        description = if (obj.has("description") && !obj.isNull("description")) obj.getString("description") else null,
                        dueDate = LocalDate.parse(obj.getString("dueDate")),
                        dueHour = obj.optInt("dueHour", 23),
                        dueMinute = obj.optInt("dueMinute", 59),
                        isCompleted = obj.optBoolean("isCompleted", false),
                        completedDate = if (obj.has("completedDate") && !obj.isNull("completedDate")) LocalDate.parse(obj.getString("completedDate")) else null,
                        createdDate = LocalDate.parse(obj.getString("createdDate")),
                        priority = obj.optInt("priority", 0),
                        useTeacherMatching = obj.optBoolean("useTeacherMatching", false),
                        calendarEventId = null,
                        reminderEnabled = obj.optBoolean("reminderEnabled", false),
                        reminderDate = if (obj.has("reminderDate") && !obj.isNull("reminderDate")) LocalDate.parse(obj.getString("reminderDate")) else null,
                        reminderHour = obj.optInt("reminderHour", 20),
                        reminderMinute = obj.optInt("reminderMinute", 0),
                        reminderCalendarEventId = null
                    )
                } catch (_: Exception) { }
            }
        }

        val planEntities = mutableListOf<PlanEntity>()
        normalizedRoot.optJSONArray("plans")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                try {
                    planEntities += PlanEntity(
                        id = 0,
                        lessonId = if (obj.has("lessonId") && !obj.isNull("lessonId")) obj.getLong("lessonId") else null,
                        subject = obj.optString("subject", ""),
                        teacher = if (obj.has("teacher") && !obj.isNull("teacher")) obj.getString("teacher") else null,
                        title = obj.optString("title", ""),
                        description = if (obj.has("description") && !obj.isNull("description")) obj.getString("description") else null,
                        dueDate = LocalDate.parse(obj.getString("dueDate")),
                        dueHour = obj.optInt("dueHour", 23),
                        dueMinute = obj.optInt("dueMinute", 59),
                        isCompleted = obj.optBoolean("isCompleted", false),
                        completedDate = if (obj.has("completedDate") && !obj.isNull("completedDate")) LocalDate.parse(obj.getString("completedDate")) else null,
                        createdDate = LocalDate.parse(obj.getString("createdDate")),
                        priority = obj.optInt("priority", 0),
                        useTeacherMatching = obj.optBoolean("useTeacherMatching", false),
                        calendarEventId = null,
                        reminderEnabled = obj.optBoolean("reminderEnabled", false),
                        reminderDate = if (obj.has("reminderDate") && !obj.isNull("reminderDate")) LocalDate.parse(obj.getString("reminderDate")) else null,
                        reminderHour = obj.optInt("reminderHour", 20),
                        reminderMinute = obj.optInt("reminderMinute", 0),
                        reminderCalendarEventId = null
                    )
                } catch (_: Exception) { }
            }
        }

        val cancelledLessonEntities = mutableListOf<CancelledLessonEntity>()
        normalizedRoot.optJSONArray("cancelledLessons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                try {
                    val date = LocalDate.parse(obj.getString("date"))
                    val slotIndex = obj.getInt("slotIndex")
                    if (slotIndex !in 0..11) continue
                    cancelledLessonEntities += CancelledLessonEntity(
                        date = date,
                        slotIndex = slotIndex,
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                } catch (_: Exception) { }
            }
        }

        val changedLessonEntities = mutableListOf<ChangedLessonEntity>()
        normalizedRoot.optJSONArray("changedLessons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                try {
                    val date = LocalDate.parse(obj.getString("date"))
                    val slotIndex = obj.getInt("slotIndex")
                    val subject = obj.optString("subject", "").trim()
                    if (slotIndex !in 0..11 || subject.isBlank()) continue
                    changedLessonEntities += ChangedLessonEntity(
                        date = date,
                        slotIndex = slotIndex,
                        subject = subject,
                        teacher = obj.optString("teacher", "").trim(),
                        location = obj.optString("location", "").takeIf { it.isNotEmpty() },
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                } catch (_: Exception) { }
            }
        }

        val lessonNoteEntities = mutableListOf<LessonNoteEntity>()
        normalizedRoot.optJSONArray("lessonNotes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                try {
                    val date = LocalDate.parse(obj.getString("date"))
                    val slotIndex = obj.getInt("slotIndex")
                    val text = obj.optString("text", "").trim()
                    if (slotIndex !in 0..11 || text.isBlank()) continue
                    lessonNoteEntities += LessonNoteEntity(
                        date = date,
                        slotIndex = slotIndex,
                        text = text,
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                    )
                } catch (_: Exception) { }
            }
        }

        val examDayScheduleEntities = mutableListOf<ExamDayScheduleEntity>()
        normalizedRoot.optJSONArray("examDaySchedules")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val date = runCatching { LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                examDayScheduleEntities += ExamDayScheduleEntity(
                    date = date,
                    arrivalHour = obj.optInt("arrivalHour", 8).coerceIn(0, 23),
                    arrivalMinute = obj.optInt("arrivalMinute", 30).coerceIn(0, 59),
                    examName = obj.optString("examName", "").trim(),
                    updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                )
            }
        }

        val examLessonEntities = mutableListOf<ExamLessonEntity>()
        normalizedRoot.optJSONArray("examLessons")?.let { arr ->
            for (i in 0 until arr.length()) {
                examLessonFromJson(arr.optJSONObject(i))?.let(examLessonEntities::add)
            }
        }

        val lessonNotificationExclusionEntities = mutableListOf<LessonNotificationExclusionEntity>()
        normalizedRoot.optJSONArray("lessonNotificationExclusions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subject = obj.optString("subject", "").trim()
                if (subject.isBlank()) continue
                lessonNotificationExclusionEntities += LessonNotificationExclusionEntity(
                    subject = subject,
                    teacher = obj.optString("teacher", "").trim().takeIf { it.isNotBlank() },
                    matchTeacher = obj.optBoolean("matchTeacher", false),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                )
            }
        }

        // キー欠落（無効化データセット・旧バックアップ）は削除扱いにせず既存を保持する。
        fun present(key: String): Boolean =
            normalizedRoot.has(key) && !normalizedRoot.isNull(key)
        fun shouldReplace(datasetKey: String, vararg keys: String): Boolean =
            isDatasetEnabled(datasetKey) && keys.any { present(it) }

        db.withTransaction {
            if (isDatasetEnabled(DATASET_SETTINGS)) {
                settingsEntity?.let { imported ->
                    val existing = dao.getSettings()
                    dao.upsertSettings(
                        if (existing == null) imported else imported.copy(
                            pendingLegacyTimetableYear = existing.pendingLegacyTimetableYear,
                            initialSetupCompleted = existing.initialSetupCompleted,
                            addTasksToCalendar = existing.addTasksToCalendar,
                            syncLessonsToCalendar = existing.syncLessonsToCalendar,
                            lessonCalendarSyncStart = existing.lessonCalendarSyncStart,
                            lessonCalendarSyncEnd = existing.lessonCalendarSyncEnd,
                        )
                    )
                }
            }

            if (shouldReplace(DATASET_LESSONS, "lessons")) {
                // 隔離行がある取り込みでは「無い行＝削除」と信頼できないため、
                // 正常行で上書きされない既存行を保持する（全行隔離でも消えない）。
                val lessonsToStore = mergeImportedLessonsPreservingExistingOnQuarantine(
                    existing = if (quarantinedImportLessonRows > 0) {
                        dao.getLessonsOnce()
                    } else {
                        emptyList()
                    },
                    imported = lessonEntities,
                    quarantinedCount = quarantinedImportLessonRows
                )
                dao.deleteAllLessons()
                lessonsToStore.forEach { dao.upsertLesson(it) }
                repository.ensureLessonRows()
            }

            if (shouldReplace(DATASET_LONG_BREAKS, "longBreaks")) {
                dao.deleteAllLongBreaks()
                longBreakEntities.forEach { dao.upsertLongBreak(it) }
            }

            if (shouldReplace(DATASET_DAY_TYPES, "dayTypes")) {
                dao.deleteAllDayTypes()
                if (dayTypeEntities.isNotEmpty()) dao.upsertDayTypes(dayTypeEntities)
            }

            if (shouldReplace(DATASET_TASKS, "tasks")) {
                // カレンダーイベントIDは端末固有のため既存ローカル値を保持する。
                val existingTasks = dao.getTasksOnce().toMutableList()
                val tasksToStore = taskEntities.map { task ->
                    val preserved = existingTasks.firstOrNull {
                        it.subject == task.subject && it.title == task.title &&
                            it.dueDate == task.dueDate && it.createdDate == task.createdDate
                    }?.also { existingTasks.remove(it) }
                    task.copy(
                        calendarEventId = preserved?.calendarEventId,
                        reminderCalendarEventId = preserved?.reminderCalendarEventId,
                    )
                }
                dao.deleteAllTasks()
                if (tasksToStore.isNotEmpty()) dao.upsertTasks(tasksToStore)
            }

            if (shouldReplace(DATASET_PLANS, "plans")) {
                val existingPlans = dao.getPlansOnce().toMutableList()
                val plansToStore = planEntities.map { plan ->
                    val preserved = existingPlans.firstOrNull {
                        it.subject == plan.subject && it.title == plan.title &&
                            it.dueDate == plan.dueDate && it.createdDate == plan.createdDate
                    }?.also { existingPlans.remove(it) }
                    plan.copy(
                        calendarEventId = preserved?.calendarEventId,
                        reminderCalendarEventId = preserved?.reminderCalendarEventId,
                    )
                }
                dao.deleteAllPlans()
                if (plansToStore.isNotEmpty()) dao.upsertPlans(plansToStore)
            }

            if (shouldReplace(DATASET_CANCELLED_LESSONS, "cancelledLessons")) {
                dao.deleteAllCancelledLessons()
                cancelledLessonEntities.forEach { dao.upsertCancelledLesson(it) }
            }

            if (shouldReplace(DATASET_CHANGED_LESSONS, "changedLessons")) {
                dao.deleteAllChangedLessons()
                changedLessonEntities.forEach { dao.upsertChangedLesson(it) }
            }

            if (shouldReplace(DATASET_LESSON_NOTES, "lessonNotes")) {
                dao.deleteAllLessonNotes()
                lessonNoteEntities.forEach { dao.upsertLessonNote(it) }
            }

            if (shouldReplace(DATASET_EXAM_TIMETABLES, "examDaySchedules", "examLessons")) {
                dao.deleteAllExamLessons()
                dao.deleteAllExamDaySchedules()
                examDayScheduleEntities.forEach { dao.upsertExamDaySchedule(it) }
                if (examLessonEntities.isNotEmpty()) {
                    dao.upsertExamLessons(examLessonEntities)
                }
            }

            if (shouldReplace(DATASET_NOTIFICATION_EXCLUSIONS, "lessonNotificationExclusions")) {
                dao.deleteAllLessonNotificationExclusions()
                lessonNotificationExclusionEntities.forEach {
                    dao.upsertLessonNotificationExclusion(it)
                }
            }

            // カレンダー判定結果（他端末発行分のみ。鮮度・発行元チェック付き）
            if (isDatasetEnabled(DATASET_CALENDAR_AUTOMATION)) {
                applyCalendarAutomation(normalizedRoot.optJSONObject(DATASET_CALENDAR_AUTOMATION))
            }

            repository.syncDayTypes()
            // 実際に置換したデータセットだけメタ時刻を進める。キー欠落・無効化で
            // 保持した既存データまで「今編集した」ことにすると相手の編集に勝ってしまう。
            val replacedDatasets = buildList {
                if (shouldReplace(DATASET_LESSONS, "lessons")) add(DATASET_LESSONS)
                if (shouldReplace(DATASET_LONG_BREAKS, "longBreaks")) add(DATASET_LONG_BREAKS)
                if (shouldReplace(DATASET_DAY_TYPES, "dayTypes")) add(DATASET_DAY_TYPES)
                if (shouldReplace(DATASET_TASKS, "tasks")) add(DATASET_TASKS)
                if (shouldReplace(DATASET_PLANS, "plans")) add(DATASET_PLANS)
                if (shouldReplace(DATASET_CANCELLED_LESSONS, "cancelledLessons")) {
                    add(DATASET_CANCELLED_LESSONS)
                }
                if (shouldReplace(DATASET_CHANGED_LESSONS, "changedLessons")) {
                    add(DATASET_CHANGED_LESSONS)
                }
                if (shouldReplace(DATASET_LESSON_NOTES, "lessonNotes")) add(DATASET_LESSON_NOTES)
                if (shouldReplace(DATASET_EXAM_TIMETABLES, "examDaySchedules", "examLessons")) {
                    add(DATASET_EXAM_TIMETABLES)
                }
            }
            if (replacedDatasets.isNotEmpty()) {
                repository.touchSyncDatasetMeta(*replacedDatasets.toTypedArray())
            }
            // 設定・通知除外は内容ハッシュで変更検知するため、取り込み後の内容を
            // 記録して次回exportで自分の変更と誤認しない。手動インポートは
            // ローカル変更としてメタ時刻も進めるが、クラウド取り込みでは進めない。
            if (settingsEntity != null && isDatasetEnabled(DATASET_SETTINGS)) {
                val settingsJson = exportedSettingsJson(settingsEntity)
                    .also(::removeDeviceLocalSettings)
                recordDatasetContentHash(DATASET_SETTINGS, settingsJson)
                if (!fromCloudSnapshot) {
                    repository.touchSyncDatasetMeta(DATASET_SETTINGS)
                }
            }
            if (shouldReplace(DATASET_NOTIFICATION_EXCLUSIONS, "lessonNotificationExclusions")) {
                val exclusionsJson = org.json.JSONArray().also { arr ->
                    lessonNotificationExclusionEntities
                        .sortedWith(compareBy({ it.subject }, { it.teacher.orEmpty() }))
                        .forEach { exclusion ->
                            arr.put(org.json.JSONObject().also { obj ->
                                obj.put("subject", exclusion.subject)
                                if (exclusion.teacher != null) obj.put("teacher", exclusion.teacher)
                                obj.put("matchTeacher", exclusion.matchTeacher)
                                obj.put("createdAt", exclusion.createdAt)
                            })
                        }
                }
                recordDatasetContentHash(
                    DATASET_NOTIFICATION_EXCLUSIONS, exclusionsJson
                )
                if (!fromCloudSnapshot) {
                    repository.touchSyncDatasetMeta(DATASET_NOTIFICATION_EXCLUSIONS)
                }
            }
            repository.refreshAcademicYear()
        }
    }

    private fun examLessonToJson(lesson: ExamLessonEntity): org.json.JSONObject {
        return org.json.JSONObject().also { obj ->
            obj.put("date", lesson.date.toString())
            obj.put("slotIndex", lesson.slotIndex)
            obj.put("startHour", lesson.startHour)
            obj.put("startMinute", lesson.startMinute)
            obj.put("endHour", lesson.endHour)
            obj.put("endMinute", lesson.endMinute)
            obj.put("subject", lesson.subject)
            obj.put("teacher", lesson.teacher)
            obj.put("location", lesson.location)
            obj.put("memo", lesson.memo)
            obj.put("updatedAt", lesson.updatedAt)
        }
    }

    private fun examLessonFromJson(obj: org.json.JSONObject?): ExamLessonEntity? {
        obj ?: return null
        val date = runCatching { LocalDate.parse(obj.optString("date")) }.getOrNull() ?: return null
        val slotIndex = obj.optInt("slotIndex", -1)
        if (slotIndex !in 0..11) return null
        val startHour = obj.optInt("startHour", 8).coerceIn(0, 23)
        val startMinute = obj.optInt("startMinute", 50).coerceIn(0, 59)
        val endHour = obj.optInt("endHour", 9).coerceIn(0, 23)
        val endMinute = obj.optInt("endMinute", 40).coerceIn(0, 59)
        if (endHour * 60 + endMinute <= startHour * 60 + startMinute) return null
        return ExamLessonEntity(
            date = date,
            slotIndex = slotIndex,
            startHour = startHour,
            startMinute = startMinute,
            endHour = endHour,
            endMinute = endMinute,
            subject = obj.optString("subject", "").trim(),
            teacher = obj.optString("teacher", "").trim(),
            location = obj.optString("location", "").trim(),
            memo = obj.optString("memo", "").trim(),
            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
        )
    }

    private fun normalizeImportRoot(root: org.json.JSONObject, importVersion: Int): org.json.JSONObject {
        val normalized = org.json.JSONObject(root.toString())
        if (importVersion == 1) {
            normalizeV1ToV2InPlace(normalized)
        }
        normalized.optJSONObject("settings")?.let { settings ->
            if (!settings.has("periodLabelStyle")) {
                settings.put(
                    "periodLabelStyle",
                    if (settings.optBoolean("useKosenMode", true)) {
                        PeriodLabelStyle.PAIR_KOSHI.name
                    } else {
                        PeriodLabelStyle.SINGLE_KOSHI.name
                    }
                )
            }
        }
        normalized.put("version", CURRENT_EXPORT_VERSION)
        normalized.put("schema", "nittc-scheduler")
        return normalized
    }

    private fun normalizeV1ToV2InPlace(root: org.json.JSONObject) {
        root.optJSONObject("settings")?.let { s ->
            if (!s.has("useDrawerNavigation") && s.has("useHamburgerNavigation")) {
                s.put("useDrawerNavigation", s.optBoolean("useHamburgerNavigation", false))
            }
            if (!s.has("addTasksToCalendar")) {
                s.put("addTasksToCalendar", false)
            }
            if (!s.has("showCurrentTimeMarker")) {
                s.put("showCurrentTimeMarker", false)
            }
            if (!s.has("unifyTaskPlanView")) {
                s.put("unifyTaskPlanView", false)
            }
            if (!s.has("showWeekdayOnDates")) {
                s.put("showWeekdayOnDates", false)
            }
            if (!s.has("useAdvancedTimeSettingsUi")) {
                s.put("useAdvancedTimeSettingsUi", false)
            }
            s.put("enableLessonNotes", true)
            if (!s.has("lessonStartNotificationEnabled")) {
                s.put("lessonStartNotificationEnabled", false)
            }
            if (!s.has("lessonStartNotificationMinutesBefore")) {
                s.put("lessonStartNotificationMinutesBefore", 10)
            }
            if (!s.has("lessonStartNotificationLiveUpdatesEnabled")) {
                s.put("lessonStartNotificationLiveUpdatesEnabled", true)
            }
            if (!s.has("lessonStartNotificationProgressCountsDown")) {
                s.put("lessonStartNotificationProgressCountsDown", false)
            }
            if (!s.has("lessonStartNotificationLiveUpdateEarlyMinutes")) {
                s.put("lessonStartNotificationLiveUpdateEarlyMinutes", 0)
            }
            if (!s.has("lessonStartNotificationChipMode")) {
                s.put("lessonStartNotificationChipMode", LessonStartNotificationChipMode.MINUTE_TEXT.name)
            }
            if (!s.has("syncLessonsToCalendar")) {
                s.put("syncLessonsToCalendar", false)
            }
        }

        root.optJSONArray("lessons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.has("mode") && obj.has("alternationMode")) {
                    obj.put("mode", obj.optString("alternationMode", "WEEKLY"))
                }
            }
        }

        root.optJSONArray("tasks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue

                if (!obj.has("isCompleted") && obj.has("completed")) {
                    obj.put("isCompleted", obj.optBoolean("completed", false))
                }

                if (!obj.has("dueDate") && obj.has("deadlineDate")) {
                    obj.put("dueDate", obj.optString("deadlineDate", ""))
                }
                if (!obj.has("dueHour") && obj.has("deadlineHour")) {
                    obj.put("dueHour", obj.optInt("deadlineHour", 23))
                }
                if (!obj.has("dueMinute") && obj.has("deadlineMinute")) {
                    obj.put("dueMinute", obj.optInt("deadlineMinute", 59))
                }

                if (!obj.has("useTeacherMatching")) {
                    obj.put("useTeacherMatching", false)
                }
                if (!obj.has("reminderEnabled")) {
                    obj.put("reminderEnabled", false)
                }
                if (!obj.has("reminderHour")) {
                    obj.put("reminderHour", 20)
                }
                if (!obj.has("reminderMinute")) {
                    obj.put("reminderMinute", 0)
                }
            }
        }

        if (!root.has("plans")) {
            root.put("plans", org.json.JSONArray())
        }
        if (!root.has("lessonNotificationExclusions")) {
            root.put("lessonNotificationExclusions", org.json.JSONArray())
        }
    }
}

/**
 * エクスポート用 settings JSON。hfToken は秘密情報のため含めない
 * （MEGA同期ペイロードも exportAllData 経由でここを通る）。
 */
internal fun exportedSettingsJson(settings: SettingsEntity): org.json.JSONObject =
    org.json.JSONObject().also { s ->
        s.put("termStart", settings.termStart.toString())
        s.put("termEnd", settings.termEnd.toString())
        s.put("activeAcademicYear", settings.activeAcademicYear)
        s.put("enableLocalAi", settings.enableLocalAi)
        s.put(
            "enableNaturalLanguageTaskAdd",
            settings.enableNaturalLanguageTaskAdd &&
                InternalFeatureFlags.NATURAL_LANGUAGE_TASK_ADD
        )
        s.put("enableLessonNotes", true)
        // hfToken は秘密情報のためエクスポートに含めない。
        // インポート時は端末側の既存トークンを保持する（importAllData 参照）。
        s.put("periodsPerDay", settings.periodsPerDay)
        s.put("periodDurationMin", settings.periodDurationMin)
        s.put("breakBetweenPeriodsMin", settings.breakBetweenPeriodsMin)
        s.put("lunchBreakMin", settings.lunchBreakMin)
        s.put("lunchAfterPeriod", settings.lunchAfterPeriod)
        s.put("firstPeriodStartHour", settings.firstPeriodStartHour)
        s.put("firstPeriodStartMinute", settings.firstPeriodStartMinute)
        s.put("useKosenMode", settings.useKosenMode)
        s.put("periodLabelStyle", settings.periodLabelStyle.name)
        s.put("enableSemesterTimetables", settings.enableSemesterTimetables)
        s.put("secondTermStartMonth", settings.secondTermStartMonth)
        s.put("secondTermStartDay", settings.secondTermStartDay)
        s.put("useDrawerNavigation", settings.useDrawerNavigation)
        s.put("showSyncButton", settings.showSyncButton)
        s.put("addTasksToCalendar", settings.addTasksToCalendar)
        s.put("showCurrentTimeMarker", settings.showCurrentTimeMarker)
        s.put("arrivalHour", settings.arrivalHour)
        s.put("arrivalMinute", settings.arrivalMinute)
        s.put("arrivalTimeAuto", settings.arrivalTimeAuto)
        s.put("departureHour", settings.departureHour)
        s.put("departureMinute", settings.departureMinute)
        s.put("unifyTaskPlanView", settings.unifyTaskPlanView)
        s.put("showWeekdayOnDates", settings.showWeekdayOnDates)
        s.put("enableTlsSync", settings.enableTlsSync)
        s.put("useAdvancedTimeSettingsUi", settings.useAdvancedTimeSettingsUi)
        s.put("lessonStartNotificationEnabled", settings.lessonStartNotificationEnabled)
        s.put("lessonStartNotificationMinutesBefore", settings.lessonStartNotificationMinutesBefore)
        s.put("lessonStartNotificationLiveUpdatesEnabled", settings.lessonStartNotificationLiveUpdatesEnabled)
        s.put("lessonStartNotificationProgressCountsDown", settings.lessonStartNotificationProgressCountsDown)
        s.put("lessonStartNotificationLiveUpdateEarlyMinutes", settings.lessonStartNotificationLiveUpdateEarlyMinutes)
        s.put("lessonStartNotificationChipMode", settings.lessonStartNotificationChipMode.name)
        s.put("syncLessonsToCalendar", settings.syncLessonsToCalendar)
        if (settings.lessonCalendarSyncStart != null) s.put("lessonCalendarSyncStart", settings.lessonCalendarSyncStart.toString())
        if (settings.lessonCalendarSyncEnd != null) s.put("lessonCalendarSyncEnd", settings.lessonCalendarSyncEnd.toString())
        s.put("enableAbTimetable", settings.enableAbTimetable)
        s.put("enableExamTimetable", settings.enableExamTimetable)
        s.put("examPeriodsPerDay", settings.examPeriodsPerDay)
        s.put("examPeriodDurationMin", settings.examPeriodDurationMin)
        s.put("examBreakBetweenPeriodsMin", settings.examBreakBetweenPeriodsMin)
        s.put("examLunchBreakMin", settings.examLunchBreakMin)
        s.put("examLunchAfterPeriod", settings.examLunchAfterPeriod)
        s.put("examFirstPeriodStartHour", settings.examFirstPeriodStartHour)
        s.put("examFirstPeriodStartMinute", settings.examFirstPeriodStartMinute)
        s.put("examArrivalHour", settings.examArrivalHour)
        s.put("examArrivalMinute", settings.examArrivalMinute)
        s.put("enableSaturdayClasses", settings.enableSaturdayClasses)
        s.put("schedulePresetsJson", settings.schedulePresetsJson)
        s.put("lessonNotificationConfigJson", settings.lessonNotificationConfigJson)
    }

/**
 * インポート用 settings 行の構築。JSON内の hfToken は取り込まず、
 * 端末側の既存トークン [existingHfToken] を保持する（旧版バックアップ対策）。
 */
internal fun importedSettingsEntity(
    s: org.json.JSONObject,
    importVersion: Int,
    existingHfToken: String?
): SettingsEntity {
    val termStart = LocalDate.parse(s.getString("termStart"))
    val importedSecondTermMonth = s.optInt("secondTermStartMonth", 10)
    val importedSecondTermDay = s.optInt("secondTermStartDay", 1)
    val validSecondTermStart = jp.linkserver.nittcsc.logic.validSecondTermStart(
        importedSecondTermMonth, importedSecondTermDay
    )
    return SettingsEntity(
        id = 1,
        termStart = termStart,
        termEnd = LocalDate.parse(s.getString("termEnd")),
        activeAcademicYear = s.optInt("activeAcademicYear", 0)
            .takeIf { it > 0 } ?: academicYearForDate(termStart),
        enableLocalAi = s.optBoolean("enableLocalAi", false),
        enableNaturalLanguageTaskAdd =
            InternalFeatureFlags.NATURAL_LANGUAGE_TASK_ADD &&
                s.optBoolean("enableNaturalLanguageTaskAdd", false),
        enableLessonNotes = true,
        hfToken = existingHfToken,
        periodsPerDay = s.optInt("periodsPerDay", 4),
        periodDurationMin = s.optInt("periodDurationMin", 90),
        breakBetweenPeriodsMin = s.optInt("breakBetweenPeriodsMin", 10),
        lunchBreakMin = s.optInt("lunchBreakMin", 60),
        lunchAfterPeriod = s.optInt("lunchAfterPeriod", 2),
        firstPeriodStartHour = s.optInt("firstPeriodStartHour", 8),
        firstPeriodStartMinute = s.optInt("firstPeriodStartMinute", 40),
        useKosenMode = s.optBoolean("useKosenMode", true),
        periodLabelStyle = runCatching {
            PeriodLabelStyle.valueOf(s.getString("periodLabelStyle"))
        }.getOrElse {
            if (s.optBoolean("useKosenMode", true)) {
                PeriodLabelStyle.PAIR_KOSHI
            } else {
                PeriodLabelStyle.SINGLE_KOSHI
            }
        },
        enableSemesterTimetables = s.optBoolean("enableSemesterTimetables", true),
        secondTermStartMonth = if (validSecondTermStart) importedSecondTermMonth else 10,
        secondTermStartDay = if (validSecondTermStart) importedSecondTermDay else 1,
        useDrawerNavigation = s.optBoolean("useDrawerNavigation", false),
        showSyncButton = s.optBoolean("showSyncButton", false),
        addTasksToCalendar = s.optBoolean("addTasksToCalendar", false),
        showCurrentTimeMarker = s.optBoolean("showCurrentTimeMarker", false),
        arrivalHour = s.optInt("arrivalHour", 8),
        arrivalMinute = s.optInt("arrivalMinute", 30),
        arrivalTimeAuto = s.optBoolean("arrivalTimeAuto",
            jp.linkserver.nittcsc.logic.legacyArrivalTimeIsAutomatic(
                s.optInt("arrivalHour", 8), s.optInt("arrivalMinute", 30))),
        departureHour = s.optInt("departureHour", -1),
        departureMinute = s.optInt("departureMinute", -1),
        unifyTaskPlanView = s.optBoolean("unifyTaskPlanView", false),
        showWeekdayOnDates = s.optBoolean("showWeekdayOnDates", false),
        enableTlsSync = s.optBoolean("enableTlsSync", false),
        useAdvancedTimeSettingsUi = s.optBoolean("useAdvancedTimeSettingsUi", false),
        lessonStartNotificationEnabled = s.optBoolean("lessonStartNotificationEnabled", false),
        lessonStartNotificationMinutesBefore = s.optInt("lessonStartNotificationMinutesBefore", 10),
        lessonStartNotificationLiveUpdatesEnabled = s.optBoolean("lessonStartNotificationLiveUpdatesEnabled", true),
        lessonStartNotificationProgressCountsDown = s.optBoolean("lessonStartNotificationProgressCountsDown", false),
        lessonStartNotificationLiveUpdateEarlyMinutes = s.optInt("lessonStartNotificationLiveUpdateEarlyMinutes", 0).coerceIn(0, 5),
        lessonStartNotificationChipMode = runCatching {
            LessonStartNotificationChipMode.valueOf(
                s.optString(
                    "lessonStartNotificationChipMode",
                    LessonStartNotificationChipMode.MINUTE_TEXT.name
                )
            )
        }.getOrDefault(LessonStartNotificationChipMode.MINUTE_TEXT),
        syncLessonsToCalendar = s.optBoolean("syncLessonsToCalendar", false),
        lessonCalendarSyncStart = s.optString("lessonCalendarSyncStart", "").takeIf { it.isNotBlank() }?.let(LocalDate::parse),
        lessonCalendarSyncEnd = s.optString("lessonCalendarSyncEnd", "").takeIf { it.isNotBlank() }?.let(LocalDate::parse),
        enableAbTimetable = s.optBoolean("enableAbTimetable", true),
        initialSetupCompleted = true,
        enableExamTimetable = importedExamTimetableEnabled(importVersion, s.optBoolean("enableExamTimetable", true)),
        examPeriodsPerDay = s.optInt("examPeriodsPerDay", 4).coerceIn(1, 12),
        examPeriodDurationMin = s.optInt("examPeriodDurationMin", 50).coerceIn(10, 180),
        examBreakBetweenPeriodsMin = s.optInt("examBreakBetweenPeriodsMin", 20).coerceIn(0, 120),
        examLunchBreakMin = s.optInt("examLunchBreakMin", 50).coerceIn(0, 180),
        examLunchAfterPeriod = s.optInt("examLunchAfterPeriod", 3).coerceIn(
            0,
            s.optInt("examPeriodsPerDay", 4).coerceIn(1, 12)
        ),
        examFirstPeriodStartHour = s.optInt("examFirstPeriodStartHour", 8).coerceIn(0, 23),
        examFirstPeriodStartMinute = s.optInt("examFirstPeriodStartMinute", 50).coerceIn(0, 59),
        examArrivalHour = s.optInt("examArrivalHour", 8).coerceIn(0, 23),
        examArrivalMinute = s.optInt("examArrivalMinute", 30).coerceIn(0, 59),
        enableSaturdayClasses = s.optBoolean("enableSaturdayClasses", false),
        schedulePresetsJson = s.optString("schedulePresetsJson", ""),
        lessonNotificationConfigJson = s.optString("lessonNotificationConfigJson", "")
    )
}

/**
 * 同期で表現できる時間割の位置か。
 * 曜日は月(1)〜土(6)。土曜授業が無効でも [SchedulerRepository.ensureLessonRows] は
 * 土曜行を常に生成して同期ペイロードへ含めるため、6を不正とすると
 * 競合マージが必ず失敗し、同じリモートで失敗が連鎖する（Issue #5/#7）。
 * 日曜(7)以降・時限範囲外は表現できないため不正とする。
 */
internal fun isValidSyncLessonPosition(dayOfWeek: Int, slotIndex: Int): Boolean =
    dayOfWeek in 1..6 && slotIndex in 0..11

internal data class SyncLessonImport(
    val lessons: List<LessonEntity>,
    /** 年度・学期不一致や曜日・時限不正などで隔離した行数。 */
    val quarantinedCount: Int
)

/**
 * 1パーティション分の時間割行を解析する。不正行は例外で全体を落とさず隔離し、
 * 正常行だけを返す（冪等: 同じ入力からは常に同じ結果になる）。
 */
internal fun parseSyncLessons(
    arr: org.json.JSONArray,
    partition: LessonSyncPartition
): SyncLessonImport {
    val lessons = mutableListOf<LessonEntity>()
    var quarantined = 0
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i)
        if (obj == null ||
            obj.optInt("academicYear") != partition.academicYear ||
            obj.optString("timetableTerm") != partition.term.name ||
            !isValidSyncLessonPosition(obj.optInt("dayOfWeek"), obj.optInt("slotIndex"))
        ) {
            quarantined++
            continue
        }
        lessons += LessonEntity(
            academicYear = partition.academicYear,
            timetableTerm = partition.term,
            dayOfWeek = obj.optInt("dayOfWeek"),
            slotIndex = obj.optInt("slotIndex"),
            mode = runCatching { LessonMode.valueOf(obj.optString("mode", "WEEKLY")) }
                .getOrElse { LessonMode.WEEKLY },
            weeklySubject = obj.optString("weeklySubject", ""),
            weeklyTeacher = obj.optString("weeklyTeacher", ""),
            weeklyLocation = obj.optString("weeklyLocation", "").takeIf { it.isNotBlank() },
            aSubject = obj.optString("aSubject", ""),
            aTeacher = obj.optString("aTeacher", ""),
            aLocation = obj.optString("aLocation", "").takeIf { it.isNotBlank() },
            bSubject = obj.optString("bSubject", ""),
            bTeacher = obj.optString("bTeacher", ""),
            bLocation = obj.optString("bLocation", "").takeIf { it.isNotBlank() }
        )
    }
    return SyncLessonImport(lessons, quarantined)
}

/**
 * 取り込み結果を保存する行の集合を決める。
 *
 * 隔離が無い場合は取り込み行だけを返し、削除（行が無いこと）も反映される。
 * 隔離がある場合は、取り込み行に無いことを削除とみなさず、正常行で
 * 上書きされない既存行を保持する。全行隔離・年度不一致でも既存行は
 * 消えず、空の時間割が他端末へ伝播しない。
 */
internal fun mergeImportedLessonsPreservingExistingOnQuarantine(
    existing: List<LessonEntity>,
    imported: List<LessonEntity>,
    quarantinedCount: Int
): List<LessonEntity> {
    if (quarantinedCount <= 0) return imported
    val importedKeys = imported.map { it.lessonKey() }.toSet()
    return imported + existing.filter { it.lessonKey() !in importedKeys }
}
