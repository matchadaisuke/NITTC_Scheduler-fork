package jp.linkserver.nittcsc.ui

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.data.LessonNotificationCustomization
import jp.linkserver.nittcsc.data.LessonNotificationTrigger
import jp.linkserver.nittcsc.data.SettingsEntity
import jp.linkserver.nittcsc.data.lessonNotificationCustomization
import jp.linkserver.nittcsc.data.schedulePresets
import jp.linkserver.nittcsc.calendar.CalendarScheduleAutoSwitch
import jp.linkserver.nittcsc.logic.validateCalendarRulePattern
import jp.linkserver.nittcsc.sync.CloudFileSyncManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch

@Composable
internal fun CustomizationScheduleSettingsContent(
    settings: SettingsEntity?,
    onToggleSaturdayClasses: (Boolean) -> Unit,
    onSaveSchedulePreset: (String) -> Unit,
    onApplySchedulePreset: (String) -> Unit,
    onDeleteSchedulePreset: (String) -> Unit,
    onUpdateSchedulePresetCalendarRule: (String, String, Boolean) -> Unit = { _, _, _ -> },
    // 権限許可は「カレンダー自動化」カテゴリに集約するため、通常はここに出さない。
    showCalendarPermissionButton: Boolean = false
) {
    settings ?: return
    val presets = settings.schedulePresets()
    var presetName by remember { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("カスタム時間割", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("土曜授業")
                    Text(
                        "オンにすると土曜日の時間割を編集・表示・通知できます。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.enableSaturdayClasses,
                    onCheckedChange = onToggleSaturdayClasses
                )
            }

            HorizontalDivider()
            Text("時程プリセット（最大5件）", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = presetName,
                onValueChange = { presetName = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("プリセット名") },
                placeholder = { Text("例: 通常時程 / 短縮時程") },
                singleLine = true
            )
            Button(
                onClick = {
                    onSaveSchedulePreset(presetName.trim())
                    presetName = ""
                },
                enabled = presetName.isNotBlank() && (presets.size < 5 || presets.any { it.name == presetName.trim() })
            ) {
                Text("現在の時程を保存")
            }

            val calendarContext = LocalContext.current
            val calendarResources = LocalResources.current
            val calendarScope = rememberCoroutineScope()
            // Issue #8 だけ使う人向けに、この欄から READ_CALENDAR のみ許可できる。
            var hasCalendarPermission by remember {
                mutableStateOf(
                    jp.linkserver.nittcsc.calendar.CalendarDayEventReader
                        .hasPermission(calendarContext)
                )
            }
            val calendarPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasCalendarPermission = granted
                if (granted) {
                    // 許可直後に1回判定して、次回復帰まで待たせない。
                    calendarScope.launch {
                        CalendarScheduleAutoSwitch.checkToday(calendarContext)
                    }
                }
            }
            val calendarLifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(calendarLifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        hasCalendarPermission =
                            jp.linkserver.nittcsc.calendar.CalendarDayEventReader
                                .hasPermission(calendarContext)
                    }
                }
                calendarLifecycleOwner.lifecycle.addObserver(observer)
                onDispose { calendarLifecycleOwner.lifecycle.removeObserver(observer) }
            }
            fun saveCalendarRule(id: String, pattern: String, isDefault: Boolean) {
                val error = validateCalendarRulePattern(pattern)
                if (error != null) {
                    Toast.makeText(
                        calendarContext,
                        calendarResources.getString(
                            when (error) {
                                "too_long" -> R.string.msg_calendar_day_override_pattern_too_long
                                "matches_empty" -> R.string.msg_calendar_pattern_matches_empty
                                else -> R.string.msg_calendar_day_override_invalid_pattern
                            }
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
                onUpdateSchedulePresetCalendarRule(id, pattern, isDefault)
            }
            if (presets.isNotEmpty() && !hasCalendarPermission) {
                Text(
                    stringResource(
                        if (showCalendarPermissionButton)
                            R.string.schedule_preset_calendar_permission_missing
                        else R.string.schedule_preset_calendar_permission_missing_elsewhere
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                if (showCalendarPermissionButton) OutlinedButton(
                    onClick = {
                        calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                    }
                ) {
                    Text(stringResource(R.string.btn_calendar_day_override_grant_permission))
                }
            }
            if (presets.any { it.calendarPattern.isNotBlank() } &&
                presets.none { it.isCalendarDefault }
            ) {
                Text(
                    stringResource(R.string.schedule_preset_calendar_no_default_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Text(
                stringResource(R.string.schedule_preset_calendar_auto_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            presets.forEach { preset -> key(preset.id) {
                var calendarPattern by remember(preset.id, preset.calendarPattern) {
                    mutableStateOf(preset.calendarPattern)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preset.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${preset.periodsPerDay}コマ / ${preset.firstPeriodStartHour.toString().padStart(2, '0')}:${preset.firstPeriodStartMinute.toString().padStart(2, '0')} 開始",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(onClick = { onApplySchedulePreset(preset.id) }) {
                        Text("切替")
                    }
                    TextButton(onClick = { onDeleteSchedulePreset(preset.id) }) {
                        Text("削除")
                    }
                }
                OutlinedTextField(
                    value = calendarPattern,
                    onValueChange = { calendarPattern = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.schedule_preset_calendar_pattern_label)) },
                    placeholder = { Text(stringResource(R.string.schedule_preset_calendar_pattern_placeholder)) },
                    singleLine = true
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        stringResource(R.string.schedule_preset_calendar_default),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Switch(
                        checked = preset.isCalendarDefault,
                        onCheckedChange = { checked ->
                            saveCalendarRule(preset.id, calendarPattern, checked)
                        }
                    )
                }
                if (calendarPattern.trim() != preset.calendarPattern) {
                    OutlinedButton(
                        onClick = {
                            saveCalendarRule(
                                preset.id, calendarPattern, preset.isCalendarDefault
                            )
                        }
                    ) {
                        Text(stringResource(R.string.schedule_preset_calendar_save_rule))
                    }
                }
                HorizontalDivider()
            } }
        }
    }
}

@Composable
internal fun NotificationTriggerEditor(
    title: String,
    trigger: LessonNotificationTrigger,
    onChange: (LessonNotificationTrigger) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium
        )
        OutlinedTextField(
            value = trigger.minutesBefore.toString(),
            onValueChange = { raw ->
                raw.filter(Char::isDigit).toIntOrNull()?.let { minutes ->
                    onChange(trigger.copy(minutesBefore = minutes.coerceIn(0, 360)))
                }
            },
            modifier = Modifier.width(88.dp),
            suffix = { Text(stringResource(R.string.unit_minutes_short)) },
            singleLine = true,
            enabled = trigger.enabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        Switch(
            checked = trigger.enabled,
            onCheckedChange = { onChange(trigger.copy(enabled = it)) },
            modifier = Modifier.scale(0.82f)
        )
    }
}

@Composable
internal fun TemplateField(
    label: String,
    value: String,
    multiline: Boolean = false,
    variables: List<TemplateVariable>? = null,
    onChange: (String) -> Unit
) {
    var draft by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(value, selection = TextRange(value.length)))
    }
    var wasFocused by remember { mutableStateOf(false) }
    val latestDraft by rememberUpdatedState(draft)
    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onChange)

    fun commit() {
        if (draft.text != value) onChange(draft.text)
    }

    LaunchedEffect(value) {
        if (!wasFocused && value != draft.text) {
            draft = TextFieldValue(value, selection = TextRange(value.length))
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (latestDraft.text != latestValue) latestOnChange(latestDraft.text)
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focusState ->
                    if (wasFocused && !focusState.isFocused) commit()
                    wasFocused = focusState.isFocused
                },
            label = { Text(label) },
            singleLine = !multiline,
            minLines = if (multiline) 3 else 1
        )
        TemplateVariablePicker(variables = variables) { variable ->
            val selectionStart = minOf(draft.selection.start, draft.selection.end)
            val selectionEnd = maxOf(draft.selection.start, draft.selection.end)
            val updatedText = draft.text.replaceRange(selectionStart, selectionEnd, variable)
            val updatedCursor = selectionStart + variable.length
            draft = TextFieldValue(
                text = updatedText,
                selection = TextRange(updatedCursor)
            )
            onChange(updatedText)
        }
    }
}

internal data class TemplateVariable(
    val token: String,
    val label: String
)

@Composable
internal fun lessonTemplateVariables(): List<TemplateVariable> = listOf(
        TemplateVariable("{subject}", stringResource(R.string.lesson_notification_variable_subject)),
        TemplateVariable("{teacher}", stringResource(R.string.lesson_notification_variable_teacher)),
        TemplateVariable("{location}", stringResource(R.string.lesson_notification_variable_location)),
        TemplateVariable("{period}", stringResource(R.string.lesson_notification_variable_period)),
        TemplateVariable("{start_time}", stringResource(R.string.lesson_notification_variable_start_time)),
        TemplateVariable("{end_time}", stringResource(R.string.lesson_notification_variable_end_time)),
        TemplateVariable("{minutes}", stringResource(R.string.lesson_notification_variable_minutes)),
        TemplateVariable("{next_subject}", stringResource(R.string.lesson_notification_variable_next_subject)),
        TemplateVariable("{next_teacher}", stringResource(R.string.lesson_notification_variable_next_teacher)),
        TemplateVariable("{next_location}", stringResource(R.string.lesson_notification_variable_next_location)),
        TemplateVariable("{next_period}", stringResource(R.string.lesson_notification_variable_next_period)),
        TemplateVariable("{next_start_time}", stringResource(R.string.lesson_notification_variable_next_start_time))
)

@Composable
internal fun tripTemplateVariables(arrival: Boolean): List<TemplateVariable> = buildList {
    add(TemplateVariable("{minutes}", stringResource(R.string.notification_trip_variable_minutes)))
    add(TemplateVariable("{time}", stringResource(R.string.notification_trip_variable_time)))
    add(TemplateVariable("{first_subject}", stringResource(R.string.notification_trip_variable_first_subject)))
    add(TemplateVariable("{first_location}", stringResource(R.string.notification_trip_variable_first_location)))
    add(TemplateVariable("{first_period}", stringResource(R.string.notification_trip_variable_first_period)))
    add(TemplateVariable("{first_start_time}", stringResource(R.string.notification_trip_variable_first_start_time)))
    add(TemplateVariable("{lesson_count}", stringResource(R.string.notification_trip_variable_lesson_count)))
    if (!arrival) {
        add(TemplateVariable("{tomorrow_first_subject}", stringResource(R.string.notification_trip_variable_tomorrow_first_subject)))
        add(TemplateVariable("{tomorrow_first_location}", stringResource(R.string.notification_trip_variable_tomorrow_first_location)))
        add(TemplateVariable("{tomorrow_first_period}", stringResource(R.string.notification_trip_variable_tomorrow_first_period)))
        add(TemplateVariable("{tomorrow_first_start_time}", stringResource(R.string.notification_trip_variable_tomorrow_first_start_time)))
    }
}

@Composable
private fun TemplateVariablePicker(
    variables: List<TemplateVariable>? = null,
    onVariableSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val variables = variables ?: lessonTemplateVariables()

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd
    ) {
        TextButton(onClick = { expanded = true }) {
            Text(stringResource(R.string.lesson_notification_insert_variable))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            variables.forEach { variable ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(variable.label)
                            Text(
                                text = variable.token,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onVariableSelected(variable.token)
                    }
                )
            }
        }
    }
}

@Composable
internal fun CloudFileSyncSettingsContent() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(CloudFileSyncManager.lastStatus(context)) }
    var configured by remember { mutableStateOf(CloudFileSyncManager.isConfigured(context)) }
    var email by remember { mutableStateOf(CloudFileSyncManager.linkedEmail(context).orEmpty()) }
    var password by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val syncState by CloudFileSyncManager.state.collectAsState()
    val syncing = busy || syncState.isSyncing
    LaunchedEffect(Unit) { CloudFileSyncManager.refreshState(context) }
    val lastSyncedText = remember(syncState.lastSuccessAt) {
        if (syncState.lastSuccessAt > 0L) {
            java.time.Instant.ofEpochMilli(syncState.lastSuccessAt)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("M/d HH:mm"))
        } else {
            null
        }
    }
    val sdkAvailable = remember {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && CloudFileSyncManager.sdkAvailable()
    }
    val notConfiguredText = stringResource(R.string.mega_sync_status_not_configured)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(stringResource(R.string.sync_title_mega_sync), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(
                stringResource(R.string.mega_sync_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.P -> {
                    Text(stringResource(R.string.mega_sync_android_version_unsupported))
                }
                !sdkAvailable -> {
                    Text(stringResource(R.string.mega_sync_sdk_missing))
                }
                !configured -> {
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.mega_sync_email_label)) },
                        singleLine = true,
                        enabled = !busy
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.mega_sync_password_label)) },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.mega_sync_mfa_label)) },
                        singleLine = true,
                        enabled = !busy
                    )
                    Button(
                        onClick = {
                            busy = true
                            scope.launch {
                                status = CloudFileSyncManager.login(
                                    context = context,
                                    email = email,
                                    password = password,
                                    pin = pin.takeIf { it.isNotBlank() }
                                )
                                configured = CloudFileSyncManager.isConfigured(context)
                                if (configured) {
                                    email = CloudFileSyncManager.linkedEmail(context).orEmpty()
                                    password = ""
                                    pin = ""
                                }
                                busy = false
                            }
                        },
                        enabled = !busy && email.isNotBlank() && password.isNotBlank()
                    ) {
                        Text(
                            stringResource(
                                if (busy) R.string.mega_sync_connecting
                                else R.string.mega_sync_login_button
                            )
                        )
                    }
                    Text(
                        stringResource(R.string.mega_sync_session_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    Text(
                        stringResource(
                            R.string.mega_sync_connected_account,
                            CloudFileSyncManager.linkedEmail(context).orEmpty()
                        )
                    )
                    Text(
                        text = lastSyncedText?.let { stringResource(R.string.mega_sync_last_success, it) }
                            ?: stringResource(R.string.mega_sync_never_synced),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = syncState.message.ifBlank { status },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (syncState.lastFailed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        status = CloudFileSyncManager.syncNow(context)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            enabled = !syncing
                        ) {
                            if (syncing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                stringResource(
                                    if (syncing) R.string.mega_sync_syncing
                                    else R.string.mega_sync_now_button
                                )
                            )
                        }
                        TextButton(
                            onClick = {
                                CloudFileSyncManager.disconnect(context)
                                configured = false
                                status = notConfiguredText
                            },
                            enabled = !syncing
                        ) {
                            Text(stringResource(R.string.mega_sync_disconnect_button))
                        }
                    }
                    Text(
                        stringResource(R.string.mega_sync_auto_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.mega_sync_runtime_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (status.isNotBlank() && !configured) {
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
