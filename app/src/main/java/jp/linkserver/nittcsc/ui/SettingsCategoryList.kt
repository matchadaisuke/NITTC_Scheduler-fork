package jp.linkserver.nittcsc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.ui.components.AppSettingsGroup
import jp.linkserver.nittcsc.ui.components.SettingsNavigationCard
import jp.linkserver.nittcsc.viewmodel.SchedulerUiState

/** 設定トップのカテゴリ一覧。Expressive / M3 共通で、状態要約を各行に付ける。 */
@Composable
internal fun SettingsCategoryList(
    state: SchedulerUiState,
    lessonStartNotificationsEnabled: Boolean,
    onOpenCategory: (SettingsDestination) -> Unit,
    onAbout: () -> Unit
) {
    val on = stringResource(R.string.settings_summary_on)
    val off = stringResource(R.string.settings_summary_off)
    SettingsSearchContent(onOpenCategory = onOpenCategory, onAbout = onAbout) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AppSettingsGroup {
            item("category-timetable") {
                SettingsNavigationCard(
                    title = stringResource(R.string.settings_category_timetable),
                    description = stringResource(
                        R.string.settings_summary_saturday_classes,
                        if (state.settings?.enableSaturdayClasses == true) on else off
                    ),
                    onClick = { onOpenCategory(SettingsDestination.TIMETABLE) }
                )
            }
            item("category-notifications") {
                SettingsNavigationCard(
                    title = stringResource(R.string.notification_settings_title),
                    description = stringResource(
                        R.string.settings_summary_lesson_notifications,
                        if (lessonStartNotificationsEnabled) on else off
                    ),
                    onClick = { onOpenCategory(SettingsDestination.NOTIFICATIONS) }
                )
            }
            item("category-calendar-automation") {
                SettingsNavigationCard(
                    title = stringResource(R.string.settings_category_calendar_automation),
                    description = stringResource(
                        R.string.settings_summary_calendar_automation,
                        if (state.calendarDayOverrideActive) on else off
                    ),
                    onClick = { onOpenCategory(SettingsDestination.CALENDAR_AUTOMATION) }
                )
            }
            item("category-sync") {
                SettingsNavigationCard(
                    title = stringResource(R.string.settings_sync_category),
                    description = stringResource(R.string.settings_category_sync_summary),
                    onClick = { onOpenCategory(SettingsDestination.SYNC) }
                )
            }
            item("category-display") {
                SettingsNavigationCard(
                    title = stringResource(R.string.settings_category_display),
                    description = stringResource(R.string.settings_category_display_summary),
                    onClick = { onOpenCategory(SettingsDestination.DISPLAY) }
                )
            }
            item("category-data") {
                SettingsNavigationCard(
                    title = stringResource(R.string.settings_category_data),
                    description = stringResource(R.string.settings_category_data_summary),
                    onClick = { onOpenCategory(SettingsDestination.DATA) }
                )
            }
            item("category-experimental") {
                SettingsNavigationCard(
                    title = stringResource(R.string.section_experimental),
                    description = stringResource(R.string.settings_category_experimental_summary),
                    onClick = { onOpenCategory(SettingsDestination.EXPERIMENTAL) }
                )
            }
            item("about") {
                SettingsNavigationCard(
                    title = stringResource(R.string.about_section_title),
                    description = stringResource(R.string.about_section_help),
                    onClick = onAbout
                )
            }
        }
    }
    }
}

/** カテゴリ下層のタイトル文字列リソース。 */
internal fun settingsCategoryTitleRes(destination: SettingsDestination): Int = when (destination) {
    SettingsDestination.TIMETABLE -> R.string.settings_category_timetable
    SettingsDestination.NOTIFICATIONS -> R.string.notification_settings_title
    SettingsDestination.CALENDAR_AUTOMATION -> R.string.settings_category_calendar_automation
    SettingsDestination.SYNC -> R.string.settings_sync_category
    SettingsDestination.DISPLAY -> R.string.settings_category_display
    SettingsDestination.DATA -> R.string.settings_category_data
    SettingsDestination.EXPERIMENTAL -> R.string.section_experimental
    SettingsDestination.LESSON, SettingsDestination.EXAM, SettingsDestination.SPECIAL ->
        R.string.settings_category_timetable
    SettingsDestination.LESSON_NOTIFICATIONS -> R.string.notification_settings_title
    else -> R.string.settings_title
}
