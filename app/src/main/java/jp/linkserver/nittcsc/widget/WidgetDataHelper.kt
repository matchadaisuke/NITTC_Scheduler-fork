package jp.linkserver.nittcsc.widget

import android.content.Context
import jp.linkserver.nittcsc.data.AppDatabase
import jp.linkserver.nittcsc.data.CalendarDayOverrideStore
import jp.linkserver.nittcsc.data.ChangedLessonEntity
import jp.linkserver.nittcsc.data.DayType
import jp.linkserver.nittcsc.data.DayTypeEntity
import jp.linkserver.nittcsc.data.EffectiveSchoolSchedule
import jp.linkserver.nittcsc.data.ExamDayScheduleEntity
import jp.linkserver.nittcsc.data.ExamLessonEntity
import jp.linkserver.nittcsc.data.hasEnteredContent
import jp.linkserver.nittcsc.data.LessonEntity
import jp.linkserver.nittcsc.data.LessonMode
import jp.linkserver.nittcsc.data.lessonKey
import jp.linkserver.nittcsc.data.PlanEntity
import jp.linkserver.nittcsc.data.ResolvedLesson
import jp.linkserver.nittcsc.data.SettingsEntity
import jp.linkserver.nittcsc.data.TaskEntity
import jp.linkserver.nittcsc.logic.CLASS_SLOTS
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.forTimetable
import jp.linkserver.nittcsc.logic.ClassSlot
import jp.linkserver.nittcsc.logic.JapaneseHolidayCalculator
import jp.linkserver.nittcsc.logic.LessonKey
import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.academicYearForDate
import jp.linkserver.nittcsc.logic.applyChangedLesson
import jp.linkserver.nittcsc.logic.formatExamPeriodLabel
import jp.linkserver.nittcsc.logic.forExamTimetable
import jp.linkserver.nittcsc.logic.generateClassSlots
import jp.linkserver.nittcsc.logic.timetableTermForDate
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

data class WidgetData(
    val today: LocalDate,
    val settings: SettingsEntity?,
    val classSlots: List<ClassSlot>,
    val dayType: DayType,
    val dayTypeEntities: Map<LocalDate, DayTypeEntity>,
    val dayTypeMap: Map<LocalDate, DayType>,
    val cancelledLessons: Set<Pair<LocalDate, Int>>,
    val changedLessons: Map<Pair<LocalDate, Int>, ChangedLessonEntity>,
    val lessons: Map<LessonKey, LessonEntity>,
    val examDaySchedules: Map<LocalDate, ExamDayScheduleEntity>,
    val examLessons: Map<Pair<LocalDate, Int>, ExamLessonEntity>,
    val incompleteTasks: List<TaskEntity>,
    val incompletePlans: List<PlanEntity>,
    /**
     * 通知側と同じ実効時間割。土曜・学期外・試験・振替の判定をウィジェット独自に
     * 持たず、ここを正とする（設定が無いときだけ null）。
     */
    val effectiveSchedule: EffectiveSchoolSchedule? = null
) {
    // 1回の描画で同じ日をコマ数分引き直さないための短命キャッシュ。
    private val effectiveLessonsCache =
        java.util.concurrent.ConcurrentHashMap<LocalDate, Map<Int, ResolvedLesson>>()

    /** 実効時間割でその日に実際にある授業（休講は含まない）を slotIndex で引ける形で返す。 */
    fun effectiveLessonsOn(date: LocalDate): Map<Int, ResolvedLesson> {
        val schedule = effectiveSchedule ?: return emptyMap()
        return effectiveLessonsCache.getOrPut(date) {
            schedule.lessonsOn(date).associate { it.slotIndex to it.content }
        }
    }
}

data class NextLessonWidgetEntry(
    val date: LocalDate,
    val slot: ClassSlot,
    val lesson: ResolvedLesson,
    val tasks: List<TaskEntity>,
    val plans: List<PlanEntity>
)

object WidgetDataHelper {
    private const val TAG = "WidgetData"
    private const val LOAD_TIMEOUT_MS = 8_000L

    /** 直近の読み込み失敗の概要（ウィジェット上の案内表示に使う）。成功すると null に戻る。 */
    @Volatile
    internal var lastLoadError: String? = null

    /** 失敗時は握りつぶさずログへ残し、null を返す（キャンセルは再送出）。 */
    suspend fun loadOrNull(context: Context): WidgetData? = try {
        // 読み込みが固まると「読み込み中」のまま永遠に変わらないため、上限を設けて案内表示へ切り替える。
        val loaded = kotlinx.coroutines.withTimeoutOrNull(LOAD_TIMEOUT_MS) { load(context) }
        if (loaded == null) {
            android.util.Log.e(TAG, "Widget data load timed out after ${LOAD_TIMEOUT_MS}ms")
            lastLoadError = "Timeout"
        } else {
            lastLoadError = null
        }
        loaded
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        android.util.Log.e(TAG, "Widget data load failed", error)
        lastLoadError = error::class.java.simpleName
        null
    }

    suspend fun load(context: Context): WidgetData {
        val db = AppDatabase.getInstance(context)
        val dao = db.schedulerDao()
        val today = LocalDate.now()

        val settings = dao.getSettings()
        val longBreakRanges = if (settings == null) {
            emptyList()
        } else {
            dao.getLongBreaksOnce().map { it.startDate..it.endDate }
        }
        // Issue #4: オーバーレイは B日（手動）判定のため forTimetable より前に重ねる。
        val overlaidDayTypes = if (settings == null) {
            dao.getDayTypesOnce()
        } else {
            CalendarDayOverride.applyCalendarDayOverride(
                dayTypes = dao.getDayTypesOnce(),
                state = CalendarDayOverrideStore.snapshot(context),
                enableSaturdayClasses = settings.enableSaturdayClasses,
                longBreakRanges = longBreakRanges,
                termStart = settings.termStart,
                termEnd = settings.termEnd,
            )
        }
        val dayTypes = overlaidDayTypes.map { it.forTimetable(settings?.enableAbTimetable != false) } +
            missingSaturdayClassDays(settings, overlaidDayTypes, longBreakRanges)
        val dayTypeEntities = dayTypes.associateBy { it.date }
        val dayTypeMap = dayTypes.associate { it.date to it.dayType }
        val cancelledLessons = dao.getCancelledLessonsOnce().map { it.date to it.slotIndex }.toSet()
        val changedLessons = dao.getChangedLessonsOnce().associateBy { it.date to it.slotIndex }
        val rawLessons = dao.getLessonsOnce()
        val lessons = rawLessons.map { it.forTimetable(settings?.enableAbTimetable != false) }.associateBy { it.lessonKey() }
        val examDaySchedules = dao.getExamDaySchedulesOnce().filter { settings?.enableExamTimetable != false }.associateBy { it.date }
        val examLessons = dao.getExamLessonsOnce().filter { settings?.enableExamTimetable != false }.associateBy { it.date to it.slotIndex }
        val incompleteTasks = dao.getIncompleteTasksOnce()
        val incompletePlans = dao.getIncompletePlansOnce()

        val classSlots = if (settings != null) generateClassSlots(
            periodsPerDay = settings.periodsPerDay,
            periodDurationMin = settings.periodDurationMin,
            breakBetweenPeriodsMin = settings.breakBetweenPeriodsMin,
            lunchBreakMin = settings.lunchBreakMin,
            firstPeriodStartHour = settings.firstPeriodStartHour,
            firstPeriodStartMinute = settings.firstPeriodStartMinute,
            periodLabelStyle = settings.periodLabelStyle,
            lunchAfterPeriod = settings.lunchAfterPeriod
        ) else CLASS_SLOTS

        // 通知側（EffectiveSchoolSchedule.load）と同じ材料から実効時間割を組み、
        // 土曜・学期外・試験・振替の判定をそちらへ一本化する。
        val effectiveSchedule = settings?.let {
            EffectiveSchoolSchedule(
                settings = it,
                dayTypes = dayTypeEntities,
                lessons = rawLessons,
                changed = changedLessons,
                cancelled = cancelledLessons,
                examSchedules = examDaySchedules,
                exams = examLessons.values.groupBy { exam -> exam.date }
            )
        }

        val dayType = dayTypeForDate(settings, dayTypeMap, today)

        return WidgetData(
            today = today,
            settings = settings,
            classSlots = classSlots,
            dayType = dayType,
            dayTypeEntities = dayTypeEntities,
            dayTypeMap = dayTypeMap,
            cancelledLessons = cancelledLessons,
            changedLessons = changedLessons,
            lessons = lessons,
            examDaySchedules = examDaySchedules,
            examLessons = examLessons,
            incompleteTasks = incompleteTasks,
            incompletePlans = incompletePlans,
            effectiveSchedule = effectiveSchedule
        )
    }

    /**
     * 保存行が無い日の既定判定。実効時間割に合わせ、土曜は土曜授業が有効なときだけ
     * 授業日とし、日曜・祝日は休日とする。
     */
    fun defaultDayType(date: LocalDate, enableSaturdayClasses: Boolean = false): DayType {
        val weekend = date.dayOfWeek == DayOfWeek.SUNDAY ||
            (date.dayOfWeek == DayOfWeek.SATURDAY && !enableSaturdayClasses)
        return if (weekend || JapaneseHolidayCalculator.isHoliday(date)) DayType.HOLIDAY else DayType.A
    }

    /** 学期外は実効時間割どおり授業なし（休日扱い）にする。 */
    fun isOutsideTerm(settings: SettingsEntity?, date: LocalDate): Boolean =
        settings != null && (date < settings.termStart || date > settings.termEnd)

    /** 表示用 dayType。学期外は保存行が残っていても休日、保存行が無ければ土曜設定込みの既定判定。 */
    fun dayTypeForDate(data: WidgetData, date: LocalDate): DayType =
        dayTypeForDate(data.settings, data.dayTypeMap, date)

    private fun dayTypeForDate(
        settings: SettingsEntity?,
        dayTypeMap: Map<LocalDate, DayType>,
        date: LocalDate
    ): DayType = when {
        isOutsideTerm(settings, date) -> DayType.HOLIDAY
        else -> dayTypeMap[date] ?: defaultDayType(date, settings?.enableSaturdayClasses == true)
    }

    /**
     * 実効時間割は保存行の無い土曜を設定によらず休日とみなすため、土曜授業が
     * 有効なのに行が無い土曜（学期延長直後など）だけ授業日の行を補う。
     * オーバーレイ有効時は期間内の行が補完済みで、信号の無い土曜は休日行に
     * なっているため、ここで上書きされることはない。祝日・長期休暇も除く。
     */
    internal fun missingSaturdayClassDays(
        settings: SettingsEntity?,
        existing: List<DayTypeEntity>,
        longBreakRanges: List<ClosedRange<LocalDate>>
    ): List<DayTypeEntity> {
        if (settings == null || !settings.enableSaturdayClasses) return emptyList()
        val knownDates = existing.mapTo(mutableSetOf()) { it.date }
        val filled = mutableListOf<DayTypeEntity>()
        var date = settings.termStart
        while (date.dayOfWeek != DayOfWeek.SATURDAY) date = date.plusDays(1)
        while (!date.isAfter(settings.termEnd)) {
            if (date !in knownDates &&
                !JapaneseHolidayCalculator.isHoliday(date) &&
                longBreakRanges.none { date in it }
            ) {
                filled += DayTypeEntity(date = date, dayType = DayType.A)
            }
            date = date.plusWeeks(1)
        }
        return filled
    }

    fun resolveLesson(
        date: LocalDate,
        slotIndex: Int,
        lessons: Map<LessonKey, LessonEntity>,
        dayTypeEntities: Map<LocalDate, DayTypeEntity>,
        dayTypeMap: Map<LocalDate, DayType>,
        changedLessons: Map<Pair<LocalDate, Int>, ChangedLessonEntity> = emptyMap(),
        semesterTimetablesEnabled: Boolean = false,
        secondTermStartMonth: Int = 10,
        secondTermStartDay: Int = 1,
        enableSaturdayClasses: Boolean = false,
        termStart: LocalDate? = null,
        termEnd: LocalDate? = null
    ): ResolvedLesson? {
        // 学期外は実効時間割どおり空。日曜も一律には弾かず、振替行があれば
        // 実効時間割と同じく授業として扱う（行が無ければ既定判定で休日になる）。
        if (termStart != null && termEnd != null && (date < termStart || date > termEnd)) return null
        val dayTypeEntity = dayTypeEntities[date]
        val dayType = dayTypeEntity?.dayType ?: dayTypeMap[date]
            ?: defaultDayType(date, enableSaturdayClasses)
        if (dayType == DayType.HOLIDAY) return null

        val lessonDayOfWeek = dayTypeEntity?.overrideLessonDayOfWeek ?: date.dayOfWeek.value
        val lessonDayType = dayTypeEntity?.overrideLessonDayType ?: dayType
        val timetableTerm = timetableTermForDate(
            date, semesterTimetablesEnabled, secondTermStartMonth, secondTermStartDay
        )
        val lesson = lessons[
            LessonKey(
                academicYear = academicYearForDate(date),
                timetableTerm = timetableTerm,
                dayOfWeek = lessonDayOfWeek,
                slotIndex = slotIndex
            )
        ]
        val baseLesson = when (lesson?.mode) {
            LessonMode.WEEKLY -> if (lesson.weeklySubject.isBlank()) null
            else ResolvedLesson(lesson.weeklySubject, lesson.weeklyTeacher, lesson.weeklyLocation)

            LessonMode.ALTERNATING -> when (lessonDayType) {
                DayType.A -> if (lesson.aSubject.isBlank()) null
                else ResolvedLesson(lesson.aSubject, lesson.aTeacher, lesson.aLocation)
                DayType.B -> if (lesson.bSubject.isBlank()) null
                else ResolvedLesson(lesson.bSubject, lesson.bTeacher, lesson.bLocation)
                DayType.HOLIDAY -> null
            }
            null -> null
        }
        return applyChangedLesson(baseLesson, changedLessons[date to slotIndex])
    }

    fun classSlotsForDate(data: WidgetData, date: LocalDate): List<ClassSlot> {
        if (!isExamScheduleDate(data, date)) {
            return data.classSlots
        }
        val examSlots = data.examLessons.values
            .filter { it.date == date }
            .sortedBy { it.slotIndex }
            .map { exam ->
                ClassSlot(
                    index = exam.slotIndex,
                    label = formatExamPeriodLabel(
                        exam.slotIndex,
                        data.settings?.periodLabelStyle ?: PeriodLabelStyle.PAIR_KOSHI
                    ),
                    start = LocalTime.of(exam.startHour, exam.startMinute),
                    end = LocalTime.of(exam.endHour, exam.endMinute)
                )
            }
        val settings = data.settings ?: return data.classSlots
        return examSlots.ifEmpty {
            generateClassSlots(
                periodsPerDay = settings.examPeriodsPerDay,
                periodDurationMin = settings.examPeriodDurationMin,
                breakBetweenPeriodsMin = settings.examBreakBetweenPeriodsMin,
                lunchBreakMin = settings.examLunchBreakMin,
                firstPeriodStartHour = settings.examFirstPeriodStartHour,
                firstPeriodStartMinute = settings.examFirstPeriodStartMinute,
                periodLabelStyle = settings.periodLabelStyle.forExamTimetable(),
                lunchAfterPeriod = settings.examLunchAfterPeriod
            )
        }
    }

    fun resolveLesson(data: WidgetData, date: LocalDate, slotIndex: Int): ResolvedLesson? {
        // 学期外は試験時間割も含め実効時間割どおり空にする。
        if (isOutsideTerm(data.settings, date)) return null
        if (data.effectiveSchedule != null) {
            data.effectiveLessonsOn(date)[slotIndex]?.let { return it }
            // 実効時間割に無いコマは原則「授業なし」。ただし休講コマだけは
            // 打ち消し表示のために元の授業を引く（土曜・休日・学期外の判定は
            // 下の通常経路でも同じく効くため、休日に授業が復活することはない）。
            if (!data.cancelledLessons.contains(date to slotIndex)) return null
            if (isExamScheduleDate(data, date)) return null
        } else if (isExamScheduleDate(data, date)) {
            val exam = data.examLessons[date to slotIndex] ?: return null
            if (exam.subject.isBlank()) return null
            return ResolvedLesson(
                exam.subject,
                exam.teacher,
                exam.location.takeIf { it.isNotBlank() }
            )
        }
        return resolveLesson(
            date = date,
            slotIndex = slotIndex,
            lessons = data.lessons,
            dayTypeEntities = data.dayTypeEntities,
            dayTypeMap = data.dayTypeMap,
            changedLessons = data.changedLessons,
            semesterTimetablesEnabled = data.settings?.enableSemesterTimetables == true,
            secondTermStartMonth = data.settings?.secondTermStartMonth ?: 10,
            secondTermStartDay = data.settings?.secondTermStartDay ?: 1,
            enableSaturdayClasses = data.settings?.enableSaturdayClasses == true,
            termStart = data.settings?.termStart,
            termEnd = data.settings?.termEnd
        )
    }

    fun isExamScheduleDate(data: WidgetData, date: LocalDate): Boolean {
        val label = data.dayTypeEntities[date]?.holidaySpecialLabel
        return !isOutsideTerm(data.settings, date) &&
            data.settings?.enableExamTimetable != false && date in data.examDaySchedules &&
            data.examLessons.values.any { it.date == date && it.hasEnteredContent() } &&
            label?.usesExamTimetable == true
    }

    /** 今日から先で最も近い授業を返す（授業中ならその授業を含む） */
    fun findNextLesson(data: WidgetData): NextLessonWidgetEntry? {
        val now = LocalTime.now()
        val nowMinuteOfDay = now.hour * 60 + now.minute
        val todayEndMinute = effectiveSchoolEndMinuteOfDay(data)
        for (dayOffset in 0..14) {
            val date = data.today.plusDays(dayOffset.toLong())
            if (date == data.today && nowMinuteOfDay >= todayEndMinute) continue
            val isExamDate = isExamScheduleDate(data, date)
            for (slot in classSlotsForDate(data, date)) {
                if (!isExamDate && data.cancelledLessons.contains(date to slot.index)) continue
                if (date == data.today && !slot.end.isAfter(now)) continue
                val lesson = resolveLesson(data, date, slot.index) ?: continue
                return NextLessonWidgetEntry(
                    date = date,
                    slot = slot,
                    lesson = lesson,
                    tasks = tasksForSlot(data, date, lesson, slot),
                    plans = plansForSlot(data, date, lesson, slot)
                )
            }
        }
        return null
    }

    private fun effectiveSchoolEndMinuteOfDay(data: WidgetData): Int {
        val settings = data.settings
        if (isExamScheduleDate(data, data.today)) {
            val examEnd = classSlotsForDate(data, data.today).lastOrNull()?.end ?: return 24 * 60
            return examEnd.hour * 60 + examEnd.minute
        }
        if (settings != null && settings.departureHour >= 0 && settings.departureMinute >= 0) {
            return settings.departureHour.coerceIn(0, 23) * 60 +
                settings.departureMinute.coerceIn(0, 59)
        }
        val lastEnd = classSlotsForDate(data, data.today).lastOrNull()?.end ?: return 24 * 60
        val roundedEndHour = lastEnd.hour + if (lastEnd.minute > 0) 1 else 0
        return roundedEndHour * 60
    }

    /** 授業時間帯に提出期限がある未完了課題を返す */
    fun tasksForSlot(
        data: WidgetData,
        date: LocalDate,
        lesson: ResolvedLesson,
        slot: ClassSlot
    ): List<TaskEntity> {
        val slotStart = slot.start.hour * 60 + slot.start.minute
        val slotEnd = slot.end.hour * 60 + slot.end.minute
        return data.incompleteTasks.filter { task ->
            task.dueDate == date &&
                    task.subject.trim().equals(lesson.subject.trim(), ignoreCase = true) &&
                    (task.dueHour * 60 + task.dueMinute) in slotStart..slotEnd
        }
    }

    /** 授業時間帯に時刻がある未完了予定を返す */
    fun plansForSlot(
        data: WidgetData,
        date: LocalDate,
        lesson: ResolvedLesson,
        slot: ClassSlot
    ): List<PlanEntity> {
        val slotStart = slot.start.hour * 60 + slot.start.minute
        val slotEnd = slot.end.hour * 60 + slot.end.minute
        return data.incompletePlans.filter { plan ->
            plan.dueDate == date &&
                    plan.subject.trim().equals(lesson.subject.trim(), ignoreCase = true) &&
                    (plan.dueHour * 60 + plan.dueMinute) in slotStart..slotEnd
        }
    }

    /** 科目に一致する未完了課題が存在するか */
    fun hasTasksForLesson(data: WidgetData, lesson: ResolvedLesson?): Boolean {
        if (lesson == null) return false
        return data.incompleteTasks.any { task ->
            !task.isCompleted &&
                    task.subject.trim().equals(lesson.subject.trim(), ignoreCase = true)
        }
    }

    /** 特定日に科目が一致する未完了課題が存在するか */
    fun hasTasksForDate(data: WidgetData, date: LocalDate, lesson: ResolvedLesson?): Boolean {
        if (lesson == null) return false
        return data.incompleteTasks.any { task ->
            task.dueDate == date &&
                    task.subject.trim().equals(lesson.subject.trim(), ignoreCase = true)
        }
    }

    /** 科目に一致する未完了予定が存在するか */
    fun hasPlansForLesson(data: WidgetData, lesson: ResolvedLesson?): Boolean {
        if (lesson == null) return false
        return data.incompletePlans.any { plan ->
            !plan.isCompleted &&
                    plan.subject.trim().equals(lesson.subject.trim(), ignoreCase = true)
        }
    }

    /** 特定日に科目が一致する未完了予定が存在するか */
    fun hasPlansForDate(data: WidgetData, date: LocalDate, lesson: ResolvedLesson?): Boolean {
        if (lesson == null) return false
        return data.incompletePlans.any { plan ->
            plan.dueDate == date &&
                    plan.subject.trim().equals(lesson.subject.trim(), ignoreCase = true)
        }
    }

    fun formatDueDate(task: TaskEntity, today: LocalDate): String {
        val time = "${task.dueHour}:${task.dueMinute.toString().padStart(2, '0')}"
        return when (task.dueDate) {
            today -> "今日 $time"
            today.plusDays(1) -> "明日 $time"
            else -> "${task.dueDate.monthValue}/${task.dueDate.dayOfMonth} $time"
        }
    }

    fun formatNextLessonDate(date: LocalDate, today: LocalDate): String {
        return when (date) {
            today -> "今日"
            today.plusDays(1) -> "明日"
            else -> "${date.monthValue}/${date.dayOfMonth}(${dayLabel(date.dayOfWeek.value)})"
        }
    }

    fun dayLabel(dayOfWeek: Int): String = when (dayOfWeek) {
        1 -> "月"; 2 -> "火"; 3 -> "水"; 4 -> "木"; 5 -> "金"; 6 -> "土"; 7 -> "日"; else -> ""
    }

    fun dayTypeLabel(dayType: DayType): String = when (dayType) {
        DayType.A -> "A"
        DayType.B -> "B"
        DayType.HOLIDAY -> "休"
    }

    fun dayTypeDisplayText(dayType: DayType, overrideLessonDayOfWeek: Int?, regularDayLabel: String? = null): String {
        val base = if (dayType != DayType.HOLIDAY && regularDayLabel != null) regularDayLabel else dayTypeLabel(dayType)
        if (overrideLessonDayOfWeek == null || dayType == DayType.HOLIDAY) return base
        val dow = dayLabel(overrideLessonDayOfWeek)
        return if (dow.isBlank()) base else "$base($dow)"
    }
}
