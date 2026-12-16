package jp.linkserver.nittcsc.logic

import java.time.LocalDateTime

data class LessonReminderTiming(
    val standardAt: LocalDateTime,
    val liveAt: LocalDateTime?,
    val liveEndsAt: LocalDateTime? = null,
    val liveDurationSeconds: Int = 0
)

/** 通常通知はOS・UIモード・promoted権限の状態に影響されない。 */
fun lessonReminderTiming(
    startsAt: LocalDateTime,
    minutesBefore: Int,
    liveUpdatesEnabled: Boolean,
    liveUpdatesSupported: Boolean,
    liveEarlyMinutes: Int
): LessonReminderTiming {
    val minutes = minutesBefore.coerceIn(0, 360)
    val standard = startsAt.minusMinutes(minutes.toLong())
    val end = if (liveUpdatesEnabled && liveUpdatesSupported && minutes > 0)
        startsAt.minusMinutes(liveEarlyMinutes.coerceIn(0, 5).toLong()) else null
    return LessonReminderTiming(standard, end?.minusMinutes(minutes.toLong()), end,
        if (end != null) minutes * 60 else 0)
}

/**
 * 再登録時点で既に過ぎた通知時刻を、即時実行のWorkerで「追い付き配信」しないための判定。
 * アプリ起動・復帰・同期のたびに再登録が走るため、過去時刻を許すと授業開始時刻ちょうど
 * （表示上「あと0分」）に通知が来てしまう。追加通知・登校前通知の既存方針に合わせ、
 * 指定時刻を過ぎたものは登録しない。ただし再登録が指定時刻直後（猶予内）に走った場合は、
 * 発火済みAlarmの配信を掃除で取り消さないよう登録を残す。実際に配信するかは
 * [shouldDeliverLessonNotification] が対象時刻との関係で最終判定する。
 */
fun shouldScheduleLessonNotification(
    now: LocalDateTime,
    notificationAt: LocalDateTime,
    graceSeconds: Long = 60L
): Boolean = !notificationAt.isBefore(now.minusSeconds(graceSeconds))

/**
 * 配信してよいか。「○分前」に設定した通知が対象時刻を過ぎてから届くと
 * 「あと0分」表示になるため、対象時刻以降は配信しない。
 * 0分前（対象時刻ちょうど）設定だけは、Alarm/Workerのわずかな遅延を許容する。
 */
fun shouldDeliverLessonNotification(
    now: LocalDateTime,
    notificationAt: LocalDateTime,
    targetAt: LocalDateTime,
    graceSeconds: Long = 60L
): Boolean = when {
    now.isBefore(notificationAt) -> false
    notificationAt.isBefore(targetAt) -> now.isBefore(targetAt)
    else -> !now.isAfter(targetAt.plusSeconds(graceSeconds))
}
