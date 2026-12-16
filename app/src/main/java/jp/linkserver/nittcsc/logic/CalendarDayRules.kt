package jp.linkserver.nittcsc.logic

/**
 * 端末カレンダーの1日分の予定（Android非依存）。
 * Issue #8（時程の自動切替）と #4（土曜授業・休校の自動判定）で共通利用する想定。
 * 読み取りは calendar/CalendarDayEventReader、判定はこのファイルの純粋関数で行う。
 */
data class CalendarDayEvent(
    val title: String,
    val description: String = "",
    val allDay: Boolean = false
) {
    val searchableText: String get() = "$title\n$description"
}

/** 全角英数字・空白・大文字小文字の揺れを吸収する（例: 「４ 時間授業」→「4時間授業」）。 */
fun normalizeCalendarRuleText(text: String, preserveRegexEscapes: Boolean = false): String = buildString {
    var escaped = false
    for (ch in text) {
        // 正規表現の \S 等を小文字化して意味を変えない。
        if (preserveRegexEscapes && escaped) { append(ch); escaped = false; continue }
        if (preserveRegexEscapes && ch == '\\') { append(ch); escaped = true; continue }
        when {
            ch in '０'..'９' -> append('0' + (ch - '０'))
            ch in 'Ａ'..'Ｚ' -> append('a' + (ch - 'Ａ'))
            ch in 'ａ'..'ｚ' -> append('a' + (ch - 'ａ'))
            ch.isWhitespace() || ch == '　' -> Unit
            else -> append(ch.lowercaseChar())
        }
    }
}

private val REGEX_META = setOf('|', '(', ')', '[', ']', '*', '+', '?', '.', '^', '$', '{', '}', '\\')

/**
 * パターン判定。正規表現メタ文字を含みコンパイルできれば正規表現として、
 * そうでなければ（不正な正規表現を含む）部分一致として扱う。
 * 正規化後の文字列に対して判定するので、パターン側も正規化する。
 */
/**
 * 保存時検証。問題なければ null、あれば理由（"too_long" / "invalid_regex" /
 * "matches_empty"）を返す。空欄は「プリセット名で判定」を意味するので許可する。
 *
 * "matches_empty": `短縮|`・`()`・`.*`・`^` のように空文字列へ一致する
 * 正規表現は、どの予定にも一致してしまうため弾く。
 */
fun validateCalendarRulePattern(pattern: String): String? {
    val raw = pattern.trim()
    if (raw.isEmpty()) return null
    if (raw.length > 200) return "too_long"
    if (raw.none { it in REGEX_META }) return null
    val regex = runCatching {
        Regex(normalizeCalendarRuleText(raw, preserveRegexEscapes = true))
    }.getOrNull() ?: return "invalid_regex"
    if (regex.containsMatchIn("")) return "matches_empty"
    return null
}

fun calendarRuleMatches(pattern: String, event: CalendarDayEvent): Boolean {
    val raw = pattern.trim()
    if (raw.isEmpty()) return false
    val text = normalizeCalendarRuleText(event.searchableText)
    if (raw.any { it in REGEX_META }) {
        val regex = runCatching { Regex(normalizeCalendarRuleText(raw, preserveRegexEscapes = true)) }.getOrNull()
        if (regex != null) {
            // 同期・インポート経由で入り込んだ空一致パターンは全予定に一致
            // してしまうため、実行時も無効化する（保存時検証の二重防御）。
            if (regex.containsMatchIn("")) return false
            return regex.containsMatchIn(text)
        }
    }
    return text.contains(normalizeCalendarRuleText(raw))
}

fun calendarRuleMatchesAny(pattern: String, events: List<CalendarDayEvent>): Boolean =
    events.any { calendarRuleMatches(pattern, it) }

/**
 * 自動切替へオプトインしているか（判定文字列か既定のどちらかが設定済み）。
 * カレンダーを読む前に判定すること。未オプトインの既存プリセット利用者の
 * カレンダーを、他機能の権限許可だけで読み続けないため。
 */
fun isSchedulePresetAutoSwitchOptedIn(rules: List<SchedulePresetCalendarRule>): Boolean =
    rules.any { it.pattern.isNotBlank() || it.isDefault }

/** 時程プリセット1件分のカレンダー対応付け。pattern が空ならプリセット名で判定する。 */
data class SchedulePresetCalendarRule(
    val presetId: String,
    val presetName: String,
    val pattern: String = "",
    val isDefault: Boolean = false
) {
    val effectivePattern: String get() = pattern.ifBlank { presetName }
}

sealed interface SchedulePresetDecision {
    /** カレンダー予定に一致したプリセットへ切り替える。 */
    data class Matched(val presetId: String) : SchedulePresetDecision
    /** 一致なし。既定（通常）プリセットへ戻す。 */
    data class Default(val presetId: String) : SchedulePresetDecision
    /** 複数の異なるプリセットに一致。誤判定を避けて変更しない。 */
    data class Ambiguous(val presetIds: List<String>) : SchedulePresetDecision
    /** 一致なし・既定なし。変更しない。 */
    data object NoMatch : SchedulePresetDecision
}

/**
 * 判定順序:
 * 1. 明示パターン／プリセット名に一致するものが1件だけ → それ
 * 2. 複数一致 → Ambiguous（変更しないフォールバック）
 * 3. 一致なし → 既定プリセットがあれば Default、なければ NoMatch
 * 既定プリセット自身が一致した場合は Matched として扱う。
 */
fun decideSchedulePreset(
    rules: List<SchedulePresetCalendarRule>,
    events: List<CalendarDayEvent>
): SchedulePresetDecision {
    if (rules.isEmpty()) return SchedulePresetDecision.NoMatch
    // オプトイン: 判定文字列か既定（通常）が1件も設定されていなければ自動切替しない。
    // 既存のプリセット名だけで、アップデート直後から勝手に切り替わるのを防ぐ。
    if (!isSchedulePresetAutoSwitchOptedIn(rules)) return SchedulePresetDecision.NoMatch
    val matched = rules.filter { calendarRuleMatchesAny(it.effectivePattern, events) }
    return when {
        matched.size == 1 -> SchedulePresetDecision.Matched(matched.single().presetId)
        matched.size > 1 -> SchedulePresetDecision.Ambiguous(matched.map { it.presetId })
        else -> rules.firstOrNull { it.isDefault }
            ?.let { SchedulePresetDecision.Default(it.presetId) }
            ?: SchedulePresetDecision.NoMatch
    }
}
