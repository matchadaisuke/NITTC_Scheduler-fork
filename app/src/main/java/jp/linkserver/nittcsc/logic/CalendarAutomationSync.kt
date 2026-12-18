package jp.linkserver.nittcsc.logic

import java.time.LocalDate

/**
 * カレンダー読み取り端末の判定結果（Issue #4 AB表信号 + Issue #8 時程判定）を
 * もう片方の端末へ同期するための純粋モデル。
 *
 * 判定結果は `day_types` / settings へ書き込まず、専用データセット
 * `calendarAutomation` として運び、受信側は端末ローカルに保持して
 * オーバーレイ適用する（手動設定の保護と再発行ピンポンの防止のため）。
 */

/** 時程判定の種類。NO_MATCH / AMBIGUOUS も「解除」判断のため明示的に運ぶ。 */
enum class CalendarScheduleDecisionKind {
    MATCHED,
    DEFAULT,
    NO_MATCH,
    AMBIGUOUS,
}

/**
 * 発行端末がカレンダーを読んで得た判定結果一式。
 * [dayReadable] が false のとき [daySignals] は無効（読めていない）。
 * [scheduleDate] が null のとき時程判定は含まれていない。
 */
data class CalendarAutomationPayload(
    val sourceDeviceId: String = "",
    val generatedAtMillis: Long = 0L,
    val dayReadable: Boolean = false,
    val daySignals: Map<LocalDate, CalendarDaySignal> = emptyMap(),
    val dayRangeStart: LocalDate? = null,
    val dayRangeEnd: LocalDate? = null,
    val scheduleDate: LocalDate? = null,
    val scheduleKind: CalendarScheduleDecisionKind? = null,
    val schedulePresetId: String? = null,
    /** AB表判定を発行済みか。false→true かつ dayReadable=false は無効化トゥームストーン。 */
    val dayDecisionIssued: Boolean = dayReadable,
    /** 時程判定を発行済みか。発行後に scheduleDate=null はオプトアウトのトゥームストーン。 */
    val scheduleDecisionIssued: Boolean = scheduleDate != null,
) {
    /** 何かしら発行内容があるか（空ペイロードは同期で負けるべき）。 */
    val hasContent: Boolean
        get() = generatedAtMillis > 0L &&
            (dayReadable || dayDecisionIssued || scheduleDate != null || scheduleDecisionIssued)

    /** 生成時刻を除いた内容比較用キー（変化検知・再発行防止）。 */
    fun contentKey(): String = buildString {
        append(dayReadable).append('|')
        append(dayRangeStart).append('|').append(dayRangeEnd).append('|')
        append(CalendarDayOverride.encodeSignals(daySignals)).append('|')
        append(scheduleDate).append('|').append(scheduleKind).append('|')
        append(schedulePresetId).append('|')
        append(dayDecisionIssued).append('|').append(scheduleDecisionIssued)
    }
}

object CalendarAutomationSync {
    /** 受信した判定を有効とみなす期間。発行側は6時間周期で確認する。 */
    const val FRESHNESS_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

    /** 内容不変でもこの間隔を過ぎたら鮮度維持のため再発行する。 */
    const val REISSUE_INTERVAL_MILLIS: Long = 24L * 60 * 60 * 1000

    /** 未来方向の時計ずれ許容（既存メタ時刻クランプと同値）。 */
    const val MAX_FUTURE_DRIFT_MILLIS: Long = 5L * 60 * 1000

    fun isFresh(payload: CalendarAutomationPayload, nowMillis: Long): Boolean =
        payload.hasContent &&
            payload.generatedAtMillis <= nowMillis + MAX_FUTURE_DRIFT_MILLIS &&
            nowMillis - payload.generatedAtMillis <= FRESHNESS_TTL_MILLIS

    /**
     * 受信ペイロードを受け入れるか。
     * - 自端末が発行したものは受け取らない（再発行・自己上書き防止）
     * - 保持中のリモートより古いものは捨てる（単調性）
     * - 期限切れ・空は受け取らない
     */
    fun shouldAcceptRemote(
        incoming: CalendarAutomationPayload,
        currentRemote: CalendarAutomationPayload?,
        ownDeviceId: String,
        nowMillis: Long,
    ): Boolean {
        if (!incoming.hasContent) return false
        if (ownDeviceId.isNotEmpty() && incoming.sourceDeviceId == ownDeviceId) return false
        if (!isFresh(incoming, nowMillis)) return false
        if (currentRemote != null &&
            (incoming.generatedAtMillis < currentRemote.generatedAtMillis ||
                (incoming.generatedAtMillis == currentRemote.generatedAtMillis &&
                    incoming.contentKey() != currentRemote.contentKey()))
        ) {
            return false
        }
        return true
    }

    /**
     * AB表オーバーレイの実効状態。自端末で読めている場合は自端末を優先し、
     * 読めていない場合のみ鮮度内のリモート信号を使う。
     * リモート採用時は config.enabled を true にして [CalendarDayOverrideState.active]
     * を成立させる（パターンはコピーしない。信号は計算済みのため）。
     */
    fun effectiveDayState(
        local: CalendarDayOverrideState,
        remote: CalendarAutomationPayload?,
        nowMillis: Long,
    ): CalendarDayOverrideState {
        if (local.active) return local
        if (remote == null || !remote.dayReadable || !isFresh(remote, nowMillis)) return local
        return CalendarDayOverrideState(
            config = local.config.copy(enabled = true),
            signals = remote.daySignals,
            readable = true,
            lastRefreshAtMillis = remote.generatedAtMillis,
            rangeStart = remote.dayRangeStart,
            rangeEnd = remote.dayRangeEnd,
            fromRemote = true,
        )
    }

    /**
     * 受信した時程判定を今日適用してよいか。
     * 自端末でカレンダーを読んで判定できる場合は自端末を優先するため、
     * [localScheduleReadable] が true ならリモートは使わない。
     */
    fun remoteScheduleDecisionFor(
        remote: CalendarAutomationPayload?,
        today: LocalDate,
        localScheduleReadable: Boolean,
        nowMillis: Long,
    ): CalendarAutomationPayload? {
        if (localScheduleReadable) return null
        if (remote == null || !isFresh(remote, nowMillis)) return null
        // オプトアウトのトゥームストーンは、受信側で当日適用分を解除するために返す。
        if (remote.scheduleDecisionIssued && remote.scheduleDate == null) return remote
        if (remote.scheduleDate != today || remote.scheduleKind == null) return null
        return remote
    }
}
