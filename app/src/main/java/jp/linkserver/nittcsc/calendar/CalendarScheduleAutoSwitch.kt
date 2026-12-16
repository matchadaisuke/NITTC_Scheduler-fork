package jp.linkserver.nittcsc.calendar

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import jp.linkserver.nittcsc.data.AppDatabase
import jp.linkserver.nittcsc.data.SchedulePreset
import jp.linkserver.nittcsc.data.SchedulerRepository
import jp.linkserver.nittcsc.data.SettingsEntity
import jp.linkserver.nittcsc.data.UiDesignPreferences
import jp.linkserver.nittcsc.data.schedulePresets
import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.SchedulePresetCalendarRule
import jp.linkserver.nittcsc.logic.SchedulePresetDecision
import jp.linkserver.nittcsc.logic.decideSchedulePreset
import jp.linkserver.nittcsc.logic.isSchedulePresetAutoSwitchOptedIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Issue #8: 当日の端末カレンダー予定から時程プリセットを自動で切り替える。
 *
 * 安全側フォールバック:
 * - 未オプトイン（判定文字列も既定も未設定）→ カレンダーを読まない
 * - READ_CALENDAR 未許可 / カレンダー読み取り失敗 → 当日適用済みなら維持し、
 *   翌日以降は自動適用前の時程へ戻す
 * - 複数プリセットに一致（曖昧）/ 一致なし・既定なし → 自動適用前の時程へ戻す
 *   （既定プリセット未設定でもイレギュラー時程が恒久化しない）
 * - 同じ日・同じ判定結果は一度だけ適用する（適用後の手動切替を上書きしない。
 *   カレンダーが編集されて判定結果が変われば再適用する）
 *
 * 同期伝播の緩和（残課題あり）:
 * 適用先は全体設定（同期対象）のため、自動適用前の時程スナップショットと
 * 適用記録を端末ローカル（SharedPreferences、同期対象外）に保持し、
 * 判定が外れたら必ず元の時程へ戻す。MainActivity 側では自動切替が
 * 実際に変更した復帰時に即時同期を抑止する。ただし DB 変更監視
 * （CloudFileSyncManager の InvalidationTracker）経由の dirty 化までは
 * ここでは止められないため、完全な端末ローカル化（日単位オーバーレイ化
 * または同期側の抑止API）が本筋の残課題。
 *
 * 呼び出し側は通知・ウィジェットの再登録前に呼ぶこと（再登録が新しい時程を拾う）。
 */
object CalendarScheduleAutoSwitch {
    private const val TAG = "CalendarScheduleAuto"
    private const val PREFS = "calendar_schedule_auto_switch"
    private const val KEY_DATE = "last_applied_date"
    private const val KEY_PRESET = "last_applied_preset"
    private const val KEY_SNAPSHOT = "base_snapshot"

    // 復帰時・Worker・レシーバの同時実行で適用／復元が競合しないよう直列化する。
    private val mutex = Mutex()

    /** 実際に時程を変更したら true。ContentResolver クエリを含むため IO で実行する。 */
    suspend fun checkToday(context: Context, today: LocalDate = LocalDate.now()): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching { checkTodayLocked(context.applicationContext, today) }
                    .onFailure {
                        Log.w(TAG, "Calendar schedule auto-switch failed, keeping current", it)
                    }
                    .getOrDefault(false)
            }
        }

    private suspend fun checkTodayLocked(appContext: Context, today: LocalDate): Boolean {
        val database = AppDatabase.getInstance(appContext)
        val settings = database.schedulerDao().getSettings() ?: return false
        val presets = settings.schedulePresets()
        val rules = presets.map {
            SchedulePresetCalendarRule(it.id, it.name, it.calendarPattern, it.isCalendarDefault)
        }
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val repository = SchedulerRepository(database, UiDesignPreferences(appContext))

        // オプトイン判定はカレンダー読み取りより前。未オプトインなら読まない。
        // 以前オプトインして適用した時程が残っていれば元へ戻す。
        if (presets.isEmpty() || !isSchedulePresetAutoSwitchOptedIn(rules)) {
            return restoreBase(prefs, repository, settings, presets, today, force = true)
        }

        val events = CalendarDayEventReader.eventsOn(appContext, today)
            // 読めない日は当日適用分を維持し、翌日以降に元へ戻す
            // （権限取消・プロバイダ不調でイレギュラー時程を固定しない）。
            ?: return restoreBase(prefs, repository, settings, presets, today, force = false)

        val decision = decideSchedulePreset(rules, events)
        val targetId = when (decision) {
            is SchedulePresetDecision.Matched -> decision.presetId
            is SchedulePresetDecision.Default -> decision.presetId
            is SchedulePresetDecision.Ambiguous -> {
                Log.i(TAG, "Ambiguous calendar schedule match, restoring base: ${decision.presetIds}")
                return restoreBase(prefs, repository, settings, presets, today, force = true)
            }
            SchedulePresetDecision.NoMatch ->
                return restoreBase(prefs, repository, settings, presets, today, force = true)
        }
        if (prefs.getString(KEY_DATE, null) == today.toString() &&
            prefs.getString(KEY_PRESET, null) == targetId
        ) {
            // 本日すでに同じ判定を適用済み。ユーザーの手動切替を尊重する。
            return false
        }

        // 自動適用前の時程を端末ローカルへ退避する。すでに退避済みで、
        // 現在値が「適用したプリセット」でも「退避値」でもない場合は
        // 手動変更が挟まったとみなし、現在値を新しい基準にする。
        val snapshot = loadSnapshot(prefs)
        val appliedPreset = presets.firstOrNull { it.id == prefs.getString(KEY_PRESET, null) }
        val current = SchedulePreset.fromSettings(settings, SNAPSHOT_ID, "")
        if (snapshot == null ||
            (appliedPreset != null && !fieldsEqual(current, appliedPreset) &&
                !fieldsEqual(current, snapshot))
        ) {
            saveSnapshot(prefs, current)
        }

        val changed = repository.applySchedulePreset(targetId)
        prefs.edit()
            .putString(KEY_DATE, today.toString())
            .putString(KEY_PRESET, targetId)
            .commit()
        if (decision is SchedulePresetDecision.Default) {
            // 通常時程へ戻ったので退避は不要。
            prefs.edit().remove(KEY_SNAPSHOT).commit()
        }
        if (changed) Log.i(TAG, "Applied schedule preset $targetId for $today ($decision)")
        return changed
    }

    /**
     * 自動適用前の時程（端末ローカル退避）へ戻す。
     * [force] が false のときは当日適用分を維持する（読み取り失敗時）。
     * 適用後に手動変更されていた場合は上書きせず、退避だけ破棄する。
     */
    private suspend fun restoreBase(
        prefs: SharedPreferences,
        repository: SchedulerRepository,
        settings: SettingsEntity,
        presets: List<SchedulePreset>,
        today: LocalDate,
        force: Boolean
    ): Boolean {
        val snapshot = loadSnapshot(prefs) ?: return false
        if (!force && prefs.getString(KEY_DATE, null) == today.toString()) return false
        val current = SchedulePreset.fromSettings(settings, SNAPSHOT_ID, "")
        val appliedPreset = presets.firstOrNull { it.id == prefs.getString(KEY_PRESET, null) }
        val manuallyChanged = appliedPreset != null &&
            !fieldsEqual(current, appliedPreset) && !fieldsEqual(current, snapshot)
        prefs.edit().remove(KEY_SNAPSHOT).remove(KEY_DATE).remove(KEY_PRESET).commit()
        if (manuallyChanged) return false
        val changed = repository.applyScheduleFields(snapshot)
        if (changed) Log.i(TAG, "Restored pre-auto-switch schedule for $today")
        return changed
    }

    private const val SNAPSHOT_ID = "__calendar_auto_base__"

    private fun fieldsEqual(a: SchedulePreset, b: SchedulePreset): Boolean =
        a.periodsPerDay == b.periodsPerDay &&
            a.periodDurationMin == b.periodDurationMin &&
            a.breakBetweenPeriodsMin == b.breakBetweenPeriodsMin &&
            a.lunchBreakMin == b.lunchBreakMin &&
            a.lunchAfterPeriod.coerceIn(0, a.periodsPerDay) ==
            b.lunchAfterPeriod.coerceIn(0, b.periodsPerDay) &&
            a.firstPeriodStartHour == b.firstPeriodStartHour &&
            a.firstPeriodStartMinute == b.firstPeriodStartMinute &&
            a.periodLabelStyle == b.periodLabelStyle &&
            a.arrivalHour == b.arrivalHour &&
            a.arrivalMinute == b.arrivalMinute &&
            a.departureHour == b.departureHour &&
            a.departureMinute == b.departureMinute

    // スナップショットは端末ローカル保存（同期対象外）。
    // 形式: periods,duration,break,lunch,lunchAfter,startH,startM,style,arrH,arrM,depH,depM
    private fun saveSnapshot(prefs: SharedPreferences, preset: SchedulePreset) {
        val encoded = listOf(
            preset.periodsPerDay, preset.periodDurationMin, preset.breakBetweenPeriodsMin,
            preset.lunchBreakMin, preset.lunchAfterPeriod,
            preset.firstPeriodStartHour, preset.firstPeriodStartMinute,
            preset.periodLabelStyle.name,
            preset.arrivalHour, preset.arrivalMinute,
            preset.departureHour, preset.departureMinute
        ).joinToString(",")
        prefs.edit().putString(KEY_SNAPSHOT, encoded).commit()
    }

    private fun loadSnapshot(prefs: SharedPreferences): SchedulePreset? {
        val parts = prefs.getString(KEY_SNAPSHOT, null)?.split(",") ?: return null
        if (parts.size != 12) return null
        return runCatching {
            SchedulePreset(
                id = SNAPSHOT_ID,
                name = "",
                periodsPerDay = parts[0].toInt(),
                periodDurationMin = parts[1].toInt(),
                breakBetweenPeriodsMin = parts[2].toInt(),
                lunchBreakMin = parts[3].toInt(),
                lunchAfterPeriod = parts[4].toInt(),
                firstPeriodStartHour = parts[5].toInt(),
                firstPeriodStartMinute = parts[6].toInt(),
                periodLabelStyle = PeriodLabelStyle.valueOf(parts[7]),
                arrivalHour = parts[8].toInt(),
                arrivalMinute = parts[9].toInt(),
                departureHour = parts[10].toInt(),
                departureMinute = parts[11].toInt()
            )
        }.getOrNull()
    }
}
