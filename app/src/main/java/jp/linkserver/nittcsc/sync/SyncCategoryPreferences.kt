package jp.linkserver.nittcsc.sync

import android.content.Context

/**
 * 同期対象として個別にオン/オフできるカテゴリ。
 *
 * [datasetKeys] は同期ペイロード／スナップショットのキー名と一致させる
 * （`SchedulerRepository.DATASET_*` および exportAllData のキー）。
 * 時間割は年度×学期パーティションキー（`lessons/<年度>/<学期>`）でも運ばれるため、
 * エンジン側は [SyncCategoryPreferences.isDatasetEnabled] で判定すること。
 */
enum class SyncCategory(
    val preferenceKey: String,
    val datasetKeys: List<String>
) {
    TIMETABLE("sync_category_timetable", listOf("lessons")),
    DAY_TYPES("sync_category_day_types", listOf("dayTypes")),
    LONG_BREAKS("sync_category_long_breaks", listOf("longBreaks")),
    TASKS("sync_category_tasks", listOf("tasks")),
    PLANS("sync_category_plans", listOf("plans")),
    LESSON_CHANGES(
        "sync_category_lesson_changes",
        listOf("cancelledLessons", "changedLessons")
    ),
    LESSON_NOTES("sync_category_lesson_notes", listOf("lessonNotes")),
    EXAM_TIMETABLES("sync_category_exam_timetables", listOf("examTimetables")),
    SETTINGS("sync_category_settings", listOf("settings")),
    NOTIFICATION_EXCLUSIONS(
        "sync_category_notification_exclusions",
        listOf("lessonNotificationExclusions")
    ),
    CALENDAR_AUTOMATION("sync_category_calendar_automation", listOf("calendarAutomation"));

    companion object {
        /** データセットキー（パーティションキー含む）からカテゴリを引く。未知キーは null。 */
        fun fromDatasetKey(datasetKey: String): SyncCategory? = when {
            datasetKey == "lessons" || datasetKey.startsWith("lessons/") -> TIMETABLE
            else -> entries.firstOrNull { datasetKey in it.datasetKeys }
        }
    }
}

/**
 * 同期カテゴリの選択状態。端末ローカル保存で、この設定自体は同期しない
 * （NearbySyncPreferences と同じ作法）。既定は全カテゴリ有効。
 */
object SyncCategoryPreferences {
    private const val PREFERENCES = "sync_category_preferences"

    const val DEFAULT_ENABLED = true

    fun isEnabled(context: Context, category: SyncCategory): Boolean =
        preferences(context).getBoolean(category.preferenceKey, DEFAULT_ENABLED)

    fun setEnabled(context: Context, category: SyncCategory, enabled: Boolean): Boolean =
        preferences(context).edit()
            .putBoolean(category.preferenceKey, enabled)
            .commit()

    fun enabledCategories(context: Context): Set<SyncCategory> =
        SyncCategory.entries.filter { isEnabled(context, it) }.toSet()

    /** 有効カテゴリのデータセットキー集合（パーティションキーは含まない）。 */
    fun enabledDatasetKeys(context: Context): Set<String> =
        enabledCategories(context).flatMap { it.datasetKeys }.toSet()

    /**
     * エンジン側のフィルタ判定。未知のキーは将来のデータセットを落とさないよう有効扱い。
     */
    fun isDatasetEnabled(context: Context, datasetKey: String): Boolean {
        val category = SyncCategory.fromDatasetKey(datasetKey) ?: return true
        return isEnabled(context, category)
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
