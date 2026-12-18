package jp.linkserver.nittcsc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.sync.SyncCategory
import jp.linkserver.nittcsc.sync.SyncCategoryPreferences
import jp.linkserver.nittcsc.ui.components.AppSettingsCategory
import jp.linkserver.nittcsc.ui.components.AppSettingsGroup

private data class SyncCategoryLabel(val titleRes: Int, val summaryRes: Int)

private fun SyncCategory.label(): SyncCategoryLabel = when (this) {
    SyncCategory.TIMETABLE -> SyncCategoryLabel(
        R.string.sync_category_timetable_title,
        R.string.sync_category_timetable_summary
    )
    SyncCategory.DAY_TYPES -> SyncCategoryLabel(
        R.string.sync_category_day_types_title,
        R.string.sync_category_day_types_summary
    )
    SyncCategory.LONG_BREAKS -> SyncCategoryLabel(
        R.string.sync_category_long_breaks_title,
        R.string.sync_category_long_breaks_summary
    )
    SyncCategory.TASKS -> SyncCategoryLabel(
        R.string.sync_category_tasks_title,
        R.string.sync_category_tasks_summary
    )
    SyncCategory.PLANS -> SyncCategoryLabel(
        R.string.sync_category_plans_title,
        R.string.sync_category_plans_summary
    )
    SyncCategory.LESSON_CHANGES -> SyncCategoryLabel(
        R.string.sync_category_lesson_changes_title,
        R.string.sync_category_lesson_changes_summary
    )
    SyncCategory.LESSON_NOTES -> SyncCategoryLabel(
        R.string.sync_category_lesson_notes_title,
        R.string.sync_category_lesson_notes_summary
    )
    SyncCategory.EXAM_TIMETABLES -> SyncCategoryLabel(
        R.string.sync_category_exam_timetables_title,
        R.string.sync_category_exam_timetables_summary
    )
    SyncCategory.SETTINGS -> SyncCategoryLabel(
        R.string.sync_category_settings_title,
        R.string.sync_category_settings_summary
    )
    SyncCategory.NOTIFICATION_EXCLUSIONS -> SyncCategoryLabel(
        R.string.sync_category_notification_exclusions_title,
        R.string.sync_category_notification_exclusions_summary
    )
    SyncCategory.CALENDAR_AUTOMATION -> SyncCategoryLabel(
        R.string.sync_category_calendar_automation_title,
        R.string.sync_category_calendar_automation_summary
    )
}

/**
 * 同期対象カテゴリのオン/オフ。選択は端末ローカル保存で同期自体はしない。
 * Expressive / 通常M3 両デザイン共通（文字サイズは共通部品の統一基準に従う）。
 */
@Composable
internal fun SyncCategorySettingsContent() {
    val context = LocalContext.current
    var enabledByCategory by remember {
        mutableStateOf(
            SyncCategory.entries.associateWith { SyncCategoryPreferences.isEnabled(context, it) }
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AppSettingsCategory(title = stringResource(R.string.sync_category_section_title))
        AppSettingsGroup {
            item("sync_category_description") {
                SettingsSwitchRow(
                    title = stringResource(R.string.sync_category_all_title),
                    description = stringResource(R.string.sync_category_section_summary),
                    checked = enabledByCategory.values.all { it },
                    onCheckedChange = { enabled ->
                        SyncCategory.entries.forEach {
                            SyncCategoryPreferences.setEnabled(context, it, enabled)
                        }
                        enabledByCategory = SyncCategory.entries.associateWith { enabled }
                    }
                )
            }
            SyncCategory.entries.forEach { category ->
                val label = category.label()
                item(category.preferenceKey) {
                    SettingsSwitchRow(
                        title = stringResource(label.titleRes),
                        description = stringResource(label.summaryRes),
                        checked = enabledByCategory[category] ?: true,
                        onCheckedChange = { enabled ->
                            SyncCategoryPreferences.setEnabled(context, category, enabled)
                            enabledByCategory = enabledByCategory + (category to enabled)
                        }
                    )
                }
            }
        }
    }
}
