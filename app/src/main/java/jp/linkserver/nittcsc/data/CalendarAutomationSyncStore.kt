package jp.linkserver.nittcsc.data

import android.content.Context
import jp.linkserver.nittcsc.logic.CalendarAutomationPayload
import jp.linkserver.nittcsc.logic.CalendarAutomationSync
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarDaySignal
import jp.linkserver.nittcsc.logic.CalendarScheduleDecisionKind
import org.json.JSONObject
import java.time.LocalDate

/**
 * カレンダー判定結果（AB表信号 + 時程判定）の発行・受信スロット。
 *
 * - [localIssued]: この端末がカレンダーを読んで発行する判定。同期ペイロードの
 *   `calendarAutomation` データセットとして運ばれる。
 * - [remoteReceived]: 他端末から受け取った判定。端末ローカルに保持し、
 *   自端末で読めていない場合のみオーバーレイ適用する。再発行はしない。
 *
 * Room には入れない（day_types / settings への書き込みを避けるため）。
 * プロセス開始時に [load] し、export 経路は in-memory の [localIssued] を読む。
 */
object CalendarAutomationSyncStore {
    private const val PREFERENCES = "calendar_automation_sync"
    private const val KEY_LOCAL_ISSUED = "local_issued"
    private const val KEY_REMOTE_RECEIVED = "remote_received"

    @Volatile
    private var localIssued: CalendarAutomationPayload? = null

    @Volatile
    private var remoteReceived: CalendarAutomationPayload? = null

    @Volatile
    private var loaded = false

    @Synchronized
    fun load(context: Context) {
        val prefs = preferences(context)
        localIssued = decode(prefs.getString(KEY_LOCAL_ISSUED, null))
        remoteReceived = decode(prefs.getString(KEY_REMOTE_RECEIVED, null))
        loaded = true
        // AB表オーバーレイ側へもリモート信号を反映する。
        CalendarDayOverrideStore.setRemotePayload(remoteReceived)
    }

    fun localIssued(context: Context? = null): CalendarAutomationPayload? {
        if (!loaded && context != null) load(context)
        return localIssued
    }

    fun remoteReceived(context: Context? = null): CalendarAutomationPayload? {
        if (!loaded && context != null) load(context)
        return remoteReceived
    }

    /**
     * AB表信号の発行内容を更新する。signals が null は読み取り失敗・無効化で、
     * dayReadable=false のトゥームストーンとして発行する（受信側の古い信号を消す）。
     * 戻り値は「同期で送るべき変化があったか」。
     */
    @Synchronized
    fun saveLocalDaySignals(
        context: Context,
        signals: Map<LocalDate, CalendarDaySignal>?,
        rangeStart: LocalDate?,
        rangeEnd: LocalDate?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!loaded) load(context)
        val previous = localIssued ?: CalendarAutomationPayload()
        // 一度も読めていない／既に無効化を発行済みの端末は、無効・失敗を再発行しない。
        if (signals == null && !previous.dayReadable) {
            return false
        }
        val next = previous.copy(
            generatedAtMillis = nowMillis,
            dayReadable = signals != null,
            daySignals = signals ?: emptyMap(),
            dayRangeStart = if (signals != null) rangeStart else null,
            dayRangeEnd = if (signals != null) rangeEnd else null,
            dayDecisionIssued = true,
        )
        return storeLocalIssued(context, previous, next, nowMillis)
    }

    /**
     * 時程判定の発行内容を更新する。カレンダーを読めた場合のみ呼ぶこと
     * （読み取り失敗時は発行せず、受信側は前回判定の鮮度切れで戻る）。
     */
    @Synchronized
    fun saveLocalScheduleDecision(
        context: Context,
        date: LocalDate,
        kind: CalendarScheduleDecisionKind,
        presetId: String?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!loaded) load(context)
        val previous = localIssued ?: CalendarAutomationPayload()
        val next = previous.copy(
            generatedAtMillis = nowMillis,
            scheduleDate = date,
            scheduleKind = kind,
            schedulePresetId = presetId,
            scheduleDecisionIssued = true,
        )
        return storeLocalIssued(context, previous, next, nowMillis)
    }

    /** 時程自動切替をオプトアウトしたことを発行し、受信側の当日適用分を解除させる。 */
    @Synchronized
    fun saveLocalScheduleTombstone(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!loaded) load(context)
        val previous = localIssued ?: CalendarAutomationPayload()
        if (previous.scheduleDate == null) return false
        val next = previous.copy(
            generatedAtMillis = nowMillis,
            scheduleDate = null,
            scheduleKind = null,
            schedulePresetId = null,
            scheduleDecisionIssued = true,
        )
        return storeLocalIssued(context, previous, next, nowMillis)
    }

    private fun storeLocalIssued(
        context: Context,
        previous: CalendarAutomationPayload,
        next: CalendarAutomationPayload,
        nowMillis: Long,
    ): Boolean {
        val contentChanged = previous.contentKey() != next.contentKey()
        val heartbeatDue =
            nowMillis - previous.generatedAtMillis >= CalendarAutomationSync.REISSUE_INTERVAL_MILLIS
        if (!contentChanged && !heartbeatDue && previous.hasContent) {
            // 内容不変なら generatedAt も進めない（同一内容の再送防止）。
            return false
        }
        localIssued = next
        preferences(context).edit().putString(KEY_LOCAL_ISSUED, encode(next).toString()).apply()
        return true
    }

    /**
     * 他端末の判定を受け取る。単調性・鮮度・自己発行チェックを通った場合のみ保存し、
     * AB表オーバーレイへ反映する。戻り値は実効判定が変わったか。
     */
    @Synchronized
    fun saveRemoteReceived(
        context: Context,
        incoming: CalendarAutomationPayload,
        ownDeviceId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!loaded) load(context)
        if (!CalendarAutomationSync.shouldAcceptRemote(
                incoming, remoteReceived, ownDeviceId, nowMillis
            )
        ) {
            return false
        }
        val changed = remoteReceived?.contentKey() != incoming.contentKey()
        remoteReceived = incoming
        preferences(context).edit()
            .putString(KEY_REMOTE_RECEIVED, encode(incoming).toString())
            .apply()
        CalendarDayOverrideStore.setRemotePayload(incoming)
        return changed
    }

    fun encode(payload: CalendarAutomationPayload): JSONObject = JSONObject().also { obj ->
        obj.put("sourceDeviceId", payload.sourceDeviceId)
        obj.put("generatedAt", payload.generatedAtMillis)
        obj.put("dayReadable", payload.dayReadable)
        obj.put("daySignals", CalendarDayOverride.encodeSignals(payload.daySignals))
        payload.dayRangeStart?.let { obj.put("dayRangeStart", it.toString()) }
        payload.dayRangeEnd?.let { obj.put("dayRangeEnd", it.toString()) }
        payload.scheduleDate?.let { obj.put("scheduleDate", it.toString()) }
        payload.scheduleKind?.let { obj.put("scheduleKind", it.name) }
        payload.schedulePresetId?.let { obj.put("schedulePresetId", it) }
        obj.put("dayDecisionIssued", payload.dayDecisionIssued)
        obj.put("scheduleDecisionIssued", payload.scheduleDecisionIssued)
    }

    /** 不正・欠損値は安全側（空ペイロード）に倒す。 */
    fun decode(json: String?): CalendarAutomationPayload? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        return decode(obj)
    }

    fun decode(obj: JSONObject): CalendarAutomationPayload {
        fun date(key: String): LocalDate? =
            runCatching { LocalDate.parse(obj.optString(key)) }.getOrNull()
        return CalendarAutomationPayload(
            sourceDeviceId = obj.optString("sourceDeviceId", ""),
            generatedAtMillis = obj.optLong("generatedAt", 0L).coerceAtLeast(0L),
            dayReadable = obj.optBoolean("dayReadable", false),
            daySignals = CalendarDayOverride.decodeSignals(obj.optString("daySignals", ""))
                .entries.take(MAX_SIGNALS).associate { it.key to it.value },
            dayRangeStart = date("dayRangeStart"),
            dayRangeEnd = date("dayRangeEnd"),
            scheduleDate = date("scheduleDate"),
            scheduleKind = runCatching {
                CalendarScheduleDecisionKind.valueOf(obj.optString("scheduleKind"))
            }.getOrNull(),
            schedulePresetId = obj.optString("schedulePresetId", "").takeIf { it.isNotBlank() },
            dayDecisionIssued = if (obj.has("dayDecisionIssued")) {
                obj.optBoolean("dayDecisionIssued", false)
            } else {
                obj.optBoolean("dayReadable", false)
            },
            scheduleDecisionIssued = if (obj.has("scheduleDecisionIssued")) {
                obj.optBoolean("scheduleDecisionIssued", false)
            } else {
                date("scheduleDate") != null
            },
        )
    }

    private const val MAX_SIGNALS = 800

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
