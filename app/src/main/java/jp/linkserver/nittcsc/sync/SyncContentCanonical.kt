package jp.linkserver.nittcsc.sync

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 同期内容の同一判定用正規形。
 *
 * 目的は「取り込み直後の誤dirtyで同一内容を再アップロードし、相手端末と
 * 無限ピンポンする」ことの防止であり、表現差だけのものを同一とみなす。
 * 一方で本物の差分（値変更・削除）を同一とみなすと dirty が消えて更新が
 * 失われるため、次は同一にしない。
 * - データセットの空配列（全削除）とキー欠落（送らない・既存保持）
 * - calendarAutomation の generatedAt 差（鮮度維持の再発行）
 * - 既定値でない設定値、重複行の件数差（課題・予定・長期休み・通知除外）
 *
 * 正規化する表現差:
 * - キー順、データセット行の配列順、数値表現（20 と 20.0）
 * - 空文字・空白のみ・null とキー欠落（任意項目）
 * - 取り込み時正規化: 既定値補完、trim、不正行の隔離・破棄、値のクランプ、
 *   主キー重複の後勝ち、ensureLessonRows / syncDayTypes が足す既定行
 * - calendarAutomation の発行元（sourceDeviceId）差、daySignals の順序
 * - 端末固有項目: settings のカレンダー連携項目・hfToken、課題/予定の
 *   lessonId（端末ローカルな行ID）、syncPayload の device / excludedDatasets /
 *   metadata.updatedByDeviceId（発行元・端末ローカルな選択）
 * - settings 内に文字列で埋め込まれた JSON（キー順・空白）
 */

private enum class CanonicalContext {
    SNAPSHOT_ROOT,
    SYNC_ROOT,
    SETTINGS,
    CALENDAR_AUTOMATION,
    METADATA,
    METADATA_ENTRY,
    EXAM_TIMETABLES,
    GENERIC,
}

/** スナップショット（exportAllData 形式）の正規形。 */
internal fun canonicalSyncSnapshot(payload: JSONObject): String =
    canonicalObject(payload, CanonicalContext.SNAPSHOT_ROOT)

/** 旧名。スナップショット正規形の別名として残す。 */
internal fun canonicalSyncPayload(payload: JSONObject): String = canonicalSyncSnapshot(payload)

/** syncPayload（exportSyncPayload 形式）の正規形。発行元差は除く。 */
internal fun canonicalSyncDatasetPayload(payload: JSONObject): String =
    canonicalObject(payload, CanonicalContext.SYNC_ROOT)

/**
 * データセット1件分の正規形。値が無い（キー欠落）場合は空文字を返し、
 * 空配列 `[]`（全削除）とは区別する。calendarAutomation の空オブジェクトだけは
 * 「未発行」としてキー欠落と同一に扱う。
 */
internal fun canonicalSyncDataset(datasetKey: String, value: Any?): String =
    canonicalDatasetValue(datasetKey, value) ?: ""

internal fun isSameSyncDatasetContent(datasetKey: String, local: Any?, remote: Any?): Boolean =
    canonicalSyncDataset(datasetKey, local) == canonicalSyncDataset(datasetKey, remote)

/**
 * データセット内容ハッシュ。JSONObject.toString() の文字列ハッシュはキー順で
 * 変わるため、受信内容を記録しても再exportで一致せず、メタ時刻が進んで
 * 再アップロードの原因になっていた。正規形のハッシュで比較する。
 */
internal fun syncDatasetContentHash(datasetKey: String, value: Any?): String {
    val canonical = canonicalSyncDataset(datasetKey, value)
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

/**
 * 旧形式（JSONObject.toString().hashCode() の10進文字列）の保存済みハッシュか。
 * 新形式は64桁小文字hex。更新直後の初回exportで旧ハッシュと新ハッシュが
 * 不一致になり、未変更でもメタ時刻が進んで相手の実変更に勝ってしまうため、
 * 旧形式は「初回記録」として扱い時刻を進めない。
 */
internal fun isLegacySyncDatasetContentHash(stored: String?): Boolean =
    stored != null && !(stored.length == 64 && stored.all { it in '0'..'9' || it in 'a'..'f' })

internal fun isSameSyncContent(localPayload: JSONObject, remotePayload: String): Boolean =
    runCatching {
        canonicalSyncSnapshot(localPayload) == canonicalSyncSnapshot(JSONObject(remotePayload))
    }.getOrDefault(false)

/**
 * envelope 全体（スナップショット + syncPayload）の同一判定。
 *
 * 以前はスナップショットだけを比較していたため、syncPayload 側だけが違う
 * （メタ時刻の前進、パーティション等のデータセット差）場合に「同一」と
 * 誤判定してアップロードを止め、dirty まで消していた。逆に syncPayload を
 * 素朴に比較すると device / excludedDatasets / updatedByDeviceId といった
 * 発行元・端末ローカルな差で常時不一致になりピンポンが戻るため、それらを
 * 除いた正規形で比較する。
 *
 * リモートに syncPayload が無い（旧形式・互換性なしで破棄済み）場合は同一と
 * みなさず、syncPayload 付きで1回アップロードして形式を回復させる。
 */
internal fun isSameSyncEnvelopeContent(
    localPayload: JSONObject,
    localSyncPayload: JSONObject,
    remotePayload: String,
    remoteSyncPayload: JSONObject?,
): Boolean {
    if (remoteSyncPayload == null) return false
    return runCatching {
        canonicalSyncSnapshot(localPayload) ==
            canonicalSyncSnapshot(JSONObject(remotePayload)) &&
            canonicalSyncDatasetPayload(localSyncPayload) ==
            canonicalSyncDatasetPayload(remoteSyncPayload)
    }.getOrDefault(false)
}

// ---------------------------------------------------------------------------
// オブジェクト正規化
// ---------------------------------------------------------------------------

private val SNAPSHOT_DATASET_KEYS = setOf(
    "lessons", "longBreaks", "dayTypes", "tasks", "plans", "cancelledLessons",
    "changedLessons", "lessonNotes", "examDaySchedules", "examLessons",
    "lessonNotificationExclusions",
)

private val SYNC_DATASET_KEYS = setOf(
    "tasks", "plans", "dayTypes", "longBreaks", "cancelledLessons",
    "changedLessons", "lessonNotes", "lessonNotificationExclusions",
)

private fun isLessonPartitionKey(key: String): Boolean {
    val parts = key.split('/')
    return parts.size == 3 && parts[0] == "lessons" &&
        parts[1].toIntOrNull() != null && (parts[2] == "FIRST" || parts[2] == "SECOND")
}

private fun canonicalObject(obj: JSONObject, context: CanonicalContext): String {
    val entries = sortedMapOf<String, String>()
    for (key in obj.keys()) {
        val value = obj.opt(key)
        val rendered = when (context) {
            CanonicalContext.SNAPSHOT_ROOT -> canonicalSnapshotRootValue(key, value)
            CanonicalContext.SYNC_ROOT -> canonicalSyncRootValue(key, value)
            CanonicalContext.SETTINGS -> canonicalSettingsValue(obj, key, value)
            CanonicalContext.CALENDAR_AUTOMATION -> canonicalCalendarValue(obj, key, value)
            CanonicalContext.METADATA -> (value as? JSONObject)?.let {
                canonicalObject(it, CanonicalContext.METADATA_ENTRY)
            } ?: canonicalGenericValue(value)
            CanonicalContext.METADATA_ENTRY -> when (key) {
                // 発行元は内容ではない。時刻だけがマージ判定に効く。
                "updatedByDeviceId" -> null
                "updatedAt" -> canonicalNumber(value)?.takeIf { it != "0" }
                else -> canonicalGenericValue(value)
            }
            CanonicalContext.EXAM_TIMETABLES -> when (key) {
                "days" -> canonicalDatasetValue("examDaySchedules", value)
                "lessons" -> canonicalDatasetValue("examLessons", value)
                else -> canonicalGenericValue(value)
            }
            CanonicalContext.GENERIC -> canonicalGenericValue(value)
        }
        if (rendered != null) entries[key] = rendered
    }
    if (context == CanonicalContext.METADATA) {
        // 中身が空のメタ（updatedAt 欠落・0）はキー欠落と同一。
        entries.entries.removeAll { it.value == "{}" }
    }
    return entries.entries.joinToString(",", "{", "}") { (key, rendered) ->
        JSONObject.quote(key) + ":" + rendered
    }
}

private fun canonicalSnapshotRootValue(key: String, value: Any?): String? = when {
    key == "exportedAt" -> null
    key == "settings" -> (value as? JSONObject)?.let {
        canonicalObject(it, CanonicalContext.SETTINGS)
    } ?: canonicalGenericValue(value)
    key == "calendarAutomation" -> canonicalDatasetValue(key, value)
    key in SNAPSHOT_DATASET_KEYS -> canonicalDatasetValue(key, value)
    else -> canonicalGenericValue(value)
}

private fun canonicalSyncRootValue(key: String, value: Any?): String? = when {
    // 発行端末と、その端末のカテゴリ選択は内容ではない。
    key == "device" || key == "excludedDatasets" -> null
    key == "settings" -> (value as? JSONObject)?.let {
        canonicalObject(it, CanonicalContext.SETTINGS)
    } ?: canonicalGenericValue(value)
    key == "calendarAutomation" -> canonicalDatasetValue(key, value)
    key == "examTimetables" -> (value as? JSONObject)?.let {
        canonicalObject(it, CanonicalContext.EXAM_TIMETABLES)
    } ?: canonicalGenericValue(value)
    key == "metadata" -> (value as? JSONObject)?.let {
        canonicalObject(it, CanonicalContext.METADATA)
    } ?: canonicalGenericValue(value)
    key in SYNC_DATASET_KEYS || isLessonPartitionKey(key) ->
        canonicalDatasetValue(if (isLessonPartitionKey(key)) "lessons" else key, value)
    else -> canonicalGenericValue(value)
}

/** データセット値の正規形。null は「キー欠落と同一」を表す。 */
private fun canonicalDatasetValue(rawDatasetKey: String, value: Any?): String? {
    if (value == null || value === JSONObject.NULL) return null
    // 時間割パーティション（lessons/yyyy/TERM）も lessons 行として正規化する。
    val datasetKey = if (isLessonPartitionKey(rawDatasetKey)) "lessons" else rawDatasetKey
    return when (datasetKey) {
        "settings" -> (value as? JSONObject)?.let {
            canonicalObject(it, CanonicalContext.SETTINGS)
        } ?: canonicalGenericValue(value)
        "calendarAutomation" -> if (value is JSONObject) {
            // 空オブジェクトは未発行としてキー欠落と同一（null を返す）。
            canonicalObject(value, CanonicalContext.CALENDAR_AUTOMATION)
                .takeIf { rendered -> rendered != "{}" }
        } else {
            canonicalGenericValue(value)
        }
        "examTimetables" -> (value as? JSONObject)?.let {
            canonicalObject(it, CanonicalContext.EXAM_TIMETABLES)
        } ?: canonicalGenericValue(value)
        else -> (value as? JSONArray)?.let { canonicalDatasetArray(datasetKey, it) }
            ?: canonicalGenericValue(value)
    }
}

private fun canonicalGenericValue(value: Any?): String? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> canonicalObject(value, CanonicalContext.GENERIC)
    is JSONArray -> (0 until value.length())
        // 配列要素の空文字・null は件数として意味を持つため落とさない。
        .map { canonicalGenericValue(value.opt(it)) ?: JSONObject.quote("") }
        .sorted()
        .joinToString(",", "[", "]")
    is String -> value.takeIf { it.isNotBlank() }?.let(JSONObject::quote)
    is Boolean -> value.toString()
    is Number -> canonicalNumber(value)
    else -> JSONObject.quote(value.toString())
}

private fun canonicalNumber(value: Any?): String? {
    val decimal = when (value) {
        is Number -> runCatching { BigDecimal(value.toString()) }.getOrNull()
        is String -> value.trim().toBigDecimalOrNull()
        else -> null
    } ?: return canonicalGenericValue(value)
    val stripped = decimal.stripTrailingZeros()
    return if (stripped.signum() == 0) "0" else stripped.toPlainString()
}

// ---------------------------------------------------------------------------
// データセット行の正規化
// ---------------------------------------------------------------------------

/** 主キーで後勝ちになるデータセットと、その主キーフィールド。 */
private fun primaryKeyFields(datasetKey: String): List<String>? = when (datasetKey) {
    "lessons" -> listOf("academicYear", "timetableTerm", "dayOfWeek", "slotIndex")
    "dayTypes", "examDaySchedules" -> listOf("date")
    "cancelledLessons", "changedLessons", "lessonNotes", "examLessons" ->
        listOf("date", "slotIndex")
    else -> null
}

private fun canonicalDatasetArray(datasetKey: String, array: JSONArray): String {
    val keyFields = primaryKeyFields(datasetKey)
    val byPrimaryKey = linkedMapOf<String, String>()
    val rows = mutableListOf<String>()
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index)
        val rendered = if (row != null) {
            canonicalDatasetRow(datasetKey, row)
        } else {
            canonicalGenericValue(array.opt(index))
        } ?: continue
        if (row != null && keyFields != null) {
            // 取り込みは主キー upsert のため、重複行は後勝ちで1行になる。
            byPrimaryKey[primaryKeyOf(datasetKey, row, keyFields)] = rendered
        } else {
            rows += rendered
        }
    }
    return (rows + byPrimaryKey.values).sorted().joinToString(",", "[", "]")
}

private fun primaryKeyOf(datasetKey: String, row: JSONObject, fields: List<String>): String =
    fields.joinToString("|") { field ->
        val value = row.opt(field)
        when {
            value == null || value === JSONObject.NULL ->
                if (datasetKey == "lessons" && field == "timetableTerm") "FIRST" else ""
            value is Number -> canonicalNumber(value) ?: value.toString()
            else -> value.toString()
        }
    }

/** 行の正規形。null は取り込みで破棄・既定行化される行（比較から除く）。 */
private fun canonicalDatasetRow(datasetKey: String, row: JSONObject): String? {
    if (isRowDroppedOnImport(datasetKey, row)) return null
    val entries = sortedMapOf<String, String>()
    for (key in row.keys()) {
        val rendered = canonicalRowValue(datasetKey, row, key, row.opt(key)) ?: continue
        entries[key] = rendered
    }
    if (datasetKey == "lessons" && isEmptyLessonRow(entries)) return null
    if (datasetKey == "dayTypes" && entries.keys == setOf("date")) return null
    return entries.entries.joinToString(",", "{", "}") { (key, rendered) ->
        JSONObject.quote(key) + ":" + rendered
    }
}

/** ensureLessonRows が足す空行（WEEKLY で科目・教師・場所がすべて空）。 */
private fun isEmptyLessonRow(entries: Map<String, String>): Boolean =
    entries.keys.all {
        it in setOf("academicYear", "timetableTerm", "dayOfWeek", "slotIndex")
    }

/** 取り込み時に破棄される行か（SchedulerDataTransfer の各 apply/import に対応）。 */
private fun isRowDroppedOnImport(datasetKey: String, row: JSONObject): Boolean {
    val slot = intValue(row.opt("slotIndex"))
    return when (datasetKey) {
        "changedLessons" ->
            slot !in 0..11 || stringValue(row.opt("subject")).isNullOrBlank()
        "lessonNotes" ->
            slot !in 0..11 || stringValue(row.opt("text")).isNullOrBlank()
        "cancelledLessons" -> slot !in 0..11
        "lessonNotificationExclusions" -> stringValue(row.opt("subject")).isNullOrBlank()
        "examLessons" -> {
            if (slot !in 0..11) {
                true
            } else {
                val start = clampedInt(row, "startHour", 8, 0..23) * 60 +
                    clampedInt(row, "startMinute", 50, 0..59)
                val end = clampedInt(row, "endHour", 9, 0..23) * 60 +
                    clampedInt(row, "endMinute", 40, 0..59)
                end <= start
            }
        }
        else -> false
    }
}

private fun canonicalRowValue(
    datasetKey: String,
    row: JSONObject,
    key: String,
    value: Any?,
): String? {
    if (value == null || value === JSONObject.NULL) return null
    // 課題・予定の lessonId は端末ローカルな行IDで、他端末では意味を持たない。
    if ((datasetKey == "tasks" || datasetKey == "plans") && key == "lessonId") return null

    val trimmed = if (key in trimFields(datasetKey)) {
        (value as? String)?.trim() ?: value
    } else {
        value
    }
    if (trimmed is String && trimmed.isBlank()) return null

    // 取り込み時のクランプを先に適用してから既定値判定する。
    val clamped = clampRowValue(datasetKey, key, trimmed)
    if (isDefaultRowValue(datasetKey, row, key, clamped)) return null
    if (datasetKey == "dayTypes" && key == "holidaySpecialLabel" &&
        stringValue(row.opt("dayType")) != "HOLIDAY"
    ) {
        return null
    }
    if (datasetKey == "dayTypes" && key == "overrideLessonDayOfWeek" &&
        intValue(clamped) !in 1..6
    ) {
        return null
    }
    return canonicalGenericValue(clamped)
}

private fun trimFields(datasetKey: String): Set<String> = when (datasetKey) {
    "changedLessons" -> setOf("subject", "teacher", "location")
    "lessonNotes" -> setOf("text")
    "examDaySchedules" -> setOf("examName")
    "examLessons" -> setOf("subject", "teacher", "location", "memo")
    "lessonNotificationExclusions" -> setOf("subject", "teacher")
    else -> emptySet()
}

private fun clampRowValue(datasetKey: String, key: String, value: Any?): Any? {
    val range = when (datasetKey to key) {
        "examDaySchedules" to "arrivalHour", "examLessons" to "startHour",
        "examLessons" to "endHour" -> 0..23
        "examDaySchedules" to "arrivalMinute", "examLessons" to "startMinute",
        "examLessons" to "endMinute" -> 0..59
        else -> null
    } ?: return value
    return intValue(value)?.coerceIn(range) ?: value
}

/** 取り込み時に補われる既定値と等しいか（キー欠落と同一に扱う）。 */
private fun isDefaultRowValue(
    datasetKey: String,
    row: JSONObject,
    key: String,
    value: Any?,
): Boolean {
    val defaults: Map<String, Any> = when (datasetKey) {
        "lessons" -> mapOf("mode" to "WEEKLY", "timetableTerm" to "FIRST")
        "dayTypes" -> mapOf("dayType" to "A")
        "tasks", "plans" -> mapOf(
            "dueHour" to 23, "dueMinute" to 59, "isCompleted" to false,
            "priority" to 0, "useTeacherMatching" to false,
            "reminderEnabled" to false, "reminderHour" to 20, "reminderMinute" to 0,
        )
        "examDaySchedules" -> mapOf("arrivalHour" to 8, "arrivalMinute" to 30)
        "examLessons" -> mapOf(
            "startHour" to 8, "startMinute" to 50, "endHour" to 9, "endMinute" to 40,
        )
        "lessonNotificationExclusions" -> mapOf("matchTeacher" to false)
        else -> emptyMap()
    }
    val default = defaults[key] ?: return false
    return valuesEqual(value, default)
}

private fun valuesEqual(value: Any?, default: Any): Boolean = when (default) {
    is Int -> intValue(value) == default
    is Boolean -> booleanValue(value) == default
    is String -> stringValue(value) == default
    else -> value == default
}

private fun intValue(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().toIntOrNull()
    else -> null
}

private fun booleanValue(value: Any?): Boolean? = when (value) {
    is Boolean -> value
    is String -> value.trim().lowercase().let {
        if (it == "true") true else if (it == "false") false else null
    }
    else -> null
}

private fun stringValue(value: Any?): String? = value as? String

private fun clampedInt(row: JSONObject, key: String, default: Int, range: IntRange): Int =
    (intValue(row.opt(key)) ?: default).coerceIn(range)

// ---------------------------------------------------------------------------
// settings 正規化（importedSettingsEntity の既定値・クランプに対応）
// ---------------------------------------------------------------------------

private val SETTINGS_DEFAULTS: Map<String, Any> = mapOf(
    "enableLocalAi" to false,
    "enableNaturalLanguageTaskAdd" to false,
    "enableLessonNotes" to true,
    "periodsPerDay" to 4,
    "periodDurationMin" to 90,
    "breakBetweenPeriodsMin" to 10,
    "lunchBreakMin" to 60,
    "lunchAfterPeriod" to 2,
    "firstPeriodStartHour" to 8,
    "firstPeriodStartMinute" to 40,
    "useKosenMode" to true,
    "enableSemesterTimetables" to true,
    "secondTermStartMonth" to 10,
    "secondTermStartDay" to 1,
    "useDrawerNavigation" to false,
    "showSyncButton" to false,
    "showCurrentTimeMarker" to false,
    "arrivalHour" to 8,
    "arrivalMinute" to 30,
    "departureHour" to -1,
    "departureMinute" to -1,
    "unifyTaskPlanView" to false,
    "showWeekdayOnDates" to false,
    "enableTlsSync" to false,
    "useAdvancedTimeSettingsUi" to false,
    "lessonStartNotificationEnabled" to false,
    "lessonStartNotificationMinutesBefore" to 10,
    "lessonStartNotificationLiveUpdatesEnabled" to true,
    "lessonStartNotificationProgressCountsDown" to false,
    "lessonStartNotificationLiveUpdateEarlyMinutes" to 0,
    "lessonStartNotificationChipMode" to "MINUTE_TEXT",
    "enableAbTimetable" to true,
    "enableExamTimetable" to true,
    "examPeriodsPerDay" to 4,
    "examPeriodDurationMin" to 50,
    "examBreakBetweenPeriodsMin" to 20,
    "examLunchBreakMin" to 50,
    "examLunchAfterPeriod" to 3,
    "examFirstPeriodStartHour" to 8,
    "examFirstPeriodStartMinute" to 50,
    "examArrivalHour" to 8,
    "examArrivalMinute" to 30,
    "enableSaturdayClasses" to false,
)

/** 同期では運ばない端末固有設定と秘密情報。 */
private val DEVICE_LOCAL_SETTINGS_KEYS = setOf(
    "addTasksToCalendar", "syncLessonsToCalendar",
    "lessonCalendarSyncStart", "lessonCalendarSyncEnd", "hfToken",
)

private fun canonicalSettingsValue(settings: JSONObject, key: String, value: Any?): String? {
    if (value == null || value === JSONObject.NULL) return null
    if (key in DEVICE_LOCAL_SETTINGS_KEYS) return null
    if (key == "schedulePresetsJson" || key == "lessonNotificationConfigJson") {
        return canonicalEmbeddedJson(value)
    }
    if (key == "periodLabelStyle") {
        // 欠落・不正値は useKosenMode から導出される。
        val derived = if (booleanValue(settings.opt("useKosenMode")) ?: true) {
            "PAIR_KOSHI"
        } else {
            "SINGLE_KOSHI"
        }
        val style = stringValue(value)
        return if (style == null || style == derived ||
            style !in setOf("PAIR_KOSHI", "SINGLE_KOSHI")
        ) {
            null
        } else {
            JSONObject.quote(style)
        }
    }
    if (key == "arrivalTimeAuto") {
        // 欠落時の既定は到着時刻からの旧形式判定（8:30 または範囲外なら自動）。
        val hour = intValue(settings.opt("arrivalHour")) ?: 8
        val minute = intValue(settings.opt("arrivalMinute")) ?: 30
        val derived = hour !in 0..23 || minute !in 0..59 || (hour == 8 && minute == 30)
        return if (booleanValue(value) == derived) null else canonicalGenericValue(value)
    }
    if (key == "activeAcademicYear") {
        val year = intValue(value) ?: return canonicalGenericValue(value)
        val derived = runCatching {
            val termStart = LocalDate.parse(stringValue(settings.opt("termStart")))
            if (termStart.monthValue >= 4) termStart.year else termStart.year - 1
        }.getOrNull()
        return if (year <= 0 || year == derived) null else year.toString()
    }
    if (key == "secondTermStartMonth" || key == "secondTermStartDay") {
        val month = intValue(settings.opt("secondTermStartMonth")) ?: 10
        val day = intValue(settings.opt("secondTermStartDay")) ?: 1
        // 不正な後期開始日は 10/1 に倒される。
        if (!isValidSecondTermStart(month, day)) return null
    }
    val clamped = clampSettingsValue(settings, key, value)
    val default = SETTINGS_DEFAULTS[key]
    if (default != null && valuesEqual(clamped, default)) return null
    if (clamped is String && clamped.isBlank()) return null
    return canonicalGenericValue(clamped)
}

private fun isValidSecondTermStart(month: Int, day: Int): Boolean {
    val valid = runCatching { LocalDate.of(2024, month, day) }.isSuccess &&
        !(month == 2 && day == 29)
    return valid && !(month == 4 && day == 1)
}

private fun clampSettingsValue(settings: JSONObject, key: String, value: Any?): Any? {
    val range = when (key) {
        "lessonStartNotificationLiveUpdateEarlyMinutes" -> 0..5
        "examPeriodsPerDay" -> 1..12
        "examPeriodDurationMin" -> 10..180
        "examBreakBetweenPeriodsMin" -> 0..120
        "examLunchBreakMin" -> 0..180
        "examLunchAfterPeriod" -> {
            val periods = (intValue(settings.opt("examPeriodsPerDay")) ?: 4).coerceIn(1, 12)
            0..periods
        }
        "examFirstPeriodStartHour", "examArrivalHour" -> 0..23
        "examFirstPeriodStartMinute", "examArrivalMinute" -> 0..59
        else -> null
    } ?: return value
    return intValue(value)?.coerceIn(range) ?: value
}

/**
 * 文字列に埋め込まれた JSON の正規形。キー順と空白だけを除き、配列順
 * （プリセットの並び等）と空白文字列（テンプレート等）は意味を持つため保つ。
 * 空・空オブジェクト・空配列はキー欠落と同一。
 */
private fun canonicalEmbeddedJson(value: Any?): String? {
    val text = stringValue(value) ?: return canonicalGenericValue(value)
    if (text.isBlank()) return null
    val parsed = runCatching {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
    }.getOrNull() ?: return JSONObject.quote(text)
    val rendered = canonicalEmbeddedValue(parsed)
    return rendered.takeIf { it != "{}" && it != "[]" }
}

private fun canonicalEmbeddedValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> value.keys().asSequence().sorted()
        .joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonicalEmbeddedValue(value.opt(key))
        }
    is JSONArray -> (0 until value.length())
        .joinToString(",", "[", "]") { canonicalEmbeddedValue(value.opt(it)) }
    is String -> JSONObject.quote(value)
    is Boolean -> value.toString()
    is Number -> canonicalNumber(value) ?: JSONObject.quote(value.toString())
    else -> JSONObject.quote(value.toString())
}

// ---------------------------------------------------------------------------
// calendarAutomation 正規化
// ---------------------------------------------------------------------------

private fun canonicalCalendarValue(obj: JSONObject, key: String, value: Any?): String? {
    if (value == null || value === JSONObject.NULL) return null
    return when (key) {
        // 発行元端末の違いは内容の違いではない（中継・端末ID再生成で変わる）。
        "sourceDeviceId" -> null
        "generatedAt" -> canonicalNumber(value)?.takeIf { it != "0" }
        "dayReadable" -> if (booleanValue(value) == false) null else canonicalGenericValue(value)
        "daySignals" -> canonicalDaySignals(value)
        "dayDecisionIssued" -> {
            // 欠落時は dayReadable が既定（旧形式互換）。
            val dayReadable = booleanValue(obj.opt("dayReadable")) ?: false
            if (booleanValue(value) == dayReadable) null else canonicalGenericValue(value)
        }
        "scheduleDecisionIssued" -> {
            // 欠落時は scheduleDate の有無が既定（旧形式互換）。
            val hasScheduleDate = !stringValue(obj.opt("scheduleDate")).isNullOrBlank()
            if (booleanValue(value) == hasScheduleDate) null else canonicalGenericValue(value)
        }
        else -> canonicalGenericValue(value)
    }
}

/** "epochDay:S/H" のカンマ区切り。順序と重複（後勝ち）・不正要素を正規化する。 */
private fun canonicalDaySignals(value: Any?): String? {
    val text = stringValue(value) ?: return canonicalGenericValue(value)
    if (text.isBlank()) return null
    val signals = sortedMapOf<Long, String>()
    for (part in text.split(",")) {
        val pieces = part.trim().split(":")
        if (pieces.size != 2) continue
        val epochDay = pieces[0].trim().toLongOrNull() ?: continue
        val signal = pieces[1].trim()
        if (signal != "S" && signal != "H") continue
        signals[epochDay] = signal
    }
    if (signals.isEmpty()) return null
    return JSONObject.quote(
        signals.entries.joinToString(",") { (epochDay, signal) -> "$epochDay:$signal" }
    )
}
