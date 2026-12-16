package jp.linkserver.nittcsc.reminder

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

    const val WORST_CASE_LESSON_ALARM_COUNT =
        (LESSON_ALARM_HORIZON_DAYS.toInt() + 1) *
            MAX_PERIODS_PER_DAY *
            MAX_TRIGGERS_PER_LESSON
}
