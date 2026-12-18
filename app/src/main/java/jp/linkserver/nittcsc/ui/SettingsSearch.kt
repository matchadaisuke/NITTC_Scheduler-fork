package jp.linkserver.nittcsc.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DockedSearchBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.ui.components.AppSettingsGroup
import jp.linkserver.nittcsc.ui.components.SettingsNavigationCard

/** 検索対象の設定項目。遷移先はカテゴリ（または詳細画面）。 */
internal data class SettingsSearchEntry(
    val titleRes: Int,
    val descriptionRes: Int?,
    val destination: SettingsDestination?
)

/** 設定項目の検索インデックス。項目を追加したらここにも1行足す。 */
internal val settingsSearchEntries: List<SettingsSearchEntry> = listOf(
    // 時間割
    SettingsSearchEntry(R.string.settings_timetable_time_editor_title, R.string.settings_time_editor_summary, SettingsDestination.LESSON),
    SettingsSearchEntry(R.string.settings_exam_time_editor_title, R.string.desc_exam_timetable_settings, SettingsDestination.EXAM),
    SettingsSearchEntry(R.string.special_timetable_settings_title, R.string.special_timetable_settings_description, SettingsDestination.SPECIAL),
    SettingsSearchEntry(R.string.label_enable_ab_timetable, R.string.desc_enable_ab_timetable, SettingsDestination.SPECIAL),
    SettingsSearchEntry(R.string.label_semester_timetables, R.string.desc_semester_timetables, SettingsDestination.SPECIAL),
    SettingsSearchEntry(R.string.label_enable_exam_timetable, R.string.desc_enable_exam_timetable, SettingsDestination.SPECIAL),
    SettingsSearchEntry(R.string.settings_search_saturday_classes, R.string.settings_search_saturday_classes_summary, SettingsDestination.TIMETABLE),
    SettingsSearchEntry(R.string.settings_search_schedule_preset, R.string.settings_search_schedule_preset_summary, SettingsDestination.TIMETABLE),
    // 通知
    SettingsSearchEntry(R.string.label_keep_latest_notification_only, R.string.desc_keep_latest_notification_only, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_lesson_start, null, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_lesson_end, null, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_arrival, null, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_departure, null, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_tasks, null, SettingsDestination.NOTIFICATIONS),
    SettingsSearchEntry(R.string.notification_page_plans, null, SettingsDestination.NOTIFICATIONS),
    // カレンダー自動化
    SettingsSearchEntry(R.string.label_calendar_day_override, R.string.desc_calendar_day_override, SettingsDestination.CALENDAR_AUTOMATION),
    SettingsSearchEntry(R.string.label_calendar_day_override_school_pattern, R.string.desc_calendar_day_override_school_pattern, SettingsDestination.CALENDAR_AUTOMATION),
    SettingsSearchEntry(R.string.label_calendar_day_override_holiday_pattern, R.string.desc_calendar_day_override_holiday_pattern, SettingsDestination.CALENDAR_AUTOMATION),
    SettingsSearchEntry(R.string.schedule_preset_calendar_pattern_label, R.string.schedule_preset_calendar_auto_description, SettingsDestination.TIMETABLE),
    SettingsSearchEntry(R.string.settings_calendar_automation_preset_link, R.string.settings_calendar_automation_preset_link_summary, SettingsDestination.CALENDAR_AUTOMATION),
    // 同期
    SettingsSearchEntry(R.string.sync_title_mega_sync, R.string.mega_sync_description, SettingsDestination.SYNC),
    SettingsSearchEntry(R.string.label_show_sync_button, R.string.desc_show_sync_button, SettingsDestination.SYNC),
    SettingsSearchEntry(R.string.settings_suppress_nearby_prompts_title, R.string.settings_suppress_nearby_prompts_summary, SettingsDestination.SYNC),
    SettingsSearchEntry(R.string.settings_legacy_local_sync_title, R.string.settings_legacy_local_sync_summary, SettingsDestination.SYNC),
    // 表示
    SettingsSearchEntry(R.string.label_app_theme, null, SettingsDestination.DISPLAY),
    SettingsSearchEntry(R.string.label_ui_design, null, SettingsDestination.DISPLAY),
    SettingsSearchEntry(R.string.label_show_current_time_marker, R.string.desc_show_current_time_marker, SettingsDestination.DISPLAY),
    SettingsSearchEntry(R.string.label_show_weekday_on_dates, R.string.desc_show_weekday_on_dates, SettingsDestination.DISPLAY),
    SettingsSearchEntry(R.string.label_use_hamburger_navigation, R.string.desc_use_hamburger_navigation, SettingsDestination.DISPLAY),
    SettingsSearchEntry(R.string.label_unify_task_plan_view, R.string.desc_unify_task_plan_view, SettingsDestination.DISPLAY),
    // データ
    SettingsSearchEntry(R.string.label_add_tasks_to_calendar, R.string.desc_add_tasks_to_calendar, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.label_sync_lessons_to_calendar, R.string.desc_sync_lessons_to_calendar, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.label_lesson_calendar_sync_period, null, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.section_data_transfer, R.string.desc_data_transfer, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.btn_export_json, null, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.btn_import_json, null, SettingsDestination.DATA),
    SettingsSearchEntry(R.string.label_clear_app_calendar_events, null, SettingsDestination.DATA),
    // 実験的機能
    SettingsSearchEntry(R.string.label_advanced_time_settings_ui, R.string.desc_advanced_time_settings_ui, SettingsDestination.EXPERIMENTAL),
    SettingsSearchEntry(R.string.label_local_ai_import, R.string.desc_local_ai_import, SettingsDestination.EXPERIMENTAL),
    SettingsSearchEntry(R.string.label_natural_language_task_add, R.string.desc_natural_language_task_add, SettingsDestination.EXPERIMENTAL),
    // このアプリについて（destination=null は About へ）
    SettingsSearchEntry(R.string.about_section_title, R.string.about_section_help, null)
)

/** 検索語の正規化。空白・大小文字の差を吸収する。 */
internal fun normalizeSettingsSearchQuery(query: String): String =
    query.trim().lowercase().replace(Regex("\\s+"), " ")

/** 項目名・説明・カテゴリ名のいずれかに検索語（空白区切りAND）が含まれれば一致。 */
internal fun settingsSearchMatches(query: String, vararg fields: String): Boolean {
    val terms = normalizeSettingsSearchQuery(query).split(' ').filter { it.isNotEmpty() }
    if (terms.isEmpty()) return false
    val haystack = fields.joinToString(" ").lowercase()
    return terms.all { it in haystack }
}

/**
 * 設定トップの検索欄＋結果一覧。
 * Material Design 3 の Docked Search Bar 仕様（surfaceContainerHigh のピル型
 * コンテナ、leading 検索アイコン、trailing 消去ボタン、結果はドロップダウン）に準拠する。
 * 検索中も下の [content]（カテゴリ一覧）はそのまま残し、結果はバー直下に重ねて出す。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSearchContent(
    onOpenCategory: (SettingsDestination) -> Unit,
    onAbout: () -> Unit,
    content: @Composable () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DockedSearchBar(
            inputField = {
                SearchBarDefaults.InputField(
                    query = query,
                    onQueryChange = { query = it },
                    onSearch = { expanded = true },
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    modifier = Modifier.fillMaxWidth().testTag("settings-search-field"),
                    placeholder = {
                        Text(
                            stringResource(R.string.settings_search_placeholder),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = stringResource(R.string.settings_search_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.settings_search_clear_cd),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else null
                )
            },
            expanded = expanded,
            onExpandedChange = { expanded = it },
            modifier = Modifier.fillMaxWidth(),
            // shape / tonal・shadow elevation は Docked Search Bar の既定（仕様値）を使う。
            colors = SearchBarDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp)
            ) {
                if (query.isBlank()) {
                    Text(
                        stringResource(R.string.settings_search_placeholder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                    )
                } else {
                    SettingsSearchResults(
                        query = query,
                        onOpenCategory = { destination ->
                            expanded = false
                            query = ""
                            onOpenCategory(destination)
                        },
                        onAbout = {
                            expanded = false
                            query = ""
                            onAbout()
                        }
                    )
                }
            }
        }
        content()
    }
}

@Composable
private fun SettingsSearchResults(
    query: String,
    onOpenCategory: (SettingsDestination) -> Unit,
    onAbout: () -> Unit
) {
    // 文字列リソースを解決してから照合する（項目数は小さいので毎回で十分）。
    val resolved = settingsSearchEntries.map { entry ->
        val title = stringResource(entry.titleRes)
        val description = entry.descriptionRes?.let { stringResource(it) } ?: ""
        val category = entry.destination?.let { stringResource(settingsCategoryTitleRes(it)) }
            ?: stringResource(R.string.about_section_title)
        Triple(entry, title, description to category)
    }
    val results = remember(query, resolved) {
        resolved.filter { (_, title, descAndCategory) ->
            settingsSearchMatches(query, title, descAndCategory.first, descAndCategory.second)
        }
    }
    if (results.isEmpty()) {
        Text(
            stringResource(R.string.settings_search_no_results),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
        )
        return
    }
    AppSettingsGroup {
        results.forEach { (entry, title, descAndCategory) ->
            val (description, category) = descAndCategory
            item("search-${entry.titleRes}-${entry.destination}") {
                SettingsNavigationCard(
                    title = title,
                    description = if (description.isBlank()) category else "$category ・ $description",
                    onClick = {
                        val destination = entry.destination
                        if (destination == null) onAbout() else onOpenCategory(destination)
                    }
                )
            }
        }
    }
}
