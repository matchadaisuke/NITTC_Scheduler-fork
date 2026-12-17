package jp.linkserver.nittcsc.reminder

import jp.linkserver.nittcsc.logic.reminderIsDue
import java.time.Duration
import java.time.LocalDateTime

internal object ReminderSchedulingPolicy {
    // DATE_CHANGED/boot/app launch rebuild the rolling window. Keeping this short prevents
    // lesson alarms from exhausting the per-UID AlarmManager quota needed by task reminders.
    const val LESSON_ALARM_HORIZON_DAYS = 3L
    const val MAX_PERIODS_PER_DAY = 12
    const val MAX_TRIGGERS_PER_LESSON = 4
    const val TASK_LATE_DELIVERY_GRACE_MILLIS = 15L * 60L * 1_000L

    /**
     * Alarmが登録できた場合のWorkManagerフォールバックまでの猶予。
     * 以前は1分だったため、Alarm経路が失敗すると「1分前」設定の通知が
     * 授業開始時刻ちょうど（あと0分）に、「0分前」設定では1分遅れで届いていた。
     * 二重配信は各配信台帳/コーディネータで防げるので、短い猶予でよい。
     */
    const val FALLBACK_DELAY_SECONDS = 15L

    fun fallbackAt(notificationAt: LocalDateTime, alarmScheduled: Boolean): LocalDateTime =
        if (alarmScheduled) notificationAt.plusSeconds(FALLBACK_DELAY_SECONDS) else notificationAt

    /**
     * 再構築が通知時刻を跨いだ場合の猶予。授業開始通知
     * （[jp.linkserver.nittcsc.logic.shouldScheduleLessonNotification]）と揃える。
     * 猶予内は即時Workerを登録し、配信側の時刻判定が最終判定する。
     */
    const val REBUILD_GRACE_SECONDS = 60L

    fun shouldScheduleAfterRebuild(now: LocalDateTime, notificationAt: LocalDateTime): Boolean =
        jp.linkserver.nittcsc.logic.shouldScheduleLessonNotification(
            now, notificationAt, REBUILD_GRACE_SECONDS
        )

    /** 予定リマインダーの予約時刻が既に過ぎている場合の扱い。 */
    enum class PastReminderAction {
        /** 猶予内。再構築跨ぎで消さず、即時配信に回す。 */
        DELIVER_NOW,

        /** 猶予外。予約だけ解除し、表示中の通知は消さない。 */
        CANCEL_RESERVATION_ONLY
    }

    fun pastReminderAction(now: LocalDateTime, reminderAt: LocalDateTime): PastReminderAction =
        if (shouldScheduleAfterRebuild(now, reminderAt)) {
            PastReminderAction.DELIVER_NOW
        } else {
            PastReminderAction.CANCEL_RESERVATION_ONLY
        }

    /**
     * 予定リマインダーの配信時時刻判定（課題側 `reminderIsDue` と対称）。
     * 予約時に埋め込んだ予定時刻 [expected] が現在の設定と食い違う古い予約や、
     * 通知時刻より前・猶予（15分）より後に発火した予約では配信しない。
     * [expected] が無い旧版の予約は、現在の通知時刻に対する窓判定だけ行う。
     */
    fun planReminderIsDue(
        expected: LocalDateTime?,
        current: LocalDateTime,
        now: LocalDateTime
    ): Boolean =
        (expected == null || expected == current) && reminderIsDue(current, current, now)

    /** 期限を過ぎてから通知を残す猶予。課題・予定は期限＋この猶予で自動消去する。 */
    const val EXPIRY_GRACE_MINUTES = 15L

    /** 授業系通知を開始・終了時刻後も残す猶予。 */
    const val LESSON_EXPIRY_GRACE_MINUTES = 5L

    /**
     * `setTimeoutAfter` 用の残り時間。[expiresAt] が既に過ぎていても、
     * 配信直後に消えないよう [minimumMillis] は必ず確保する。
     */
    fun timeoutAfterMillis(
        now: LocalDateTime,
        expiresAt: LocalDateTime,
        minimumMillis: Long
    ): Long = Duration.between(now, expiresAt).toMillis().coerceAtLeast(minimumMillis)

    const val WORST_CASE_LESSON_ALARM_COUNT =
        (LESSON_ALARM_HORIZON_DAYS.toInt() + 1) *
            MAX_PERIODS_PER_DAY *
            MAX_TRIGGERS_PER_LESSON
}
