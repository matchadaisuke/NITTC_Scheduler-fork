package jp.linkserver.nittcsc.ui

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.calendar.CalendarDayOverrideCoordinator
import jp.linkserver.nittcsc.data.CalendarDayOverrideStore
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarDayOverrideConfig
import jp.linkserver.nittcsc.ui.components.AppSettingsGroup
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Issue #4: カレンダー自動判定の設定（有効化・権限・パターン・状態）。
 * 設定は端末ローカル（[CalendarDayOverrideStore]）に保存し、変更のたびに
 * 読み直して通知・ウィジェットを組み直す。
 */
@Composable
internal fun CalendarDayOverrideSettingsContent(legacy: Boolean = false) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val state by CalendarDayOverrideStore.stateFlow.collectAsStateWithLifecycle()
    var hasPermission by remember {
        mutableStateOf(CalendarDayOverrideStore.hasReadPermission(context))
    }
    var pendingEnable by remember { mutableStateOf(false) }

    fun applyConfig(config: CalendarDayOverrideConfig) {
        CalendarDayOverrideStore.saveConfig(context, config)
        if (config.enabled) {
            CalendarDayOverrideCoordinator.onEnabled(context)
        } else {
            CalendarDayOverrideCoordinator.onDisabled(context)
        }
        scope.launch {
            CalendarDayOverrideCoordinator.refresh(context, rebuildEvenIfUnchanged = true)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        if (granted) {
            if (pendingEnable) {
                applyConfig(state.config.copy(enabled = true))
            } else {
                CalendarDayOverrideCoordinator.onEnabled(context)
                scope.launch {
                    CalendarDayOverrideCoordinator.refresh(
                        context,
                        rebuildEvenIfUnchanged = true,
                    )
                }
            }
        } else {
            Toast.makeText(
                context,
                resources.getString(R.string.msg_calendar_day_override_permission_denied),
                Toast.LENGTH_LONG,
            ).show()
        }
        pendingEnable = false
    }

    // 設定画面を開いたら最新化し、システム設定から戻ったときも権限状態を拾う。
    LaunchedEffect(Unit) {
        CalendarDayOverrideStore.load(context)
        hasPermission = CalendarDayOverrideStore.hasReadPermission(context)
        if (CalendarDayOverrideStore.current().config.enabled) {
            CalendarDayOverrideCoordinator.refresh(context)
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = CalendarDayOverrideStore.hasReadPermission(context)
                if (granted != hasPermission) {
                    hasPermission = granted
                    if (CalendarDayOverrideStore.current().config.enabled) {
                        scope.launch {
                            CalendarDayOverrideCoordinator.refresh(
                                context,
                                rebuildEvenIfUnchanged = true,
                            )
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun savePatterns(schoolPattern: String, holidayPattern: String) {
        if (schoolPattern.isBlank() && holidayPattern.isBlank()) {
            Toast.makeText(
                context,
                resources.getString(R.string.msg_calendar_day_override_both_empty),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val error = CalendarDayOverride.validatePattern(schoolPattern)
            ?: CalendarDayOverride.validatePattern(holidayPattern)
        if (error != null) {
            Toast.makeText(
                context,
                resources.getString(
                    when (error) {
                        "too_long" -> R.string.msg_calendar_day_override_pattern_too_long
                        "matches_empty" -> R.string.msg_calendar_pattern_matches_empty
                        else -> R.string.msg_calendar_day_override_invalid_pattern
                    }
                ),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        applyConfig(
            state.config.copy(
                schoolPattern = schoolPattern,
                holidayPattern = holidayPattern,
            )
        )
    }

    AppSettingsGroup {
        item("label_calendar_day_override") {
            val onCheckedChange: (Boolean) -> Unit = { enabled ->
                when {
                    !enabled -> applyConfig(state.config.copy(enabled = false))
                    hasPermission -> applyConfig(state.config.copy(enabled = true))
                    else -> {
                        pendingEnable = true
                        permissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                    }
                }
            }
            if (legacy) {
                LegacySettingsSwitchRow(
                    title = stringResource(R.string.label_calendar_day_override),
                    description = stringResource(R.string.desc_calendar_day_override),
                    checked = state.config.enabled,
                    onCheckedChange = onCheckedChange,
                )
            } else {
                SettingsSwitchRow(
                    title = stringResource(R.string.label_calendar_day_override),
                    description = stringResource(R.string.desc_calendar_day_override),
                    checked = state.config.enabled,
                    onCheckedChange = onCheckedChange,
                )
            }
        }
        if (state.config.enabled) {
            item("label_calendar_day_override_school_pattern") {
                TextSettingRow(
                    label = stringResource(R.string.label_calendar_day_override_school_pattern),
                    value = state.config.schoolPattern,
                    summary = stringResource(R.string.desc_calendar_day_override_school_pattern),
                    onValueChange = { savePatterns(it, state.config.holidayPattern) },
                )
            }
            item("label_calendar_day_override_holiday_pattern") {
                TextSettingRow(
                    label = stringResource(R.string.label_calendar_day_override_holiday_pattern),
                    value = state.config.holidayPattern,
                    summary = stringResource(R.string.desc_calendar_day_override_holiday_pattern),
                    onValueChange = { savePatterns(state.config.schoolPattern, it) },
                )
            }
            item(
                "calendar_day_override_status",
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    when {
                        !hasPermission -> {
                            Text(
                                text = stringResource(
                                    R.string.msg_calendar_day_override_no_permission
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            OutlinedButton(
                                onClick = {
                                    pendingEnable = false
                                    permissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                                },
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            ) {
                                Text(
                                    stringResource(
                                        R.string.btn_calendar_day_override_grant_permission
                                    )
                                )
                            }
                        }
                        !state.readable -> Text(
                            text = stringResource(R.string.msg_calendar_day_override_unreadable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        else -> Text(
                            text = stringResource(
                                R.string.msg_calendar_day_override_status,
                                formatLastRefresh(state.lastRefreshAtMillis),
                                state.signals.size,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                CalendarDayOverrideCoordinator.refresh(
                                    context,
                                    rebuildEvenIfUnchanged = true,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) {
                        Text(stringResource(R.string.btn_calendar_day_override_refresh))
                    }
                }
            }
        }
    }
}

private fun formatLastRefresh(epochMillis: Long): String {
    if (epochMillis <= 0L) return "-"
    return Instant.ofEpochMilli(epochMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("M/d HH:mm"))
}
