package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.InternalFeatureFlags
import jp.linkserver.nittcsc.logic.CLASS_SLOTS
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarDayOverrideState
import jp.linkserver.nittcsc.logic.InitialSetupDraft
import jp.linkserver.nittcsc.logic.forTimetable
import jp.linkserver.nittcsc.logic.validateCalendarRulePattern
import jp.linkserver.nittcsc.logic.ExportRange
import jp.linkserver.nittcsc.logic.GeneratedLesson
import jp.linkserver.nittcsc.logic.JapaneseHolidayCalculator
import jp.linkserver.nittcsc.logic.LessonKey
import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.TimetableTerm
import jp.linkserver.nittcsc.logic.academicYearEnd
import jp.linkserver.nittcsc.logic.academicYearForDate
import jp.linkserver.nittcsc.logic.academicYearStart
import jp.linkserver.nittcsc.logic.applyChangedLesson
import jp.linkserver.nittcsc.logic.firstSemesterRange
import jp.linkserver.nittcsc.logic.formatExamPeriodLabel
import jp.linkserver.nittcsc.logic.generateClassSlots
import jp.linkserver.nittcsc.logic.shouldAdvanceAcademicYear
import jp.linkserver.nittcsc.logic.timetableTermForDate
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.temporal.TemporalAdjusters

class SchedulerRepository(
    private val db: AppDatabase,
    private val uiDesignPreferences: UiDesignPreferences,
    /** カレンダー判定結果の端末ローカル保存用。無い経路（テスト等）では同期対象外として扱う。 */
    internal val appContext: android.content.Context? = null
) {

    private val dao: SchedulerDao = db.schedulerDao()
    private val dataTransfer = SchedulerDataTransfer(this, db)

    /**
     * settings への書き込みは内容が実際に変わった場合のみ行う。
     * 同一内容の upsert でも Room の無効化通知が発火し、同期の誤 dirty
     * （dirtyAt 前進）になるため（[changedDayTypeRows] の説明参照）。
     * 実際に書いた場合のみ true。
     */
    private suspend fun upsertSettingsIfChanged(settings: SettingsEntity): Boolean {
        if (dao.getSettings() == settings) return false
        dao.upsertSettings(settings)
        return true
    }

    companion object {
        private const val MAX_FUTURE_META_DRIFT_MS = 5 * 60 * 1000L
        const val DATASET_TASKS = "tasks"
        const val DATASET_PLANS = "plans"
        const val DATASET_LESSONS = "lessons"
        const val DATASET_DAY_TYPES = "dayTypes"
        const val DATASET_LONG_BREAKS = "longBreaks"
        const val DATASET_CANCELLED_LESSONS = "cancelledLessons"
        const val DATASET_CHANGED_LESSONS = "changedLessons"
        const val DATASET_LESSON_NOTES = "lessonNotes"
        const val DATASET_EXAM_TIMETABLES = "examTimetables"
        const val DATASET_CALENDAR_AUTOMATION = "calendarAutomation"
        const val DATASET_SETTINGS = "settings"
        const val DATASET_NOTIFICATION_EXCLUSIONS = "lessonNotificationExclusions"
        val SYNC_DATASET_KEYS = listOf(
            DATASET_TASKS,
            DATASET_PLANS,
            DATASET_LESSONS,
            DATASET_DAY_TYPES,
            DATASET_LONG_BREAKS,
            DATASET_CANCELLED_LESSONS,
            DATASET_CHANGED_LESSONS,
            DATASET_LESSON_NOTES,
            DATASET_EXAM_TIMETABLES,
            DATASET_CALENDAR_AUTOMATION,
            DATASET_SETTINGS,
            DATASET_NOTIFICATION_EXCLUSIONS
        )
    }

    val settingsFlow: Flow<SettingsEntity?> = dao.observeSettings()
    val uiDesignModeFlow: Flow<UiDesignMode> = uiDesignPreferences.uiDesignMode.map { mode ->
        mode.effective(InternalFeatureFlags.MATERIAL_3_EXPRESSIVE)
    }
    val appThemeModeFlow: Flow<AppThemeMode> = uiDesignPreferences.appThemeMode
    val expressiveWarningAcknowledgedFlow: Flow<Boolean> =
        uiDesignPreferences.expressiveWarningAcknowledged
    val dayTypesFlow: Flow<List<DayTypeEntity>> = dao.observeDayTypes()
    /** Issue #4: 端末ローカルのカレンダー判定状態（同期対象外）。 */
    val calendarDayOverrideFlow: StateFlow<CalendarDayOverrideState> =
        CalendarDayOverrideStore.stateFlow

    /**
     * 保存行へカレンダー判定を重ねた実効 DayType 一覧。
     * 手動編集（toggleDayType 等）は保存行そのものを扱うため、ここを通さない。
     */
    internal suspend fun effectiveDayTypes(settings: SettingsEntity): Map<LocalDate, DayTypeEntity> =
        CalendarDayOverride.applyCalendarDayOverride(
            dayTypes = dao.getDayTypesOnce(),
            state = CalendarDayOverrideStore.current(),
            enableSaturdayClasses = settings.enableSaturdayClasses,
            longBreakRanges = dao.getLongBreaksOnce().map { it.startDate..it.endDate },
            termStart = settings.termStart,
            termEnd = settings.termEnd,
        ).associateBy { it.date }

    internal suspend fun effectiveDayTypeEntity(
        date: LocalDate,
        settings: SettingsEntity? = null,
    ): DayTypeEntity? {
        val stored = dao.getDayType(date)
        val state = CalendarDayOverrideStore.current()
        if (!state.active) return stored
        val resolvedSettings = settings ?: dao.getSettings() ?: return stored
        return CalendarDayOverride.resolveDayTypeEntity(
            stored = stored,
            date = date,
            state = state,
            enableSaturdayClasses = resolvedSettings.enableSaturdayClasses,
            isLongBreak = dao.getLongBreaksOnce().any { date in it.startDate..it.endDate },
        )
    }
    val cancelledLessonsFlow: Flow<List<CancelledLessonEntity>> = dao.observeCancelledLessons()
    val changedLessonsFlow: Flow<List<ChangedLessonEntity>> = dao.observeChangedLessons()
    val lessonNotesFlow: Flow<List<LessonNoteEntity>> = dao.observeLessonNotes()
    val examDaySchedulesFlow: Flow<List<ExamDayScheduleEntity>> = dao.observeExamDaySchedules()
    val examLessonsFlow: Flow<List<ExamLessonEntity>> = dao.observeExamLessons()
    val lessonNotificationExclusionsFlow: Flow<List<LessonNotificationExclusionEntity>> = dao.observeLessonNotificationExclusions()
    val longBreaksFlow: Flow<List<LongBreakEntity>> = dao.observeLongBreaks()
    val lessonsFlow: Flow<List<LessonEntity>> = dao.observeLessons()
    val tasksFlow: Flow<List<TaskEntity>> = dao.observeTasks()
    val incompleteTasksFlow: Flow<List<TaskEntity>> = dao.observeIncompleteTasks()
    val plansFlow: Flow<List<PlanEntity>> = dao.observePlans()
    val incompletePlansFlow: Flow<List<PlanEntity>> = dao.observeIncompletePlans()
    val syncProfileFlow: Flow<SyncProfileEntity?> = dao.observeSyncProfile()
    val syncRegisteredDevicesFlow: Flow<List<SyncRegisteredDeviceEntity>> = dao.observeSyncRegisteredDevices()

    suspend fun initialize(today: LocalDate = LocalDate.now()) {
        db.withTransaction {
            var settings = dao.getSettings() ?: defaultSettings(today)
            val normalizedActiveYear = settings.activeAcademicYear.takeIf { it > 0 }
                ?: academicYearForDate(settings.termStart)
            if (normalizedActiveYear != settings.activeAcademicYear) {
                settings = settings.copy(activeAcademicYear = normalizedActiveYear)
            }
            if (shouldAdvanceAcademicYear(settings.activeAcademicYear, today)) {
                val academicYear = academicYearForDate(today)
                settings = settings.copy(
                    activeAcademicYear = academicYear,
                    termStart = academicYearStart(academicYear),
                    termEnd = academicYearEnd(academicYear)
                )
                touchSyncDatasetMeta(DATASET_DAY_TYPES)
            }
            if (
                !InternalFeatureFlags.NATURAL_LANGUAGE_TASK_ADD &&
                settings.enableNaturalLanguageTaskAdd
            ) {
                settings = settings.copy(enableNaturalLanguageTaskAdd = false)
            }
            if (!InternalFeatureFlags.INITIAL_SETUP && !settings.initialSetupCompleted) {
                settings = settings.copy(initialSetupCompleted = true)
            }
            if (!InternalFeatureFlags.SPECIAL_TIMETABLE_TOGGLES &&
                (!settings.enableAbTimetable || !settings.enableExamTimetable)
            ) {
                settings = settings.copy(enableAbTimetable = true, enableExamTimetable = true)
            }
            upsertSettingsIfChanged(settings)
            if (ensureLessonRows(settings.activeAcademicYear, TimetableTerm.entries.toSet())) {
                touchSyncDatasetMeta(
                    *TimetableTerm.entries.map {
                        LessonSyncPartition(settings.activeAcademicYear, it).datasetKey
                    }.toTypedArray()
                )
            }
            syncDayTypes()
        }
    }

    suspend fun refreshAcademicYear(today: LocalDate = LocalDate.now()): Boolean =
        db.withTransaction {
            var settings = dao.getSettings() ?: defaultSettings(today)
            val normalizedActiveYear = settings.activeAcademicYear.takeIf { it > 0 }
                ?: academicYearForDate(settings.termStart)
            if (normalizedActiveYear != settings.activeAcademicYear) {
                settings = settings.copy(activeAcademicYear = normalizedActiveYear)
            }
            val advanced = shouldAdvanceAcademicYear(settings.activeAcademicYear, today)
            if (advanced) {
                val academicYear = academicYearForDate(today)
                settings = settings.copy(
                    activeAcademicYear = academicYear,
                    termStart = academicYearStart(academicYear),
                    termEnd = academicYearEnd(academicYear)
                )
            }
            // 復帰のたびに呼ばれるため、無変化なら settings も day_types も書かない。
            upsertSettingsIfChanged(settings)
            val rowsChanged = ensureLessonRows(
                settings.activeAcademicYear,
                TimetableTerm.entries.toSet()
            )
            val dayTypesChanged = syncDayTypes()
            if (advanced || dayTypesChanged) {
                touchSyncDatasetMeta(DATASET_DAY_TYPES)
            }
            if (rowsChanged) touchSyncDatasetMeta(
                *TimetableTerm.entries.map {
                    LessonSyncPartition(settings.activeAcademicYear, it).datasetKey
                }.toTypedArray()
            )
            advanced
        }

    suspend fun hasPendingLegacyTimetableSelection(): Boolean =
        dao.getSettings()?.pendingLegacyTimetableYear != null

    suspend fun assignLegacyTimetableTo(term: TimetableTerm): Boolean = db.withTransaction {
        val settings = dao.getSettings() ?: return@withTransaction false
        val academicYear = settings.pendingLegacyTimetableYear ?: return@withTransaction false
        if (term == TimetableTerm.SECOND) {
            val secondTerm = dao.getLessonsOnce().filter {
                it.academicYear == academicYear && it.timetableTerm == TimetableTerm.SECOND
            }
            // 新しい学期に入力済みの授業がある場合は上書きしない。
            if (secondTerm.any { it.hasEnteredLessonContent() }) return@withTransaction false
            dao.deleteLessonsForPartition(academicYear, TimetableTerm.SECOND)
            // 行の ID を保持し、既存の課題・予定との関連付けを維持する。
            dao.moveFirstTermLessonsToSecond(academicYear)
        }

        ensureLessonRows(academicYear, TimetableTerm.entries.toSet())
        upsertSettingsIfChanged(settings.copy(pendingLegacyTimetableYear = null))
        touchSyncDatasetMeta(
            LessonSyncPartition(academicYear, TimetableTerm.FIRST).datasetKey,
            LessonSyncPartition(academicYear, TimetableTerm.SECOND).datasetKey
        )
        true
    }

    private fun LessonEntity.hasEnteredLessonContent(): Boolean =
        mode != LessonMode.WEEKLY ||
            weeklySubject.isNotBlank() || weeklyTeacher.isNotBlank() || !weeklyLocation.isNullOrBlank() ||
            aSubject.isNotBlank() || aTeacher.isNotBlank() || !aLocation.isNullOrBlank() ||
            bSubject.isNotBlank() || bTeacher.isNotBlank() || !bLocation.isNullOrBlank()

    suspend fun prepareNextAcademicYear(today: LocalDate = LocalDate.now()): Boolean {
        refreshAcademicYear(today)
        return db.withTransaction {
            var settings = dao.getSettings() ?: return@withTransaction false
            if (settings.activeAcademicYear <= 0) {
                settings = settings.copy(
                    activeAcademicYear = academicYearForDate(settings.termStart)
                )
                upsertSettingsIfChanged(settings)
            }
            val targetAcademicYear = settings.activeAcademicYear + 1
            val rowsChanged = ensureLessonRows(
                targetAcademicYear,
                setOf(TimetableTerm.FIRST)
            )
            val dayTypesChanged = syncDayTypes()
            if (rowsChanged) {
                touchSyncDatasetMeta(
                    LessonSyncPartition(targetAcademicYear, TimetableTerm.FIRST).datasetKey
                )
            }
            if (dayTypesChanged) touchSyncDatasetMeta(DATASET_DAY_TYPES)
            rowsChanged
        }
    }

    suspend fun updateTerm(startDate: LocalDate, endDate: LocalDate): Boolean {
        return db.withTransaction {
            var current = dao.getSettings() ?: defaultSettings(LocalDate.now())
            val normalizedStart = minOf(startDate, endDate)
            val normalizedEnd = maxOf(startDate, endDate)
            val activeAcademicYear = current.activeAcademicYear.takeIf { it > 0 }
                ?: academicYearForDate(current.termStart)
            if (
                normalizedStart.isBefore(academicYearStart(activeAcademicYear)) ||
                normalizedEnd.isAfter(academicYearEnd(activeAcademicYear))
            ) {
                return@withTransaction false
            }
            if (current.activeAcademicYear != activeAcademicYear) {
                current = current.copy(activeAcademicYear = activeAcademicYear)
            }
            val settingsChanged = upsertSettingsIfChanged(
                current.copy(
                    termStart = normalizedStart,
                    termEnd = normalizedEnd
                )
            )
            val dayTypesChanged = syncDayTypes()
            if (settingsChanged || dayTypesChanged) {
                touchSyncDatasetMeta(DATASET_DAY_TYPES)
            }
            true
        }
    }

    suspend fun updateScheduleSettings(
        periodsPerDay: Int,
        periodDurationMin: Int,
        breakBetweenPeriodsMin: Int,
        lunchBreakMin: Int,
        lunchAfterPeriod: Int,
        firstPeriodStartHour: Int,
        firstPeriodStartMinute: Int,
        periodLabelStyle: PeriodLabelStyle,
        arrivalHour: Int,
        arrivalMinute: Int,
        departureHour: Int,
        departureMinute: Int
    ) {
        db.withTransaction {
            val current = dao.getSettings() ?: return@withTransaction
            val settingsChanged = upsertSettingsIfChanged(
                current.copy(
                    periodsPerDay = periodsPerDay,
                    periodDurationMin = periodDurationMin,
                    breakBetweenPeriodsMin = breakBetweenPeriodsMin,
                    lunchBreakMin = lunchBreakMin,
                    lunchAfterPeriod = lunchAfterPeriod,
                    firstPeriodStartHour = firstPeriodStartHour,
                    firstPeriodStartMinute = firstPeriodStartMinute,
                    useKosenMode = periodLabelStyle == PeriodLabelStyle.PAIR_KOSHI,
                    periodLabelStyle = periodLabelStyle,
                    arrivalHour = arrivalHour,
                    arrivalMinute = arrivalMinute,
                    arrivalTimeAuto = arrivalHour < 0,
                    departureHour = departureHour,
                    departureMinute = departureMinute
                )
            )
            val rowsChanged = ensureLessonRows()
            if (settingsChanged || rowsChanged) {
                touchSyncDatasetMeta(DATASET_LESSONS)
            }
        }
    }

    suspend fun completeInitialSetup(draft: InitialSetupDraft) {
        db.withTransaction {
            val current = requireNotNull(dao.getSettings())
            check(!current.initialSetupCompleted)
            upsertSettingsIfChanged(draft.applyTo(current))
            ensureLessonRows()
            syncDayTypes()
            touchSyncDatasetMeta(DATASET_LESSONS, DATASET_DAY_TYPES)
        }
    }

    suspend fun toggleAbTimetable(enabled: Boolean) {
        db.withTransaction {
            val current = dao.getSettings() ?: return@withTransaction
            upsertSettingsIfChanged(current.copy(enableAbTimetable = enabled))
        }
    }

    suspend fun toggleExamTimetable(enabled: Boolean) {
        db.withTransaction {
            val current = dao.getSettings() ?: return@withTransaction
            upsertSettingsIfChanged(current.copy(enableExamTimetable = enabled))
        }
    }

    suspend fun toggleSemesterTimetables(enabled: Boolean) {
        db.withTransaction {
            val current = dao.getSettings() ?: return@withTransaction
            upsertSettingsIfChanged(current.copy(enableSemesterTimetables = enabled))
            ensureLessonRows()
        }
    }

    suspend fun updateSecondTermStart(month: Int, day: Int) {
        require(jp.linkserver.nittcsc.logic.validSecondTermStart(month, day))
        db.withTransaction {
            val current = dao.getSettings() ?: return@withTransaction
            val settingsChanged = upsertSettingsIfChanged(
                current.copy(secondTermStartMonth = month, secondTermStartDay = day)
            )
            val dayTypesChanged = syncDayTypes()
            if (settingsChanged || dayTypesChanged) {
                touchSyncDatasetMeta(DATASET_DAY_TYPES)
            }
        }
    }

    suspend fun toggleLocalAi(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(enableLocalAi = enabled))
    }

    suspend fun toggleNaturalLanguageTaskAdd(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(
            current.copy(
                enableNaturalLanguageTaskAdd =
                    enabled && InternalFeatureFlags.NATURAL_LANGUAGE_TASK_ADD
            )
        )
    }

    suspend fun updateExamTimetableSettings(
        periodsPerDay: Int,
        periodDurationMin: Int,
        breakBetweenPeriodsMin: Int,
        lunchBreakMin: Int,
        lunchAfterPeriod: Int,
        firstPeriodStartHour: Int,
        firstPeriodStartMinute: Int,
        arrivalHour: Int,
        arrivalMinute: Int
    ) {
        val current = dao.getSettings() ?: return
        val normalizedPeriods = periodsPerDay.coerceIn(1, 12)
        upsertSettingsIfChanged(
            current.copy(
                examPeriodsPerDay = normalizedPeriods,
                examPeriodDurationMin = periodDurationMin.coerceIn(10, 180),
                examBreakBetweenPeriodsMin = breakBetweenPeriodsMin.coerceIn(0, 120),
                examLunchBreakMin = lunchBreakMin.coerceIn(0, 180),
                examLunchAfterPeriod = lunchAfterPeriod.coerceIn(0, normalizedPeriods),
                examFirstPeriodStartHour = firstPeriodStartHour.coerceIn(0, 23),
                examFirstPeriodStartMinute = firstPeriodStartMinute.coerceIn(0, 59),
                examArrivalHour = arrivalHour.coerceIn(0, 23),
                examArrivalMinute = arrivalMinute.coerceIn(0, 59)
            )
        )
    }

    suspend fun saveExamDaySchedule(
        schedule: ExamDayScheduleEntity,
        lessons: List<ExamLessonEntity>
    ) {
        db.withTransaction {
            val normalizedLessons = lessons
                .filter { it.date == schedule.date }
                .sortedBy { it.slotIndex }
            if (saveExamSchedulesDiff(listOf(schedule), normalizedLessons)) {
                touchSyncDatasetMeta(DATASET_EXAM_TIMETABLES)
            }
        }
    }

    suspend fun saveExamPeriodSchedules(
        schedules: List<ExamDayScheduleEntity>,
        lessons: List<ExamLessonEntity>
    ) {
        if (schedules.isEmpty()) return
        db.withTransaction {
            val targetDates = schedules.map { it.date }.toSet()
            val normalizedLessons = lessons
                .filter { it.date in targetDates }
                .sortedWith(compareBy<ExamLessonEntity> { it.date }.thenBy { it.slotIndex })
            if (saveExamSchedulesDiff(schedules, normalizedLessons)) {
                touchSyncDatasetMeta(DATASET_EXAM_TIMETABLES)
            }
        }
    }

    /**
     * 試験日程・試験授業を差分だけ書く（全消し＋再投入は同一内容でも
     * 無効化通知が発火し誤 dirty になる）。対象日について、希望に無い
     * 既存の試験授業は削除する。実際に書いた場合のみ true。
     * updatedAt だけの差は内容の変化とみなさない。
     */
    private suspend fun saveExamSchedulesDiff(
        schedules: List<ExamDayScheduleEntity>,
        lessons: List<ExamLessonEntity>
    ): Boolean {
        var changed = false
        val existingSchedules = dao.getExamDaySchedulesOnce().associateBy { it.date }
        for (schedule in schedules) {
            val existing = existingSchedules[schedule.date]
            if (existing == null || !existing.sameContentAs(schedule)) {
                dao.upsertExamDaySchedule(schedule)
                changed = true
            }
        }
        val targetDates = schedules.map { it.date }.toSet()
        val existingLessons = dao.getExamLessonsOnce()
            .filter { it.date in targetDates }
            .associateBy { it.date to it.slotIndex }
        val desiredKeys = lessons.mapTo(mutableSetOf()) { it.date to it.slotIndex }
        // 希望に無い既存行は日単位で消し、残す行は後段の差分 upsert で戻す。
        // ただし消す行が無い日は触らない（同一内容の再保存で書かないため）。
        val datesWithRemovedLessons = existingLessons.keys
            .filter { it !in desiredKeys }
            .mapTo(mutableSetOf()) { it.first }
        for (date in datesWithRemovedLessons) {
            dao.deleteExamLessonsForDate(date)
            changed = true
        }
        val lessonsToWrite = changedRows(
            existingByKey = existingLessons.filterKeys { it.first !in datesWithRemovedLessons },
            desired = lessons,
            key = { it.date to it.slotIndex },
            sameContent = { existing, desired -> existing.sameContentAs(desired) }
        )
        if (lessonsToWrite.isNotEmpty()) {
            dao.upsertExamLessons(lessonsToWrite)
            changed = true
        }
        return changed
    }

    suspend fun updateExamLessonMemo(date: LocalDate, slotIndex: Int, text: String) {
        db.withTransaction {
            val lesson = dao.getExamLesson(date, slotIndex) ?: return@withTransaction
            val normalizedText = text.trim()
            if (lesson.memo == normalizedText) return@withTransaction
            dao.upsertExamLessons(
                listOf(
                    lesson.copy(
                        memo = normalizedText,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            )
            touchSyncDatasetMeta(DATASET_EXAM_TIMETABLES)
        }
    }

    suspend fun deleteExamDaySchedule(date: LocalDate) {
        db.withTransaction {
            val hasSchedule = dao.getExamDaySchedule(date) != null
            val hasLessons = dao.getExamLessonsForDate(date).isNotEmpty()
            if (!hasSchedule && !hasLessons) return@withTransaction
            if (hasLessons) dao.deleteExamLessonsForDate(date)
            if (hasSchedule) dao.deleteExamDaySchedule(date)
            touchSyncDatasetMeta(DATASET_EXAM_TIMETABLES)
        }
    }

    suspend fun toggleDrawerNavigation(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(useDrawerNavigation = enabled))
    }

    suspend fun toggleShowSyncButton(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(showSyncButton = enabled))
    }

    suspend fun updateUiDesignMode(mode: UiDesignMode) {
        uiDesignPreferences.setUiDesignMode(
            mode.effective(InternalFeatureFlags.MATERIAL_3_EXPRESSIVE)
        )
    }

    suspend fun updateAppThemeMode(mode: AppThemeMode) {
        uiDesignPreferences.setAppThemeMode(mode)
    }

    suspend fun acknowledgeExpressiveWarning() {
        uiDesignPreferences.acknowledgeExpressiveWarning()
    }

    suspend fun toggleAddTasksToCalendar(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(addTasksToCalendar = enabled))
    }

    suspend fun toggleSyncLessonsToCalendar(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(syncLessonsToCalendar = enabled))
    }

    suspend fun enableSyncLessonsToCalendar(start: LocalDate, end: LocalDate) {
        val current = dao.getSettings() ?: return
        val normalizedStart = minOf(start, end)
        val normalizedEnd = maxOf(start, end)
        upsertSettingsIfChanged(
            current.copy(
                syncLessonsToCalendar = true,
                lessonCalendarSyncStart = normalizedStart,
                lessonCalendarSyncEnd = normalizedEnd
            )
        )
    }

    suspend fun updateLessonCalendarSyncRange(start: LocalDate, end: LocalDate) {
        val current = dao.getSettings() ?: return
        val normalizedStart = minOf(start, end)
        val normalizedEnd = maxOf(start, end)
        upsertSettingsIfChanged(
            current.copy(
                lessonCalendarSyncStart = normalizedStart,
                lessonCalendarSyncEnd = normalizedEnd
            )
        )
    }

    suspend fun toggleCurrentTimeMarker(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(showCurrentTimeMarker = enabled))
    }

    suspend fun toggleUnifyTaskPlanView(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(unifyTaskPlanView = enabled))
    }

    suspend fun toggleShowWeekdayOnDates(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(showWeekdayOnDates = enabled))
    }

    suspend fun toggleTlsSync(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(enableTlsSync = enabled))
    }

    suspend fun toggleAdvancedTimeSettingsUi(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(useAdvancedTimeSettingsUi = enabled))
    }

    suspend fun toggleLessonStartNotifications(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(lessonStartNotificationEnabled = enabled))
    }

    suspend fun updateLessonStartNotificationMinutesBefore(minutesBefore: Int) {
        val current = dao.getSettings() ?: return
        val normalized = minutesBefore.coerceIn(0, 360)
        val config = current.lessonNotificationCustomization()
        val starts = config.startTriggers.toMutableList().also { list ->
            if (list.isNotEmpty()) list[0] = list[0].copy(minutesBefore = normalized)
        }
        upsertSettingsIfChanged(
            current.copy(
                lessonStartNotificationMinutesBefore = normalized,
                lessonNotificationConfigJson = encodeLessonNotificationCustomization(
                    config.copy(startTriggers = starts)
                )
            )
        )
    }

    suspend fun toggleSaturdayClasses(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        val settingsChanged =
            upsertSettingsIfChanged(current.copy(enableSaturdayClasses = enabled))
        var saturdaysChanged = false
        if (enabled) {
            val existing = dao.getDayTypesOnce().associateBy { it.date }
            val desired = buildList {
                var date = current.termStart
                while (!date.isAfter(current.termEnd)) {
                    if (date.dayOfWeek == DayOfWeek.SATURDAY) {
                        add(DayTypeEntity(date = date, dayType = DayType.A))
                    }
                    date = date.plusDays(1)
                }
            }
            val changed = changedDayTypeRows(existing, desired)
            if (changed.isNotEmpty()) {
                dao.upsertDayTypes(changed)
                saturdaysChanged = true
            }
        }
        ensureLessonRows()
        val dayTypesChanged = syncDayTypes()
        if (settingsChanged || saturdaysChanged || dayTypesChanged) {
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun saveSchedulePreset(name: String) {
        val current = dao.getSettings() ?: return
        val normalizedName = name.trim()
        if (normalizedName.isBlank()) return
        val presets = current.schedulePresets().toMutableList()
        val existingIndex = presets.indexOfFirst { it.name.equals(normalizedName, ignoreCase = true) }
        val id = presets.getOrNull(existingIndex)?.id ?: java.util.UUID.randomUUID().toString()
        val preset = SchedulePreset.fromSettings(current, id, normalizedName).copy(
            calendarPattern = presets.getOrNull(existingIndex)?.calendarPattern.orEmpty(),
            isCalendarDefault = presets.getOrNull(existingIndex)?.isCalendarDefault ?: false
        )
        if (existingIndex >= 0) {
            presets[existingIndex] = preset
        } else if (presets.size < 5) {
            presets += preset
        } else {
            return
        }
        upsertSettingsIfChanged(current.copy(schedulePresetsJson = encodeSchedulePresets(presets)))
    }

    suspend fun deleteSchedulePreset(id: String) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(
            current.copy(
                schedulePresetsJson = encodeSchedulePresets(current.schedulePresets().filterNot { it.id == id })
            )
        )
    }

    /** カレンダー自動切替の対応付けを更新する。既定（通常）は最大1件に保つ。 */
    suspend fun updateSchedulePresetCalendarRule(id: String, pattern: String, isDefault: Boolean) {
        // 空一致・不正な正規表現は保存しない（UI でも検証する二重防御）。
        if (validateCalendarRulePattern(pattern) != null) return
        val current = dao.getSettings() ?: return
        val presets = current.schedulePresets().map { preset ->
            when {
                preset.id == id -> preset.copy(
                    calendarPattern = pattern.trim().take(200),
                    isCalendarDefault = isDefault
                )
                isDefault -> preset.copy(isCalendarDefault = false)
                else -> preset
            }
        }
        upsertSettingsIfChanged(current.copy(schedulePresetsJson = encodeSchedulePresets(presets)))
    }

    /** 実際に設定を変更した場合のみ true（自動切替の再適用・通知再登録の空回り防止）。 */
    suspend fun applySchedulePreset(id: String): Boolean {
        val current = dao.getSettings() ?: return false
        val preset = current.schedulePresets().firstOrNull { it.id == id } ?: return false
        return applyScheduleFields(preset)
    }

    /**
     * 時程フィールドだけを全体設定へ反映する。カレンダー自動切替が
     * 「自動適用前の時程」スナップショット（端末ローカル保持）を復元する
     * ときにも使う。実際に変更した場合のみ true。
     */
    suspend fun applyScheduleFields(preset: SchedulePreset): Boolean {
        val current = dao.getSettings() ?: return false
        if (current.periodsPerDay == preset.periodsPerDay &&
            current.periodDurationMin == preset.periodDurationMin &&
            current.breakBetweenPeriodsMin == preset.breakBetweenPeriodsMin &&
            current.lunchBreakMin == preset.lunchBreakMin &&
            current.lunchAfterPeriod == preset.lunchAfterPeriod.coerceIn(0, preset.periodsPerDay) &&
            current.firstPeriodStartHour == preset.firstPeriodStartHour &&
            current.firstPeriodStartMinute == preset.firstPeriodStartMinute &&
            current.periodLabelStyle == preset.periodLabelStyle &&
            current.arrivalHour == preset.arrivalHour &&
            current.arrivalMinute == preset.arrivalMinute &&
            current.departureHour == preset.departureHour &&
            current.departureMinute == preset.departureMinute
        ) return false
        upsertSettingsIfChanged(
            current.copy(
                periodsPerDay = preset.periodsPerDay,
                periodDurationMin = preset.periodDurationMin,
                breakBetweenPeriodsMin = preset.breakBetweenPeriodsMin,
                lunchBreakMin = preset.lunchBreakMin,
                lunchAfterPeriod = preset.lunchAfterPeriod.coerceIn(0, preset.periodsPerDay),
                firstPeriodStartHour = preset.firstPeriodStartHour,
                firstPeriodStartMinute = preset.firstPeriodStartMinute,
                periodLabelStyle = preset.periodLabelStyle,
                useKosenMode = preset.periodLabelStyle == PeriodLabelStyle.PAIR_KOSHI,
                arrivalHour = preset.arrivalHour,
                arrivalMinute = preset.arrivalMinute,
                departureHour = preset.departureHour,
                departureMinute = preset.departureMinute
            )
        )
        ensureLessonRows()
        return true
    }

    suspend fun updateLessonNotificationCustomization(config: LessonNotificationCustomization) {
        val current = dao.getSettings() ?: return
        val normalizedStarts = (0..1).map { index ->
            config.startTriggers.getOrNull(index)
                ?: LessonNotificationCustomization.defaults(current.lessonStartNotificationMinutesBefore).startTriggers[index]
        }
        val normalizedEnds = (0..1).map { index ->
            config.endTriggers.getOrNull(index)
                ?: LessonNotificationCustomization.defaults(current.lessonStartNotificationMinutesBefore).endTriggers[index]
        }
        val normalized = config.copy(startTriggers = normalizedStarts, endTriggers = normalizedEnds)
        upsertSettingsIfChanged(
            current.copy(
                lessonStartNotificationMinutesBefore = normalizedStarts.first().minutesBefore.coerceIn(0, 360),
                lessonNotificationConfigJson = encodeLessonNotificationCustomization(normalized)
            )
        )
    }

    suspend fun toggleLessonStartNotificationLiveUpdates(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(lessonStartNotificationLiveUpdatesEnabled = enabled))
    }

    suspend fun toggleLessonStartNotificationProgressCountsDown(enabled: Boolean) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(lessonStartNotificationProgressCountsDown = enabled))
    }

    suspend fun updateLessonStartNotificationLiveUpdateEarlyMinutes(minutes: Int) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(
            current.copy(
                lessonStartNotificationLiveUpdateEarlyMinutes = minutes.coerceIn(0, 5)
            )
        )
    }

    suspend fun updateLessonStartNotificationChipMode(mode: LessonStartNotificationChipMode) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(lessonStartNotificationChipMode = mode))
    }

    suspend fun upsertLessonNotificationExclusion(
        subject: String,
        teacher: String?,
        matchTeacher: Boolean
    ) {
        val normalizedSubject = subject.trim()
        if (normalizedSubject.isBlank()) return
        val desired = LessonNotificationExclusionEntity(
            subject = normalizedSubject,
            teacher = teacher?.trim()?.takeIf { it.isNotEmpty() },
            matchTeacher = matchTeacher && !teacher.isNullOrBlank()
        )
        if (dao.getLessonNotificationExclusionsOnce().any { it.sameContentAs(desired) }) return
        dao.upsertLessonNotificationExclusion(desired)
    }

    suspend fun deleteLessonNotificationExclusion(exclusionId: Long) {
        if (dao.getLessonNotificationExclusionsOnce().none { it.id == exclusionId }) return
        dao.deleteLessonNotificationExclusion(exclusionId)
    }

    suspend fun updateHfToken(token: String?) {
        val current = dao.getSettings() ?: return
        upsertSettingsIfChanged(current.copy(hfToken = token))
    }

    suspend fun toggleDayType(date: LocalDate) {
        db.withTransaction {
            val existing = dao.getDayType(date)
            val current = existing?.dayType ?: DayType.A
            val next = when (current) {
                DayType.A -> DayType.B
                DayType.B -> DayType.HOLIDAY
                DayType.HOLIDAY -> DayType.A
            }
            dao.upsertDayType(
                DayTypeEntity(
                    date = date,
                    dayType = next,
                    overrideLessonDayOfWeek = existing?.overrideLessonDayOfWeek,
                    overrideLessonDayType = existing?.overrideLessonDayType,
                    holidaySpecialLabel = if (next == DayType.HOLIDAY) existing?.holidaySpecialLabel else null
                )
            )
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun upsertDayType(date: LocalDate, dayType: DayType) {
        db.withTransaction {
            val existing = dao.getDayType(date)
            val desired = DayTypeEntity(
                date = date,
                dayType = dayType,
                overrideLessonDayOfWeek = existing?.overrideLessonDayOfWeek,
                overrideLessonDayType = existing?.overrideLessonDayType,
                holidaySpecialLabel = if (dayType == DayType.HOLIDAY) existing?.holidaySpecialLabel else null
            )
            if (existing == desired) return@withTransaction
            dao.upsertDayType(desired)
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun upsertDayTypes(dates: List<LocalDate>, dayType: DayType) {
        db.withTransaction {
            val existing = dao.getDayTypesOnce().associateBy { it.date }
            val entities = dates.distinct().map { date ->
                DayTypeEntity(
                    date = date,
                    dayType = dayType,
                    overrideLessonDayOfWeek = existing[date]?.overrideLessonDayOfWeek,
                    overrideLessonDayType = existing[date]?.overrideLessonDayType,
                    holidaySpecialLabel = if (dayType == DayType.HOLIDAY) existing[date]?.holidaySpecialLabel else null
                )
            }
            val changed = changedDayTypeRows(existing, entities)
            if (changed.isNotEmpty()) {
                dao.upsertDayTypes(changed)
                touchSyncDatasetMeta(DATASET_DAY_TYPES)
            }
        }
    }

    suspend fun upsertLessonOverride(date: LocalDate, dayOfWeek: Int, dayType: DayType) {
        db.withTransaction {
            val existing = dao.getDayType(date)
            val saturdayDisabled = date.dayOfWeek == DayOfWeek.SATURDAY &&
                dao.getSettings()?.enableSaturdayClasses != true
            val currentDayType = existing?.dayType ?: if (
                saturdayDisabled ||
                date.dayOfWeek == DayOfWeek.SUNDAY ||
                JapaneseHolidayCalculator.isHoliday(date)
            ) {
                DayType.HOLIDAY
            } else {
                DayType.A
            }
            val shouldClearOverride = dayOfWeek == date.dayOfWeek.value && dayType == currentDayType

            val desired = if (shouldClearOverride) {
                DayTypeEntity(
                    date = date,
                    dayType = currentDayType,
                    overrideLessonDayOfWeek = null,
                    overrideLessonDayType = null,
                    holidaySpecialLabel = if (currentDayType == DayType.HOLIDAY) existing?.holidaySpecialLabel else null
                )
            } else {
                DayTypeEntity(
                    date = date,
                    dayType = dayType,
                    overrideLessonDayOfWeek = dayOfWeek,
                    overrideLessonDayType = dayType,
                    holidaySpecialLabel = if (dayType == DayType.HOLIDAY) existing?.holidaySpecialLabel else null
                )
            }
            if (existing == desired) return@withTransaction
            dao.upsertDayType(desired)
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun updateHolidaySpecialLabel(date: LocalDate, label: HolidaySpecialLabel?) {
        db.withTransaction {
            val existing = dao.getDayType(date)
            if (existing == null && label == null) return@withTransaction
            val desired = if (label == null) {
                requireNotNull(existing).copy(holidaySpecialLabel = null)
            } else {
                (existing ?: DayTypeEntity(date = date, dayType = DayType.HOLIDAY)).copy(
                    dayType = DayType.HOLIDAY,
                    overrideLessonDayOfWeek = null,
                    overrideLessonDayType = null,
                    holidaySpecialLabel = label
                )
            }
            if (existing == desired) return@withTransaction
            dao.upsertDayType(desired)
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun clearLessonOverride(date: LocalDate) {
        db.withTransaction {
            val existing = dao.getDayType(date) ?: return@withTransaction
            val desired = existing.copy(
                overrideLessonDayOfWeek = null,
                overrideLessonDayType = null
            )
            if (existing == desired) return@withTransaction
            dao.upsertDayType(desired)
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun setLessonCancelled(date: LocalDate, slotIndex: Int, cancelled: Boolean) {
        db.withTransaction {
            val existing = dao.getCancelledLesson(date, slotIndex)
            if (cancelled == (existing != null)) return@withTransaction
            if (cancelled) {
                dao.upsertCancelledLesson(CancelledLessonEntity(date = date, slotIndex = slotIndex))
            } else {
                dao.deleteCancelledLesson(date, slotIndex)
            }
            touchSyncDatasetMeta(DATASET_CANCELLED_LESSONS)
        }
    }

    suspend fun upsertChangedLesson(
        date: LocalDate,
        slotIndex: Int,
        subject: String,
        teacher: String,
        location: String?
    ) {
        db.withTransaction {
            val desired = ChangedLessonEntity(
                date = date,
                slotIndex = slotIndex,
                subject = subject.trim(),
                teacher = teacher.trim(),
                location = location?.trim()?.takeIf { it.isNotEmpty() }
            )
            val existing = dao.getChangedLesson(date, slotIndex)
            if (existing != null && existing.sameContentAs(desired)) return@withTransaction
            dao.upsertChangedLesson(desired)
            touchSyncDatasetMeta(DATASET_CHANGED_LESSONS)
        }
    }

    suspend fun deleteChangedLesson(date: LocalDate, slotIndex: Int) {
        db.withTransaction {
            if (dao.getChangedLesson(date, slotIndex) == null) return@withTransaction
            dao.deleteChangedLesson(date, slotIndex)
            touchSyncDatasetMeta(DATASET_CHANGED_LESSONS)
        }
    }

    suspend fun upsertLessonNote(date: LocalDate, slotIndex: Int, text: String) {
        val trimmed = text.trim()
        db.withTransaction {
            val existing = dao.getLessonNote(date, slotIndex)
            if (trimmed.isBlank()) {
                if (existing == null) return@withTransaction
                dao.deleteLessonNote(date, slotIndex)
            } else {
                if (existing?.text == trimmed) return@withTransaction
                dao.upsertLessonNote(
                    LessonNoteEntity(
                        date = date,
                        slotIndex = slotIndex,
                        text = trimmed,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            touchSyncDatasetMeta(DATASET_LESSON_NOTES)
        }
    }

    suspend fun deleteLessonNote(date: LocalDate, slotIndex: Int) {
        db.withTransaction {
            if (dao.getLessonNote(date, slotIndex) == null) return@withTransaction
            dao.deleteLessonNote(date, slotIndex)
            touchSyncDatasetMeta(DATASET_LESSON_NOTES)
        }
    }

    suspend fun upsertLongBreak(id: Long?, name: String, startDate: LocalDate, endDate: LocalDate) {
        db.withTransaction {
            val correctedStart = minOf(startDate, endDate)
            val correctedEnd = maxOf(startDate, endDate)
            val desired = LongBreakEntity(
                id = id ?: 0,
                name = name,
                startDate = correctedStart,
                endDate = correctedEnd
            )
            val existing = if (desired.id != 0L) {
                dao.getLongBreaksOnce().firstOrNull { it.id == desired.id }
            } else {
                null
            }
            if (existing == desired) return@withTransaction
            dao.upsertLongBreak(desired)
            val dayTypesChanged = syncDayTypes()
            touchSyncDatasetMeta(DATASET_LONG_BREAKS)
            if (dayTypesChanged) touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun deleteLongBreak(longBreak: LongBreakEntity) {
        db.withTransaction {
            if (dao.getLongBreaksOnce().none { it.id == longBreak.id }) return@withTransaction
            dao.deleteLongBreak(longBreak)
            val dayTypesChanged = syncDayTypes()
            touchSyncDatasetMeta(DATASET_LONG_BREAKS)
            if (dayTypesChanged) touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
    }

    suspend fun upsertLesson(
        academicYear: Int,
        timetableTerm: TimetableTerm,
        dayOfWeek: Int,
        slotIndex: Int,
        draft: LessonDraft
    ) {
        db.withTransaction {
            val existing = dao.getLesson(academicYear, timetableTerm, dayOfWeek, slotIndex)
            // A/B無効時の通常入力はA側を編集し、非表示のB側は保持する。
            if (dao.getSettings()?.enableAbTimetable == false &&
                existing?.mode == LessonMode.ALTERNATING && draft.mode == LessonMode.WEEKLY
            ) {
                val desired = existing.copy(
                    aSubject = draft.weeklySubject.trim(),
                    aTeacher = draft.weeklyTeacher.trim(),
                    aLocation = draft.weeklyLocation.trim().takeIf { it.isNotEmpty() }
                )
                if (desired != existing) {
                    dao.upsertLesson(desired)
                    touchSyncDatasetMeta(LessonSyncPartition(academicYear, timetableTerm).datasetKey)
                }
                return@withTransaction
            }
            val weeklySubject = draft.weeklySubject.trim()
            val weeklyTeacher = draft.weeklyTeacher.trim()
            val weeklyLocation = draft.weeklyLocation.trim().takeIf { it.isNotEmpty() }
            val aSubject = draft.aSubject.trim()
            val aTeacher = draft.aTeacher.trim()
            val aLocation = draft.aLocation.trim().takeIf { it.isNotEmpty() }
            val bSubject = draft.bSubject.trim()
            val bTeacher = draft.bTeacher.trim()
            val bLocation = draft.bLocation.trim().takeIf { it.isNotEmpty() }
            val desired = LessonEntity(
                id = existing?.id ?: 0,
                academicYear = academicYear,
                timetableTerm = timetableTerm,
                dayOfWeek = dayOfWeek,
                slotIndex = slotIndex,
                mode = draft.mode,
                weeklySubject = if (draft.mode == LessonMode.WEEKLY) weeklySubject else "",
                weeklyTeacher = if (draft.mode == LessonMode.WEEKLY) weeklyTeacher else "",
                weeklyLocation = if (draft.mode == LessonMode.WEEKLY) weeklyLocation else null,
                aSubject = if (draft.mode == LessonMode.ALTERNATING) aSubject else "",
                aTeacher = if (draft.mode == LessonMode.ALTERNATING) aTeacher else "",
                aLocation = if (draft.mode == LessonMode.ALTERNATING) aLocation else null,
                bSubject = if (draft.mode == LessonMode.ALTERNATING) bSubject else "",
                bTeacher = if (draft.mode == LessonMode.ALTERNATING) bTeacher else "",
                bLocation = if (draft.mode == LessonMode.ALTERNATING) bLocation else null
            )
            if (existing == desired) return@withTransaction
            dao.upsertLesson(desired)
            touchSyncDatasetMeta(LessonSyncPartition(academicYear, timetableTerm).datasetKey)
        }
    }

    /**
     * 期間内の day_types 行を再構築する。起動・復帰・生成のたびに呼ばれるため、
     * 内容が変わった行だけを書く（無条件 upsert は同期の誤 dirty になる）。
     * 実際に書いた行がある場合のみ true。
     */
    suspend fun syncDayTypes(): Boolean {
        val settings = dao.getSettings() ?: return false
        val longBreaks = dao.getLongBreaksOnce()
        val breakRanges = longBreaks.map { it.startDate..it.endDate }
        val existing = dao.getDayTypesOnce().associateBy { it.date }

        val activeAcademicYear = settings.activeAcademicYear.takeIf { it > 0 }
            ?: academicYearForDate(settings.termStart)
        val preparedNextAcademicYear = (activeAcademicYear + 1).takeIf { academicYear ->
            dao.countLessons(academicYear, TimetableTerm.FIRST) > 0
        }
        val ranges = buildList {
            add(settings.termStart..settings.termEnd)
            preparedNextAcademicYear?.let {
                add(firstSemesterRange(it, settings.secondTermStartMonth, settings.secondTermStartDay))
            }
        }

        val rebuilt = mutableListOf<DayTypeEntity>()
        for (date in ranges.flatMap { range -> range.start.toDateRange(range.endInclusive) }.distinct()) {
            val autoHoliday = isAutoHoliday(date, breakRanges, settings.enableSaturdayClasses)
            val manual = existing[date]
            val resolved = when {
                autoHoliday -> DayType.HOLIDAY
                manual != null -> manual.dayType
                else -> DayType.A
            }
            rebuilt += DayTypeEntity(
                date = date,
                dayType = resolved,
                overrideLessonDayOfWeek = if (autoHoliday) null else manual?.overrideLessonDayOfWeek,
                overrideLessonDayType = if (autoHoliday) null else manual?.overrideLessonDayType,
                holidaySpecialLabel = if (resolved == DayType.HOLIDAY) manual?.holidaySpecialLabel else null
            )
        }

        val changed = changedDayTypeRows(existing, rebuilt)
        if (changed.isEmpty()) return false
        dao.upsertDayTypes(changed)
        // 再構築で内容が実際に変わった場合のみメタ時刻を進める
        // （初回生成で相手の新しいAB表に勝たないため）。
        if (existing.isNotEmpty()) {
            touchSyncDatasetMeta(DATASET_DAY_TYPES)
        }
        return true
    }

    suspend fun generateLessons(range: ExportRange, today: LocalDate = LocalDate.now()): List<GeneratedLesson> {
        syncDayTypes()

        val settings = dao.getSettings() ?: return emptyList()
        val dayTypeMap = effectiveDayTypes(settings)
        val lessons = dao.getLessonsOnce().map { it.forTimetable(settings.enableAbTimetable) }
            .associateBy { it.lessonKey() }
        val cancelledLessons = dao.getCancelledLessonsOnce()
            .mapTo(mutableSetOf()) { it.date to it.slotIndex }
        val examLessonsByDate = dao.getExamLessonsOnce().groupBy { it.date }
        val examScheduleDates = dao.getExamDaySchedulesOnce()
            .map { it.date }
            .filterTo(mutableSetOf()) { date ->
                settings.enableExamTimetable && examLessonsByDate[date].orEmpty().any { it.hasEnteredContent() } &&
                    dayTypeMap[date]?.holidaySpecialLabel?.usesExamTimetable == true
            }

        val dateBounds = when (range) {
            is ExportRange.Custom -> range.start..range.end
            is ExportRange.ThisWeek -> {
                // 週表示でも過去日は含めない:
                // 平日: 今日〜今週金曜 / 土日: 次週月曜〜次週金曜
                val startDate = when (today.dayOfWeek) {
                    DayOfWeek.SUNDAY -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                    DayOfWeek.SATURDAY -> if (
                        settings.enableSaturdayClasses ||
                        (CalendarDayOverrideStore.current().active &&
                            dayTypeMap[today]?.dayType != DayType.HOLIDAY)
                    ) today else today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                    else -> today
                }
                val weekStart = startDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val weekEnd = weekStart.plusDays(
                    if (settings.enableSaturdayClasses ||
                        CalendarDayOverrideStore.current().active
                    ) 5 else 4
                )
                maxOf(startDate, settings.termStart)..minOf(weekEnd, settings.termEnd)
            }
        }

        if (dateBounds.start > dateBounds.endInclusive) return emptyList()

        return buildList {
            for (date in dateBounds.start.toDateRange(dateBounds.endInclusive)) {
                if (date in examScheduleDates) {
                    examLessonsByDate[date].orEmpty()
                        .sortedBy { it.slotIndex }
                        .filter { it.subject.isNotBlank() }
                        .forEach { exam ->
                            add(
                                GeneratedLesson(
                                    date = date,
                                    slot = jp.linkserver.nittcsc.logic.ClassSlot(
                                        index = exam.slotIndex,
                                        label = formatExamPeriodLabel(
                                            exam.slotIndex,
                                            settings.periodLabelStyle
                                        ),
                                        start = LocalTime.of(exam.startHour, exam.startMinute),
                                        end = LocalTime.of(exam.endHour, exam.endMinute)
                                    ),
                                    subject = exam.subject,
                                    teacher = exam.teacher
                                )
                            )
                        }
                    continue
                }
                if (date.dayOfWeek == DayOfWeek.SUNDAY) continue

                val dayTypeEntity = dayTypeMap[date]
                val dayType = dayTypeEntity?.dayType ?: DayType.A
                if (dayType == DayType.HOLIDAY) continue

                val dayKey = dayTypeEntity?.overrideLessonDayOfWeek ?: date.dayOfWeek.value
                val lessonDayType = dayTypeEntity?.overrideLessonDayType ?: dayType
                val slots = generateClassSlots(
                    settings.periodsPerDay, settings.periodDurationMin, settings.breakBetweenPeriodsMin,
                    settings.lunchBreakMin, settings.firstPeriodStartHour, settings.firstPeriodStartMinute,
                    settings.periodLabelStyle, settings.lunchAfterPeriod
                )
                for (slot in slots) {
                    if ((date to slot.index) in cancelledLessons) continue
                    val timetableTerm = timetableTermForDate(
                        date, settings.enableSemesterTimetables,
                        settings.secondTermStartMonth, settings.secondTermStartDay
                    )
                    val lesson = lessons[
                        LessonKey(academicYearForDate(date), timetableTerm, dayKey, slot.index)
                    ] ?: continue
                    val resolved = dao.getChangedLesson(date, slot.index)?.let {
                        ResolvedLesson(it.subject, it.teacher, it.location)
                    } ?: resolveLesson(lessonDayType, lesson) ?: continue
                    if (resolved.subject.isBlank()) continue

                    add(
                        GeneratedLesson(
                            date = date,
                            slot = slot,
                            subject = resolved.subject,
                            teacher = resolved.teacher
                        )
                    )
                }
            }
        }
    }

    /** 不足している授業行だけを補う。実際に書いた場合のみ true。 */
    internal suspend fun ensureLessonRows(): Boolean {
        val settings = dao.getSettings() ?: return false
        val activeAcademicYear = settings.activeAcademicYear.takeIf { it > 0 }
            ?: academicYearForDate(settings.termStart)
        return ensureLessonRows(activeAcademicYear, TimetableTerm.entries.toSet())
    }

    private suspend fun ensureLessonRows(
        academicYear: Int,
        timetableTerms: Set<TimetableTerm>
    ): Boolean {
        val periodsPerDay = dao.getSettings()?.periodsPerDay ?: 4
        val existing = dao.getLessonsOnce().associateBy { it.lessonKey() }
        var changed = false
        for (timetableTerm in timetableTerms) {
            for (day in 1..6) {
                for (slot in 0 until periodsPerDay) {
                    val key = LessonKey(academicYear, timetableTerm, day, slot)
                    if (key !in existing) {
                        dao.upsertLesson(
                            LessonEntity(
                                academicYear = academicYear,
                                timetableTerm = timetableTerm,
                                dayOfWeek = day,
                                slotIndex = slot,
                                mode = LessonMode.WEEKLY,
                                weeklySubject = "",
                                weeklyTeacher = "",
                                weeklyLocation = null,
                                aSubject = "",
                                aTeacher = "",
                                aLocation = null,
                                bSubject = "",
                                bTeacher = "",
                                bLocation = null
                            )
                        )
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    private fun resolveLesson(dayType: DayType, lesson: LessonEntity): ResolvedLesson? {
        return when (lesson.mode) {
            LessonMode.WEEKLY -> {
                if (lesson.weeklySubject.isBlank()) null
                else ResolvedLesson(lesson.weeklySubject, lesson.weeklyTeacher, lesson.weeklyLocation)
            }

            LessonMode.ALTERNATING -> {
                when (dayType) {
                    DayType.A -> {
                        if (lesson.aSubject.isBlank()) null
                        else ResolvedLesson(lesson.aSubject, lesson.aTeacher, lesson.aLocation)
                    }

                    DayType.B -> {
                        if (lesson.bSubject.isBlank()) null
                        else ResolvedLesson(lesson.bSubject, lesson.bTeacher, lesson.bLocation)
                    }

                    DayType.HOLIDAY -> null
                }
            }
        }
    }

    private suspend fun resolveBaseLessonForDate(date: LocalDate, slotIndex: Int): ResolvedLesson? {
        if (date.dayOfWeek == DayOfWeek.SUNDAY) return null
        val settings = dao.getSettings()
        val dayTypeEntity = effectiveDayTypeEntity(date, settings)
        val dayType = dayTypeEntity?.dayType ?: DayType.A
        if (dayType == DayType.HOLIDAY) return null
        val lessonDayOfWeek = dayTypeEntity?.overrideLessonDayOfWeek ?: date.dayOfWeek.value
        val lessonDayType = dayTypeEntity?.overrideLessonDayType ?: dayType
        val timetableTerm = timetableTermForDate(
            date,
            settings?.enableSemesterTimetables == true,
            settings?.secondTermStartMonth ?: 10,
            settings?.secondTermStartDay ?: 1
        )
        val lesson = dao.getLesson(
            academicYearForDate(date),
            timetableTerm,
            lessonDayOfWeek,
            slotIndex
        ) ?: return null
        return resolveLesson(lessonDayType, lesson.forTimetable(settings?.enableAbTimetable != false))
    }

    private suspend fun resolveEffectiveLessonForDate(date: LocalDate, slotIndex: Int): ResolvedLesson? {
        if (date.dayOfWeek == DayOfWeek.SUNDAY) return null
        val dayType = effectiveDayTypeEntity(date)?.dayType ?: DayType.A
        if (dayType == DayType.HOLIDAY) return null
        return applyChangedLesson(
            baseLesson = resolveBaseLessonForDate(date, slotIndex),
            changedLesson = dao.getChangedLesson(date, slotIndex)
        )
    }

    private fun defaultSettings(today: LocalDate): SettingsEntity {
        val fiscalStartYear = if (today.month.value >= Month.APRIL.value) today.year else today.year - 1
        return SettingsEntity(
            id = 1,
            termStart = LocalDate.of(fiscalStartYear, Month.APRIL, 1),
            termEnd = LocalDate.of(fiscalStartYear + 1, Month.MARCH, 31),
            activeAcademicYear = fiscalStartYear,
            initialSetupCompleted = !InternalFeatureFlags.INITIAL_SETUP,
            arrivalHour = 8,
            arrivalMinute = 30
        )
    }

    private fun isAutoHoliday(
        date: LocalDate,
        breakRanges: List<ClosedRange<LocalDate>>,
        enableSaturdayClasses: Boolean
    ): Boolean {
        val nonLessonWeekend = date.dayOfWeek == DayOfWeek.SUNDAY ||
            (date.dayOfWeek == DayOfWeek.SATURDAY && !enableSaturdayClasses)
        val longBreak = breakRanges.any { date in it }
        return nonLessonWeekend || longBreak || JapaneseHolidayCalculator.isHoliday(date)
    }

    internal fun clampFutureMetaTimestamp(value: Long, now: Long): Long {
        return value.coerceAtMost(now + MAX_FUTURE_META_DRIFT_MS)
    }

    /** カレンダー判定結果の発行時にメタ時刻を進める。 */
    suspend fun touchCalendarAutomationMeta() {
        touchSyncDatasetMeta(DATASET_CALENDAR_AUTOMATION)
    }

    internal suspend fun touchSyncDatasetMeta(vararg datasetKeys: String) {
        if (datasetKeys.isEmpty()) return
        val now = System.currentTimeMillis()
        val existingByKey = dao.getAllSyncDatasetMeta().associateBy { it.datasetKey }
        val expandedKeys = datasetKeys.flatMap { key ->
            if (key == DATASET_LESSONS) {
                dao.getLessonsOnce().map { lesson ->
                    LessonSyncPartition(lesson.academicYear, lesson.timetableTerm).datasetKey
                }.distinct()
            } else listOf(key)
        }
        dao.upsertSyncDatasetMetaList(
            expandedKeys.distinct().map { key ->
                val previous = existingByKey[key]?.lastUpdatedAt ?: 0L
                SyncDatasetMetaEntity(
                    datasetKey = key,
                    lastUpdatedAt = clampFutureMetaTimestamp(maxOf(now, previous + 1L), now),
                    lastUpdatedByDeviceId = ""
                )
            }
        )
    }

    // Task管理メソッド

    suspend fun upsertTask(task: TaskEntity): TaskEntity {
        return db.withTransaction {
            if (task.id != 0L) {
                val existing = dao.getTaskById(task.id)
                if (existing != null && existing.sameContentAs(task)) {
                    return@withTransaction existing
                }
            }
            val persistedTask = task.copy(updatedAt = System.currentTimeMillis())
            val rowId = dao.upsertTask(persistedTask)
            touchSyncDatasetMeta(DATASET_TASKS)
            if (persistedTask.id == 0L && rowId > 0L) {
                persistedTask.copy(id = rowId)
            } else {
                persistedTask
            }
        }
    }

    suspend fun upsertTasks(tasks: List<TaskEntity>) {
        if (tasks.isEmpty()) return
        db.withTransaction {
            val existingById = dao.getTasksOnce().associateBy { it.id }
            val changed = tasks.filter { task ->
                val existing = if (task.id != 0L) existingById[task.id] else null
                existing == null || !existing.sameContentAs(task)
            }
            if (changed.isEmpty()) return@withTransaction
            val now = System.currentTimeMillis()
            dao.upsertTasks(changed.map { it.copy(updatedAt = now) })
            touchSyncDatasetMeta(DATASET_TASKS)
        }
    }

    suspend fun getTaskById(id: Long): TaskEntity? {
        return dao.getTaskById(id)
    }

    suspend fun getTasksByDate(date: LocalDate): List<TaskEntity> {
        return dao.getTasksByDate(date)
    }

    suspend fun getTasksInRange(fromDate: LocalDate, toDate: LocalDate): List<TaskEntity> {
        return dao.getTasksInRange(fromDate, toDate)
    }

    suspend fun getIncompleteTasksOnce(): List<TaskEntity> {
        return dao.getIncompleteTasksOnce()
    }

    suspend fun getTasksByLessonId(lessonId: Long): List<TaskEntity> {
        return dao.getTasksByLessonId(lessonId)
    }

    suspend fun deleteTask(taskId: Long) {
        db.withTransaction {
            if (dao.getTaskById(taskId) == null) return@withTransaction
            dao.deleteTask(taskId)
            touchSyncDatasetMeta(DATASET_TASKS)
        }
    }

    suspend fun deleteTasksByLessonId(lessonId: Long) {
        db.withTransaction {
            if (dao.getTasksByLessonId(lessonId).isEmpty()) return@withTransaction
            dao.deleteTasksByLessonId(lessonId)
            touchSyncDatasetMeta(DATASET_TASKS)
        }
    }

    suspend fun markTaskAsComplete(taskId: Long, completedDate: LocalDate = LocalDate.now()) {
        db.withTransaction {
            val task = dao.getTaskById(taskId) ?: return@withTransaction
            if (task.isCompleted && task.completedDate == completedDate) return@withTransaction
            dao.upsertTask(task.copy(isCompleted = true, completedDate = completedDate, updatedAt = System.currentTimeMillis()))
            touchSyncDatasetMeta(DATASET_TASKS)
        }
    }

    suspend fun markTaskAsIncomplete(taskId: Long) {
        db.withTransaction {
            val task = dao.getTaskById(taskId) ?: return@withTransaction
            if (!task.isCompleted && task.completedDate == null) return@withTransaction
            dao.upsertTask(task.copy(isCompleted = false, completedDate = null, updatedAt = System.currentTimeMillis()))
            touchSyncDatasetMeta(DATASET_TASKS)
        }
    }

    // Plan管理メソッド

    suspend fun upsertPlan(plan: PlanEntity): PlanEntity {
        return db.withTransaction {
            if (plan.id != 0L) {
                val existing = dao.getPlanById(plan.id)
                if (existing != null && existing.sameContentAs(plan)) {
                    return@withTransaction existing
                }
            }
            val persistedPlan = plan.copy(updatedAt = System.currentTimeMillis())
            val rowId = dao.upsertPlan(persistedPlan)
            touchSyncDatasetMeta(DATASET_PLANS)
            if (persistedPlan.id == 0L && rowId > 0L) {
                persistedPlan.copy(id = rowId)
            } else {
                persistedPlan
            }
        }
    }

    suspend fun upsertPlans(plans: List<PlanEntity>) {
        if (plans.isEmpty()) return
        db.withTransaction {
            val existingById = dao.getPlansOnce().associateBy { it.id }
            val changed = plans.filter { plan ->
                val existing = if (plan.id != 0L) existingById[plan.id] else null
                existing == null || !existing.sameContentAs(plan)
            }
            if (changed.isEmpty()) return@withTransaction
            val now = System.currentTimeMillis()
            dao.upsertPlans(changed.map { it.copy(updatedAt = now) })
            touchSyncDatasetMeta(DATASET_PLANS)
        }
    }

    suspend fun getPlanById(id: Long): PlanEntity? {
        return dao.getPlanById(id)
    }

    suspend fun getPlansByDate(date: LocalDate): List<PlanEntity> {
        return dao.getPlansByDate(date)
    }

    suspend fun getPlansInRange(fromDate: LocalDate, toDate: LocalDate): List<PlanEntity> {
        return dao.getPlansInRange(fromDate, toDate)
    }

    suspend fun getIncompletePlansOnce(): List<PlanEntity> {
        return dao.getIncompletePlansOnce()
    }

    suspend fun getPlansByLessonId(lessonId: Long): List<PlanEntity> {
        return dao.getPlansByLessonId(lessonId)
    }

    suspend fun deletePlan(planId: Long) {
        db.withTransaction {
            if (dao.getPlanById(planId) == null) return@withTransaction
            dao.deletePlan(planId)
            touchSyncDatasetMeta(DATASET_PLANS)
        }
    }

    suspend fun deletePlansByLessonId(lessonId: Long) {
        db.withTransaction {
            if (dao.getPlansByLessonId(lessonId).isEmpty()) return@withTransaction
            dao.deletePlansByLessonId(lessonId)
            touchSyncDatasetMeta(DATASET_PLANS)
        }
    }

    suspend fun markPlanAsComplete(planId: Long, completedDate: LocalDate = LocalDate.now()) {
        db.withTransaction {
            val plan = dao.getPlanById(planId) ?: return@withTransaction
            if (plan.isCompleted && plan.completedDate == completedDate) return@withTransaction
            dao.upsertPlan(plan.copy(isCompleted = true, completedDate = completedDate, updatedAt = System.currentTimeMillis()))
            touchSyncDatasetMeta(DATASET_PLANS)
        }
    }

    suspend fun markPlanAsIncomplete(planId: Long) {
        db.withTransaction {
            val plan = dao.getPlanById(planId) ?: return@withTransaction
            if (!plan.isCompleted && plan.completedDate == null) return@withTransaction
            dao.upsertPlan(plan.copy(isCompleted = false, completedDate = null, updatedAt = System.currentTimeMillis()))
            touchSyncDatasetMeta(DATASET_PLANS)
        }
    }

    /**
     * targetDateのためにlessonIdで学科と教師を解決するか、
     * 課題のuseTeacherMatchingフラグに基づいて決定
     */
    suspend fun resolveTaskSubjectAndTeacher(
        task: TaskEntity,
        targetDate: LocalDate
    ): Pair<String, String>? {
        if (task.lessonId == null) {
            // 直接指定されたsubjectとteacherを使う
            return if (task.subject.isNotBlank()) {
                task.subject to (task.teacher ?: "")
            } else {
                null
            }
        }

        val settings = dao.getSettings()
        val timetableTerm = timetableTermForDate(
            targetDate,
            settings?.enableSemesterTimetables == true,
            settings?.secondTermStartMonth ?: 10,
            settings?.secondTermStartDay ?: 1
        )
        val lesson = dao.getLesson(
            academicYearForDate(targetDate),
            timetableTerm,
            getDayOfWeekForDate(targetDate),
            getSlotIndexForDate(targetDate)
        ) ?: return null

        // useTeacherMatchingがfalseの場合はSUBJECT_ONLYで学科のみを使う
        val dayType = effectiveDayTypeEntity(targetDate, settings)?.dayType ?: DayType.A
        val resolved = resolveLesson(dayType, lesson.forTimetable(settings?.enableAbTimetable != false)) ?: return null

        return if (task.useTeacherMatching) {
            // SUBJECT_AND_TEACHER: 学科と教師の両方を使う
            resolved.subject to resolved.teacher
        } else {
            // SUBJECT_ONLY: 学科のみを使う
            task.subject to (task.teacher ?: resolved.teacher)
        }
    }

    private fun getDayOfWeekForDate(date: LocalDate): Int {
        return date.dayOfWeek.value
    }

    private fun getSlotIndexForDate(date: LocalDate): Int {
        // これは実装が必要な場合に使用もここではsuspendなので、
        // 実際にはViewModelで処理する可能性が高い
        return 0 // プレースホルダー
    }

    /**
     * 学科と教師を条件に、fromDate 以降の最初のレッスン日を検索
     * @param subject 検索対象の学科
     * @param teacher 検索対象の教師（useTeacherMatchingがtrueの場合のみ使用）
     * @param useTeacherMatching true: 学科と教師の両方で検索、false: 学科のみで検索
     * @param fromDate 検索開始日（デフォルト: 今日）
     * @return マッチするレッスン日、見つからない場合はnull
     */
    suspend fun calculateNextLessonDate(
        subject: String,
        teacher: String?,
        useTeacherMatching: Boolean,
        fromDate: LocalDate = LocalDate.now()
    ): LocalDate? {
        return calculateNextLessonDateTime(subject, teacher, useTeacherMatching, fromDate)?.first
    }

    suspend fun calculateNextLessonDateTime(
        subject: String,
        teacher: String?,
        useTeacherMatching: Boolean,
        fromDate: LocalDate = LocalDate.now(),
        fromTime: LocalTime = LocalTime.now()
    ): Pair<LocalDate, LocalTime>? {
        val settings = dao.getSettings() ?: return null
        val strictTeacherMatching = useTeacherMatching && !teacher.isNullOrBlank()

        val slots = generateClassSlots(
            periodsPerDay = settings.periodsPerDay,
            periodDurationMin = settings.periodDurationMin,
            breakBetweenPeriodsMin = settings.breakBetweenPeriodsMin,
            lunchBreakMin = settings.lunchBreakMin,
            firstPeriodStartHour = settings.firstPeriodStartHour,
            firstPeriodStartMinute = settings.firstPeriodStartMinute,
            periodLabelStyle = settings.periodLabelStyle,
            lunchAfterPeriod = settings.lunchAfterPeriod
        )

        suspend fun search(requireTeacherMatch: Boolean): Pair<LocalDate, LocalTime>? {
            for (date in fromDate.toDateRange(settings.termEnd)) {
                if (date.dayOfWeek == DayOfWeek.SUNDAY) continue

                val dayTypeEntity = effectiveDayTypeEntity(date, settings)
                val dayType = dayTypeEntity?.dayType ?: DayType.A
                if (dayType == DayType.HOLIDAY) continue

                for (slot in slots) {
                    if (date == fromDate && slot.start < fromTime) continue
                    val slotIndex = slot.index
                    if (dao.getCancelledLesson(date, slotIndex) != null) continue
                    val resolved = resolveEffectiveLessonForDate(date, slotIndex) ?: continue

                    val matches = lessonMatchesSearch(
                        resolved = resolved,
                        subject = subject,
                        teacher = teacher,
                        requireTeacherMatch = requireTeacherMatch
                    )

                    if (matches) return date to slot.start
                }
            }
            return null
        }

        return search(strictTeacherMatching) ?: if (strictTeacherMatching) search(false) else null
    }

    suspend fun calculatePreviousLessonDateTime(
        subject: String,
        teacher: String?,
        useTeacherMatching: Boolean,
        fromDate: LocalDate = LocalDate.now(),
        currentTime: LocalTime = LocalTime.now()
    ): Pair<LocalDate, LocalTime>? {
        val settings = dao.getSettings() ?: return null
        val strictTeacherMatching = useTeacherMatching && !teacher.isNullOrBlank()

        val slots = generateClassSlots(
            periodsPerDay = settings.periodsPerDay,
            periodDurationMin = settings.periodDurationMin,
            breakBetweenPeriodsMin = settings.breakBetweenPeriodsMin,
            lunchBreakMin = settings.lunchBreakMin,
            firstPeriodStartHour = settings.firstPeriodStartHour,
            firstPeriodStartMinute = settings.firstPeriodStartMinute,
            periodLabelStyle = settings.periodLabelStyle,
            lunchAfterPeriod = settings.lunchAfterPeriod
        )

        suspend fun search(requireTeacherMatch: Boolean): Pair<LocalDate, LocalTime>? {
            var date = fromDate
            while (date >= settings.termStart) {
                if (date.dayOfWeek == DayOfWeek.SUNDAY) {
                    date = date.minusDays(1)
                    continue
                }

                val dayTypeEntity = effectiveDayTypeEntity(date, settings)
                val dayType = dayTypeEntity?.dayType ?: DayType.A
                if (dayType == DayType.HOLIDAY) {
                    date = date.minusDays(1)
                    continue
                }

                for (slot in slots.sortedByDescending { it.index }) {
                    if (date == fromDate && slot.start >= currentTime) continue
                    val slotIndex = slot.index
                    if (dao.getCancelledLesson(date, slotIndex) != null) continue
                    val resolved = resolveEffectiveLessonForDate(date, slotIndex) ?: continue

                    val matches = lessonMatchesSearch(
                        resolved = resolved,
                        subject = subject,
                        teacher = teacher,
                        requireTeacherMatch = requireTeacherMatch
                    )

                    if (matches) return date to slot.start
                }

                date = date.minusDays(1)
            }

            return null
        }

        return search(strictTeacherMatching) ?: if (strictTeacherMatching) search(false) else null
    }

    suspend fun calculateNextLessonDateTimeSkipCurrent(
        subject: String,
        teacher: String?,
        useTeacherMatching: Boolean,
        fromDate: LocalDate = LocalDate.now(),
        currentTime: LocalTime = LocalTime.now()
    ): Pair<LocalDate, LocalTime>? {
        val settings = dao.getSettings() ?: return null
        val strictTeacherMatching = useTeacherMatching && !teacher.isNullOrBlank()

        val slots = generateClassSlots(
            periodsPerDay = settings.periodsPerDay,
            periodDurationMin = settings.periodDurationMin,
            breakBetweenPeriodsMin = settings.breakBetweenPeriodsMin,
            lunchBreakMin = settings.lunchBreakMin,
            firstPeriodStartHour = settings.firstPeriodStartHour,
            firstPeriodStartMinute = settings.firstPeriodStartMinute,
            periodLabelStyle = settings.periodLabelStyle,
            lunchAfterPeriod = settings.lunchAfterPeriod
        )
        
        val startDate = fromDate

        suspend fun searchToday(requireTeacherMatch: Boolean): Pair<LocalDate, LocalTime>? {
            val dayTypeEntity = effectiveDayTypeEntity(startDate, settings)
            val dayType = dayTypeEntity?.dayType ?: DayType.A
            if (startDate.dayOfWeek != DayOfWeek.SUNDAY && dayType != DayType.HOLIDAY) {
                for (slot in slots) {
                    if (slot.start <= currentTime) continue

                    val slotIndex = slot.index
                    if (dao.getCancelledLesson(startDate, slotIndex) != null) continue
                    val resolved = resolveEffectiveLessonForDate(startDate, slotIndex) ?: continue

                    val matches = lessonMatchesSearch(
                        resolved = resolved,
                        subject = subject,
                        teacher = teacher,
                        requireTeacherMatch = requireTeacherMatch
                    )

                    if (matches) {
                        return startDate to slot.start
                    }
                }
            }
            return null
        }

        suspend fun searchAfterToday(requireTeacherMatch: Boolean): Pair<LocalDate, LocalTime>? {
            for (date in startDate.plusDays(1).toDateRange(settings.termEnd)) {
                if (date.dayOfWeek == DayOfWeek.SUNDAY) continue

                val dayTypeEntity = effectiveDayTypeEntity(date, settings)
                val dayType = dayTypeEntity?.dayType ?: DayType.A
                if (dayType == DayType.HOLIDAY) continue

                for (slot in slots) {
                    val slotIndex = slot.index
                    if (dao.getCancelledLesson(date, slotIndex) != null) continue
                    val resolved = resolveEffectiveLessonForDate(date, slotIndex) ?: continue

                    val matches = lessonMatchesSearch(
                        resolved = resolved,
                        subject = subject,
                        teacher = teacher,
                        requireTeacherMatch = requireTeacherMatch
                    )

                    if (matches) {
                        return date to slot.start
                    }
                }
            }
            return null
        }

        searchToday(strictTeacherMatching)?.let { return it }
        searchAfterToday(strictTeacherMatching)?.let { return it }

        if (strictTeacherMatching) {
            searchToday(false)?.let { return it }
            return searchAfterToday(false)
        }

        return null
    }

    private fun lessonMatchesSearch(
        resolved: ResolvedLesson,
        subject: String,
        teacher: String?,
        requireTeacherMatch: Boolean
    ): Boolean {
        val normalizedResolvedSubject = resolved.subject.trim()
        val normalizedSubject = subject.trim()
        if (normalizedResolvedSubject.isBlank() || normalizedSubject.isBlank()) return false
        if (!normalizedResolvedSubject.equals(normalizedSubject, ignoreCase = true)) return false

        if (!requireTeacherMatch) return true

        val normalizedTeacher = teacher?.trim().orEmpty()
        if (normalizedTeacher.isBlank()) return true

        val resolvedTeacher = resolved.teacher.trim()
        if (resolvedTeacher.equals(normalizedTeacher, ignoreCase = true)) return true

        val resolvedTeacherCandidates = resolvedTeacher
            .replace('，', '、')
            .replace(',', '、')
            .replace('　', ' ')
            .split('、', ' ')
            .map { it.trim() }
            .filter { it.isNotBlank() }

        return resolvedTeacherCandidates.any { it.equals(normalizedTeacher, ignoreCase = true) }
    }

    suspend fun exportAllData(forSync: Boolean = false): String = dataTransfer.exportAllData(forSync)

    suspend fun exportQrShare(selection: QrShareSelection): QrSharePayload =
        QrShareTransfer(this, db).export(selection)

    suspend fun importQrShare(payload: QrSharePayload, approvedNoteReplacements: Set<LessonNoteEntity> = emptySet()): QrShareImportedData =
        QrShareTransfer(this, db).import(payload, approvedNoteReplacements)

    suspend fun exportSyncPayload(includeSettings: Boolean = false): org.json.JSONObject =
        dataTransfer.exportSyncPayload(includeSettings)

    /** 戻り値は隔離した不正な時間割行の件数（0なら全件適用）。 */
    suspend fun applySyncPayload(
        payload: org.json.JSONObject,
        acceptSettings: Boolean = false,
    ): Int = db.withTransaction { dataTransfer.applySyncPayload(payload, acceptSettings) }

    suspend fun importAllData(json: String, requireSettings: Boolean = false) {
        dataTransfer.importAllData(json, requireSettings)
    }

    /**
     * MEGAスナップショット（全体payload + syncPayload）を1トランザクションで適用する。
     * 途中で失敗したら全体をロールバックし、半端に取り込んだ状態で
     * 次回も同じリモートに失敗し続けることを防ぐ。
     * 戻り値は隔離した不正な時間割行の件数。
     */
    suspend fun importCloudSnapshot(
        payload: String,
        syncPayload: org.json.JSONObject?
    ): Int = db.withTransaction {
        // 設定カテゴリ無効化時はスナップショットから settings が省略されるため必須にしない。
        // 欠落時は既存設定を保持する（キー欠落＝削除ではない）。
        dataTransfer.importAllData(
            payload, requireSettings = false, fromCloudSnapshot = true
        )
        // Version 3 keeps per-dataset metadata beside the full backup payload.
        // Restore it after legacy import timestamps have been generated.
        syncPayload?.let { dataTransfer.applySyncPayload(it, acceptSettings = true) } ?: 0
    }
}

private fun LocalDate.toDateRange(endDate: LocalDate): Sequence<LocalDate> {
    return generateSequence(this) { current ->
        current.plusDays(1).takeIf { !it.isAfter(endDate) }
    }
}
