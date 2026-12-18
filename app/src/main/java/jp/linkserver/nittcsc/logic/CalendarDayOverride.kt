package jp.linkserver.nittcsc.logic

import jp.linkserver.nittcsc.data.DayType
import jp.linkserver.nittcsc.data.DayTypeEntity
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Issue #4: 端末カレンダーの予定名から「登校日 / 休日」を判定する純粋ロジック。
 *
 * Android API には依存しない。CalendarContract の読み取りは
 * `calendar/DeviceCalendarDayOverrideReader` 側で行い、ここへ
 * [CalendarEventSnapshot] として渡す。
 *
 * 判定結果は Room の `day_types` へ書き戻さない。`day_types` は端末間同期の
 * 対象であり、また手動設定と自動生成行が同じテーブルに混在するため、
 * カレンダー由来の値を書くと手動設定を失う。他端末へは判定結果専用
 * データセット（calendarAutomation）で運び、受信側でもオーバーレイする。
 * 代わりに [applyCalendarDayOverride] で読み取り時にオーバーレイする。
 */

/** カレンダー予定から得られた、その日に対する明示的な信号。 */
enum class CalendarDaySignal {
    /** 「登校」等に一致: 土曜・祝日でも授業日として扱う。 */
    SCHOOL,

    /** 「休日」等に一致: 平日でも休日として扱う。 */
    HOLIDAY,
}

/** CalendarContract.Instances の1行分。終日予定は UTC 0時始まりで返る前提。 */
data class CalendarEventSnapshot(
    val title: String,
    val beginMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    val description: String? = null,
    val customAppPackage: String? = null,
    val customAppUri: String? = null,
)

/**
 * 設定値。既定は無効（既存ユーザーの土曜授業の挙動を勝手に変えない）。
 * パターンは正規表現。空文字は「その信号を使わない」を意味する。
 * 端末ローカル設定として保存し、端末間同期の対象にしない
 * （カレンダー権限と同期済みカレンダーは端末ごとに違うため）。
 */
data class CalendarDayOverrideConfig(
    val enabled: Boolean = false,
    val schoolPattern: String = "登校",
    val holidayPattern: String = "休日|休校",
)

/**
 * 設定 + 直近の読み取り結果のスナップショット。
 * [readable] が false のとき（権限なし・読み取り失敗・未取得）は
 * [signals] を無視し、従来挙動へフォールバックする。
 * 「読めたが該当予定なし」は readable=true かつ signals が空、と区別する。
 */
data class CalendarDayOverrideState(
    val config: CalendarDayOverrideConfig = CalendarDayOverrideConfig(),
    val signals: Map<LocalDate, CalendarDaySignal> = emptyMap(),
    val readable: Boolean = false,
    val lastRefreshAtMillis: Long = 0L,
    /** 信号が有効な範囲（リモート受信時）。範囲外は信号なし土曜ルールも適用しない。 */
    val rangeStart: LocalDate? = null,
    val rangeEnd: LocalDate? = null,
    /** 他端末の判定結果を使っているか（表示・再発行防止用）。 */
    val fromRemote: Boolean = false,
) {
    /** オーバーレイを実際に適用してよい状態か。 */
    val active: Boolean get() = config.enabled && readable
}

object CalendarDayOverride {

    /** 設定画面で弾くための上限。極端な正規表現による固まりを避ける。 */
    const val MAX_PATTERN_LENGTH = 200

    /** 1予定が触れる日数の上限（異常な長期予定で無限に展開しない）。 */
    const val MAX_EVENT_DAYS = 400

    /**
     * 設定保存時の検証。問題なければ null、あれば理由を返す。
     * UI 側はこれを strings.xml の文言へ対応付けること。
     */
    fun validatePattern(pattern: String): String? {
        if (pattern.isEmpty()) return null
        if (pattern.length > MAX_PATTERN_LENGTH) return "too_long"
        val regex = try {
            Regex(pattern)
        } catch (e: Exception) {
            // PatternSyntaxException 等。保存させず、ユーザーに直させる。
            return "invalid_regex"
        }
        // `休日|`・`.*`・`^` 等、空文字列に一致するパターンは全予定に
        // 一致し全日休日等になりうるため弾く。
        if (regex.containsMatchIn("")) return "matches_empty"
        return null
    }

    /**
     * 実行時コンパイル。不正な正規表現（旧バージョンや同期で入り込んだ値）は
     * クラッシュさせず、その信号だけを無効化する（フェイルセーフ）。
     */
    fun compileOrNull(pattern: String): Regex? {
        if (pattern.isEmpty() || pattern.length > MAX_PATTERN_LENGTH) return null
        val regex = try {
            Regex(pattern)
        } catch (e: Exception) {
            return null
        }
        // 旧バージョン・同期経由の空一致パターンも実行時に無効化する。
        if (regex.containsMatchIn("")) return null
        return regex
    }

    /**
     * 本アプリが端末カレンダーへ書き込んだ予定かどうか。
     * 読み戻すと「授業を書き込む→登校日と判定する」自己判定ループになるため、
     * 信号化の前に必ず除外する。識別方法は既存の書き込み側
     * （CalendarExporter / TaskCalendarSync）と揃える:
     * CUSTOM_APP_PACKAGE / CUSTOM_APP_URI（nittcsc://calendar/...）と、
     * それらが無い旧形式の説明文マーカー。
     */
    fun isAppCreatedEvent(event: CalendarEventSnapshot, ownPackageName: String): Boolean {
        if (!ownPackageName.isEmpty() && event.customAppPackage == ownPackageName) return true
        if (event.customAppUri?.startsWith("nittcsc://calendar/") == true) return true
        val description = event.description?.trimStart().orEmpty()
        return APP_EVENT_DESCRIPTION_PREFIXES.any { description.startsWith(it) }
    }

    private val APP_EVENT_DESCRIPTION_PREFIXES = listOf(
        "[NITTC_SCHEDULER_TIMETABLE_AUTO_SYNC]",
        "NITTC Scheduler\n担当:",
        "NITTC Scheduler\\n担当:",
        "NITTC Scheduler - 課題",
        "NITTC Scheduler - 予定",
    )

    /**
     * 予定が触れる日付の一覧。
     *
     * - 終日予定: CalendarContract は UTC 0時で返すため UTC で日付化する。
     *   終了は排他的（翌日0時）なので、その日は含めない。
     * - 時刻付き予定: 端末タイムゾーンで日付化する。終了がちょうど0時の
     *   場合は終了日を含めない（前日までの予定として扱う）。
     * - 終了 <= 開始の壊れた予定は開始日のみ。
     */
    fun datesTouched(event: CalendarEventSnapshot, zone: ZoneId): List<LocalDate> {
        val effectiveZone = if (event.allDay) ZoneOffset.UTC else zone
        val start = Instant.ofEpochMilli(event.beginMillis)
            .atZone(effectiveZone).toLocalDate()
        if (event.endMillis <= event.beginMillis) return listOf(start)

        val endDateTime = Instant.ofEpochMilli(event.endMillis).atZone(effectiveZone)
        var end = endDateTime.toLocalDate()
        if (endDateTime.toLocalTime() == LocalTime.MIDNIGHT && end.isAfter(start)) {
            end = end.minusDays(1)
        }
        if (end.isBefore(start)) return listOf(start)

        val dates = ArrayList<LocalDate>()
        var cursor = start
        while (!cursor.isAfter(end) && dates.size < MAX_EVENT_DAYS) {
            dates.add(cursor)
            cursor = cursor.plusDays(1)
        }
        return dates
    }

    /**
     * 予定群から日付ごとの信号を作る。
     * 同じ日に登校と休日の両方が一致したら休日を優先する
     * （授業がない日に通知・登校を促す誤りを避ける側に倒す）。
     * 対象は予定名（タイトル）のみ。説明文まで見ると誤判定が増えるため。
     * アプリ由来イベントの除外は呼び出し側（Reader）で行うこと。
     */
    fun signalsByDate(
        events: List<CalendarEventSnapshot>,
        config: CalendarDayOverrideConfig,
        zone: ZoneId,
    ): Map<LocalDate, CalendarDaySignal> {
        if (!config.enabled) return emptyMap()
        val schoolRegex = compileOrNull(config.schoolPattern)
        val holidayRegex = compileOrNull(config.holidayPattern)
        if (schoolRegex == null && holidayRegex == null) return emptyMap()

        val result = HashMap<LocalDate, CalendarDaySignal>()
        for (event in events) {
            val title = event.title
            if (title.isEmpty()) continue
            val signal = when {
                holidayRegex?.containsMatchIn(title) == true -> CalendarDaySignal.HOLIDAY
                schoolRegex?.containsMatchIn(title) == true -> CalendarDaySignal.SCHOOL
                else -> continue
            }
            for (date in datesTouched(event, zone)) {
                val existing = result[date]
                // 休日は登校で上書きしない。登校は休日で上書きする。
                if (existing == CalendarDaySignal.HOLIDAY &&
                    signal == CalendarDaySignal.SCHOOL
                ) {
                    continue
                }
                result[date] = signal
            }
        }
        return result
    }

    /** 信号マップの永続化用エンコード（"epochDay:S,epochDay:H"）。 */
    fun encodeSignals(signals: Map<LocalDate, CalendarDaySignal>): String =
        signals.entries.sortedBy { it.key }.joinToString(",") { (date, signal) ->
            "${date.toEpochDay()}:${if (signal == CalendarDaySignal.SCHOOL) "S" else "H"}"
        }

    /** [encodeSignals] の逆。壊れた要素は読み飛ばす。 */
    fun decodeSignals(encoded: String): Map<LocalDate, CalendarDaySignal> {
        if (encoded.isBlank()) return emptyMap()
        val result = HashMap<LocalDate, CalendarDaySignal>()
        for (part in encoded.split(",")) {
            val pieces = part.split(":")
            if (pieces.size != 2) continue
            val epochDay = pieces[0].toLongOrNull() ?: continue
            val signal = when (pieces[1]) {
                "S" -> CalendarDaySignal.SCHOOL
                "H" -> CalendarDaySignal.HOLIDAY
                else -> continue
            }
            result[LocalDate.ofEpochDay(epochDay)] = signal
        }
        return result
    }

    /**
     * 保存済み [stored]（無ければ null）へカレンダー判定を重ねた実効 DayType。
     *
     * 優先順位（上ほど強い）:
     * 1. 手動設定: 振替（overrideLessonDayOfWeek）・特別ラベル（試験等）・
     *    B日・「本来は授業日の日に手で付けた休日」。`syncDayTypes()` が
     *    自動生成する行（平日/Sat授業=A、日曜・祝日・長期休暇・Sat無効=HOLIDAY）
     *    と区別できるものだけを手動とみなす。
     * 2. 長期休暇（ユーザーが登録した期間）は登校信号でも覆さない。
     * 3. カレンダー信号: 休日→HOLIDAY、登校→A（祝日・土曜の自動休日を覆す）。
     * 4. 信号なしの土曜は、有効かつ読めている間は休み
     *    （Issue #4 の「登校予定がある土曜だけ授業」）。
     * 5. それ以外は保存値どおり。
     *
     * 日曜は時間割（月〜土）自体が無いため、登校信号でも授業日にしない。
     * 機能無効・読み取り不可のときは保存値をそのまま返す（フォールバック）。
     */
    fun resolveDayTypeEntity(
        stored: DayTypeEntity?,
        date: LocalDate,
        state: CalendarDayOverrideState,
        enableSaturdayClasses: Boolean,
        isLongBreak: Boolean,
    ): DayTypeEntity {
        val base = stored ?: DayTypeEntity(
            date = date,
            dayType = if (isAutoHolidayWithoutCalendar(date, enableSaturdayClasses, isLongBreak)) {
                DayType.HOLIDAY
            } else {
                DayType.A
            },
        )
        if (!state.active) return base
        if (state.rangeStart != null && date.isBefore(state.rangeStart)) return base
        if (state.rangeEnd != null && date.isAfter(state.rangeEnd)) return base
        if (date.dayOfWeek == DayOfWeek.SUNDAY) return base

        // 手動設定は自動判定で上書きしない。
        if (base.overrideLessonDayOfWeek != null ||
            base.holidaySpecialLabel != null ||
            base.dayType == DayType.B
        ) {
            return base
        }
        if (isLongBreak) return base
        val autoHoliday = isAutoHolidayWithoutCalendar(date, enableSaturdayClasses, isLongBreak)
        if (base.dayType == DayType.HOLIDAY && !autoHoliday) {
            // 本来は授業日の日に付いている休日は手動設定とみなす。
            return base
        }

        return when (state.signals[date]) {
            CalendarDaySignal.HOLIDAY ->
                base.copy(dayType = DayType.HOLIDAY, overrideLessonDayType = null)
            CalendarDaySignal.SCHOOL ->
                if (base.dayType == DayType.HOLIDAY) base.copy(dayType = DayType.A) else base
            null ->
                if (date.dayOfWeek == DayOfWeek.SATURDAY && base.dayType != DayType.HOLIDAY) {
                    base.copy(dayType = DayType.HOLIDAY, overrideLessonDayType = null)
                } else {
                    base
                }
        }
    }

    /**
     * DayType 一覧へオーバーレイを適用する。期間内に保存行が無い日は
     * 既定行を補ってから判定する（信号のある土曜・祝日を取りこぼさない）。
     * 無効・読み取り不可のときは入力をそのまま返す。
     */
    fun applyCalendarDayOverride(
        dayTypes: Collection<DayTypeEntity>,
        state: CalendarDayOverrideState,
        enableSaturdayClasses: Boolean,
        longBreakRanges: List<ClosedRange<LocalDate>>,
        termStart: LocalDate?,
        termEnd: LocalDate?,
    ): List<DayTypeEntity> {
        if (!state.active) return dayTypes.toList()
        val byDate = dayTypes.associateBy { it.date }.toMutableMap()
        if (termStart != null && termEnd != null && !termEnd.isBefore(termStart)) {
            var date: LocalDate = termStart
            while (!date.isAfter(termEnd)) {
                if (date !in byDate) {
                    val autoHoliday = isAutoHolidayWithoutCalendar(
                        date,
                        enableSaturdayClasses,
                        longBreakRanges.any { date in it },
                    )
                    byDate[date] = DayTypeEntity(
                        date = date,
                        dayType = if (autoHoliday) DayType.HOLIDAY else DayType.A,
                    )
                }
                date = date.plusDays(1)
            }
        }
        return byDate.values
            .map { stored ->
                resolveDayTypeEntity(
                    stored = stored,
                    date = stored.date,
                    state = state,
                    enableSaturdayClasses = enableSaturdayClasses,
                    isLongBreak = longBreakRanges.any { stored.date in it },
                )
            }
            .sortedBy { it.date }
    }

    private fun isAutoHolidayWithoutCalendar(
        date: LocalDate,
        enableSaturdayClasses: Boolean,
        isLongBreak: Boolean,
    ): Boolean =
        date.dayOfWeek == DayOfWeek.SUNDAY ||
            (date.dayOfWeek == DayOfWeek.SATURDAY && !enableSaturdayClasses) ||
            isLongBreak ||
            JapaneseHolidayCalculator.isHoliday(date)

    /**
     * 「授業日か」の純粋判定（オーバーレイ適用前の概念整理・テスト用）。
     * 実コードの接続点は [resolveDayTypeEntity] / [applyCalendarDayOverride]。
     *
     * @param calendarReadable 機能有効 かつ READ_CALENDAR 許可 かつ
     *   直近の読み取りが成功していること。false のとき信号は無視する。
     */
    fun isSchoolDay(
        date: LocalDate,
        isNationalHoliday: Boolean,
        manualIsSchoolDay: Boolean?,
        calendarSignal: CalendarDaySignal?,
        calendarReadable: Boolean,
        saturdaySchoolByDefault: Boolean = true,
    ): Boolean {
        if (manualIsSchoolDay != null) return manualIsSchoolDay
        if (date.dayOfWeek == DayOfWeek.SUNDAY) return false
        if (calendarReadable) {
            when (calendarSignal) {
                CalendarDaySignal.HOLIDAY -> return false
                CalendarDaySignal.SCHOOL -> return true
                null -> Unit
            }
        }
        if (isNationalHoliday) return false
        return when (date.dayOfWeek) {
            DayOfWeek.SATURDAY ->
                if (calendarReadable) false else saturdaySchoolByDefault
            else -> true
        }
    }
}
