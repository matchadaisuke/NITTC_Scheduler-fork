package jp.linkserver.nittcsc.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarDayOverrideConfig
import jp.linkserver.nittcsc.logic.CalendarDayOverrideState
import jp.linkserver.nittcsc.logic.CalendarAutomationPayload
import jp.linkserver.nittcsc.logic.CalendarAutomationSync
import jp.linkserver.nittcsc.logic.CalendarDaySignal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate

/**
 * Issue #4 の設定と信号キャッシュの端末ローカル保存。
 *
 * 設定そのものは端末間同期に入れない: READ_CALENDAR 権限と「端末へ同期されて
 * いる Google カレンダー」は端末ごとに違うため、他端末へ設定だけ移っても
 * 読めずに土曜判定が反転する事故になる（NearbySyncPreferences と同じ境界）。
 * 一方、判定結果は calendarAutomation データセットで同期し、自端末で
 * 読めていない場合のみリモート信号をオーバーレイに使う（自端末優先）。
 *
 * 通知 Worker / ウィジェットは別タイミングで起動するため、プロセス開始時に
 * [load] で読み込み、[snapshot] は権限の現在値でも readable を落とす
 * （権限を取り消された後に古い信号で判定しないフォールバック）。
 */
object CalendarDayOverrideStore {
    private const val PREFERENCES = "calendar_day_override"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SCHOOL_PATTERN = "school_pattern"
    private const val KEY_HOLIDAY_PATTERN = "holiday_pattern"
    private const val KEY_SIGNALS = "signals"
    private const val KEY_READABLE = "readable"
    private const val KEY_LAST_REFRESH_AT = "last_refresh_at"

    private val _state = MutableStateFlow(CalendarDayOverrideState())
    val stateFlow: StateFlow<CalendarDayOverrideState> = _state.asStateFlow()

    /** 自端末の読み取り状態（発行・設定表示用。リモート合成前）。 */
    @Volatile
    private var localState = CalendarDayOverrideState()

    @Volatile
    private var remotePayload: CalendarAutomationPayload? = null

    /** 他端末の判定結果を受け取る。発行はしない（再発行ピンポン防止）。 */
    @Synchronized
    fun setRemotePayload(payload: CalendarAutomationPayload?) {
        remotePayload = payload
        publishEffective(localState)
    }

    /** 自端末の生状態。発行フックはこちらを読むこと（合成済みを読むと再発行になる）。 */
    fun localCurrent(): CalendarDayOverrideState = localState

    private fun publishEffective(local: CalendarDayOverrideState) {
        localState = local
        _state.value = CalendarAutomationSync.effectiveDayState(
            local, remotePayload, System.currentTimeMillis()
        )
    }

    @Volatile
    private var loaded = false

    fun hasReadPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    /** SharedPreferences から読み直して [stateFlow] へ反映する。 */
    @Synchronized
    fun load(context: Context): CalendarDayOverrideState {
        val prefs = preferences(context)
        val defaults = CalendarDayOverrideConfig()
        val state = CalendarDayOverrideState(
            config = CalendarDayOverrideConfig(
                enabled = prefs.getBoolean(KEY_ENABLED, defaults.enabled),
                schoolPattern = prefs.getString(KEY_SCHOOL_PATTERN, defaults.schoolPattern)
                    ?: defaults.schoolPattern,
                holidayPattern = prefs.getString(KEY_HOLIDAY_PATTERN, defaults.holidayPattern)
                    ?: defaults.holidayPattern,
            ),
            signals = CalendarDayOverride.decodeSignals(prefs.getString(KEY_SIGNALS, "").orEmpty()),
            readable = prefs.getBoolean(KEY_READABLE, false),
            lastRefreshAtMillis = prefs.getLong(KEY_LAST_REFRESH_AT, 0L),
        )
        loaded = true
        publishEffective(state)
        return state
    }

    /**
     * 現在のスナップショット。未ロードなら読み込み、権限が無ければ
     * readable を落として返す（キャッシュ自体は消さない）。
     */
    fun snapshot(context: Context): CalendarDayOverrideState {
        if (!loaded) load(context)
        val local = if (localState.config.enabled && localState.readable &&
            !hasReadPermission(context)
        ) {
            localState.copy(readable = false)
        } else {
            localState
        }
        return CalendarAutomationSync.effectiveDayState(
            local, remotePayload, System.currentTimeMillis()
        )
    }

    /** Context を持たない Repository 経路用。Application 起動時に [load] 済みの前提。 */
    fun current(): CalendarDayOverrideState {
        // リモート信号の鮮度切れを読み取り時に反映する。
        val effective = CalendarAutomationSync.effectiveDayState(
            localState, remotePayload, System.currentTimeMillis()
        )
        if (effective != _state.value) _state.value = effective
        return effective
    }

    /**
     * 設定を保存する。パターンや有効状態が変わったら古い信号は破棄し、
     * 再読み取りが終わるまで readable=false（従来挙動）にする。
     */
    @Synchronized
    fun saveConfig(context: Context, config: CalendarDayOverrideConfig): CalendarDayOverrideState {
        if (!loaded) load(context)
        val previous = localState
        val changed = previous.config != config
        val next = if (changed) {
            CalendarDayOverrideState(
                config = config,
                signals = emptyMap(),
                readable = false,
                lastRefreshAtMillis = previous.lastRefreshAtMillis,
            )
        } else {
            previous
        }
        preferences(context).edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_SCHOOL_PATTERN, config.schoolPattern)
            .putString(KEY_HOLIDAY_PATTERN, config.holidayPattern)
            .apply {
                if (changed) {
                    putString(KEY_SIGNALS, "")
                    putBoolean(KEY_READABLE, false)
                }
            }
            .apply()
        loaded = true
        publishEffective(next)
        return next
    }

    /**
     * 読み取り結果を保存する。signals が null の場合は読み取り失敗として
     * readable=false にし、信号キャッシュは保持する（表示用）。
     * 戻り値は「判定に影響する変化があったか」（通知・ウィジェット再登録の要否）。
     */
    @Synchronized
    fun saveRefreshResult(
        context: Context,
        signals: Map<LocalDate, CalendarDaySignal>?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!loaded) load(context)
        val previous = localState
        val next = previous.copy(
            signals = signals ?: previous.signals,
            readable = signals != null,
            lastRefreshAtMillis = nowMillis,
        )
        preferences(context).edit()
            .putString(KEY_SIGNALS, CalendarDayOverride.encodeSignals(next.signals))
            .putBoolean(KEY_READABLE, next.readable)
            .putLong(KEY_LAST_REFRESH_AT, nowMillis)
            .apply()
        loaded = true
        publishEffective(next)
        return previous.config != next.config ||
            previous.signals != next.signals ||
            previous.readable != next.readable
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
