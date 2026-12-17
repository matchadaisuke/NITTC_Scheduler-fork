package jp.linkserver.nittcsc.reminder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import jp.linkserver.nittcsc.MainActivity
import jp.linkserver.nittcsc.R
import jp.linkserver.nittcsc.data.AppDatabase
import jp.linkserver.nittcsc.data.PlanEntity
import jp.linkserver.nittcsc.sync.CloudFileSyncManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class PlanReminderWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val planId = inputData.getLong(KEY_PLAN_ID, 0L)
        if (planId <= 0L) return Result.success()
        val expected = inputData.getString(KEY_TRIGGER)
            ?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }

        CloudFileSyncManager.syncAlongsideNotification(applicationContext, "plan_worker")
        deliverNotification(applicationContext, planId, source = "worker", expectedReminderAt = expected)
        return Result.success()
    }

    companion object {
        private const val CHANNEL_ID = "plan_reminders"
        private const val KEY_PLAN_ID = "plan_id"
        private const val KEY_TRIGGER = "trigger_at"
        private const val DELIVERY_PREFS = "plan_reminder_deliveries"
        private const val SCHEDULE_PREFS = "plan_reminder_schedule"
        private const val SCHEDULED_IDS = "scheduled_ids"
        private val rescheduleMutex = Mutex()

        private fun uniqueWorkName(planId: Long): String = "plan_reminder_$planId"

        /**
         * 予約の解除。[clearNotification] が真のときだけ表示中の通知も消す。
         * 完了・削除・無効化では真、時刻が過ぎただけの再構築では偽
         * （課題側の clearNotification=false と揃え、鳴った直後の通知を消さない）。
         */
        fun cancel(context: Context, planId: Long, clearNotification: Boolean = true) {
            val appContext = context.applicationContext
            WorkManager.getInstance(appContext)
                .cancelUniqueWork(uniqueWorkName(planId))
            ExactReminderAlarmScheduler.cancel(appContext, alarmPendingIntent(appContext, planId, null))
            if (clearNotification) {
                LatestReminderNotification.cancelReminder(
                    appContext, "plan:$planId", null, planReminderNotificationId(planId)
                )
            }
        }

        /**
         * 個別予定の予約同期。課題側（TaskReminderWorker.syncTaskReminder）と同様に
         * rescheduleAll と同じ mutex 内で実行し、台帳の read-modify-write が
         * rescheduleAll の最終上書きと競合して新規予定のIDが台帳から落ちるのを防ぐ。
         */
        suspend fun syncPlanReminder(context: Context, plan: PlanEntity) {
            rescheduleMutex.withLock { syncPlanReminderLocked(context, plan) }
        }

        private fun syncPlanReminderLocked(
            context: Context,
            plan: PlanEntity,
            rememberInLedger: Boolean = true
        ) {
            // 個別に予約した予定も台帳へ載せ、同期・インポートで消えたときに
            // rescheduleAll の差分掃除で孤児Alarm/Workを解除できるようにする。
            // rescheduleAll 経由では最後に台帳全体を書くため個別記録は省く。
            if (rememberInLedger && plan.id > 0L) {
                rememberScheduledId(context.applicationContext, plan.id)
            }
            if (!plan.reminderEnabled || plan.isCompleted || plan.reminderDate == null || plan.id <= 0L) {
                cancel(context, plan.id)
                return
            }

            val reminderAt = LocalDateTime.of(
                plan.reminderDate,
                java.time.LocalTime.of(plan.reminderHour, plan.reminderMinute)
            )
            val appContext = context.applicationContext
            val now = LocalDateTime.now(ZoneId.systemDefault())
            if (!reminderAt.isAfter(now)) {
                // 過去時刻でも表示中の通知は消さない（H2）。再構築が通知時刻を
                // 跨いだ猶予内なら即時配信に回し、猶予外は予約だけ解除する。
                when (ReminderSchedulingPolicy.pastReminderAction(now, reminderAt)) {
                    ReminderSchedulingPolicy.PastReminderAction.DELIVER_NOW ->
                        enqueueNow(appContext, plan.id, reminderAt)
                    ReminderSchedulingPolicy.PastReminderAction.CANCEL_RESERVATION_ONLY ->
                        cancel(appContext, plan.id, clearNotification = false)
                }
                return
            }
            val exactAlarmScheduled = ExactReminderAlarmScheduler.schedule(
                appContext,
                reminderAt,
                alarmPendingIntent(appContext, plan.id, reminderAt)
            )
            // 課題・授業系と揃えてフォールバックは15秒（台帳で二重配信を防ぐ）。
            val fallbackAt = ReminderSchedulingPolicy.fallbackAt(reminderAt, exactAlarmScheduled)
            val delayMillis = Duration.between(now, fallbackAt).toMillis()

            val request = OneTimeWorkRequestBuilder<PlanReminderWorker>()
                .setInputData(
                    Data.Builder()
                        .putLong(KEY_PLAN_ID, plan.id)
                        .putString(KEY_TRIGGER, reminderAt.toString())
                        .build()
                )
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .build()

            WorkManager.getInstance(appContext)
                .enqueueUniqueWork(uniqueWorkName(plan.id), ExistingWorkPolicy.REPLACE, request)
        }

        suspend fun rescheduleAll(context: Context) {
            rescheduleMutex.withLock {
                val appContext = context.applicationContext
                val plans = AppDatabase.getInstance(appContext)
                    .schedulerDao()
                    .getPlansOnce()
                // 課題側と対称に、消えた予定の予約（Alarm/Work・表示中通知）を掃除する。
                val preferences = appContext.getSharedPreferences(SCHEDULE_PREFS, Context.MODE_PRIVATE)
                val ids = plans.map { it.id.toString() }.toSet()
                staleScheduledPlanIds(
                    preferences.getStringSet(SCHEDULED_IDS, emptySet()).orEmpty(),
                    plans.map { it.id }
                ).forEach { id -> cancel(appContext, id) }
                plans.forEach { syncPlanReminderLocked(appContext, it, rememberInLedger = false) }
                // apply() だと直後のプロセス終了で台帳だけ失われ孤児が残るため commit する。
                preferences.edit().putStringSet(SCHEDULED_IDS, ids).commit()
            }
        }

        private fun rememberScheduledId(context: Context, planId: Long) {
            val preferences = context.getSharedPreferences(SCHEDULE_PREFS, Context.MODE_PRIVATE)
            val ids = preferences.getStringSet(SCHEDULED_IDS, emptySet()).orEmpty()
            val updated = scheduledPlanIdsWith(ids, planId)
            if (updated != ids) {
                // 予約直後にプロセスが落ちても台帳が残るよう commit する（新規ID時のみ）。
                preferences.edit().putStringSet(SCHEDULED_IDS, updated).commit()
            }
        }

        fun enqueueNow(context: Context, planId: Long, expectedReminderAt: LocalDateTime? = null) {
            val request = OneTimeWorkRequestBuilder<PlanReminderWorker>()
                .setInputData(
                    Data.Builder()
                        .putLong(KEY_PLAN_ID, planId)
                        .putString(KEY_TRIGGER, expectedReminderAt?.toString())
                        .build()
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(uniqueWorkName(planId), ExistingWorkPolicy.REPLACE, request)
        }

        suspend fun deliverAlarmNotification(
            context: Context,
            planId: Long,
            expectedReminderAt: LocalDateTime? = null
        ): Boolean = deliverNotification(
            context.applicationContext, planId, source = "alarm_receiver",
            expectedReminderAt = expectedReminderAt
        )

        private suspend fun deliverNotification(
            context: Context,
            planId: Long,
            source: String,
            expectedReminderAt: LocalDateTime? = null
        ): Boolean {
            val plan = AppDatabase.getInstance(context).schedulerDao().getPlanById(planId)
                ?: return false.also {
                    ReminderDebug.log("plan delivery skipped source=$source planId=$planId reason=not_found")
                }
            if (!plan.reminderEnabled || plan.isCompleted || plan.reminderDate == null) {
                ReminderDebug.log("plan delivery skipped source=$source planId=$planId reason=ineligible")
                return false
            }
            val reminderAt = LocalDateTime.of(
                plan.reminderDate,
                java.time.LocalTime.of(plan.reminderHour, plan.reminderMinute)
            )
            // 課題側と対称に、古い予約（時刻変更前）や窓外発火では配信せず、
            // 台帳にも記録しない（正しい予約の配信を潰さないため）。
            if (!ReminderSchedulingPolicy.planReminderIsDue(
                    expectedReminderAt, reminderAt,
                    LocalDateTime.now(ZoneId.systemDefault())
                )
            ) {
                ReminderDebug.log(
                    "plan delivery skipped source=$source planId=$planId reason=stale_or_not_due " +
                        "expected=$expectedReminderAt reminderAt=$reminderAt"
                )
                return false
            }
            // Alarm直接配信とフォールバックWorkerの二重投稿を台帳で防ぐ。
            val ledgerKey = "$reminderAt|${plan.id}"
            if (ReminderDeliveryLedger.wasDelivered(context, DELIVERY_PREFS, ledgerKey)) {
                ReminderDebug.log("plan delivery skipped source=$source planId=$planId reason=already_delivered")
                return false
            }

            createNotificationChannel(context)
            val notificationId = planReminderNotificationId(plan.id)
            val openAppPendingIntent = PendingIntent.getActivity(
                context,
                plan.id.toInt(),
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_assignment)
                .setContentTitle(context.getString(R.string.plan_reminder_notification_title))
                .setContentText(context.getString(R.string.plan_reminder_notification_body, plan.title))
                .setStyle(NotificationCompat.BigTextStyle().bigText(buildReminderBody(context, plan)))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                // ロック画面では予定名を出さず、汎用文だけ見せる。
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_notification_assignment)
                        .setContentTitle(context.getString(R.string.plan_reminder_notification_title))
                        .build()
                )
                // 期限＋猶予で自動消去し、陳腐化した通知を残さない。
                .setTimeoutAfter(
                    ReminderSchedulingPolicy.timeoutAfterMillis(
                        LocalDateTime.now(ZoneId.systemDefault()),
                        LocalDateTime.of(
                            plan.dueDate,
                            java.time.LocalTime.of(plan.dueHour, plan.dueMinute)
                        ).plusMinutes(ReminderSchedulingPolicy.EXPIRY_GRACE_MINUTES),
                        ReminderSchedulingPolicy.TASK_LATE_DELIVERY_GRACE_MILLIS
                    )
                )
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(openAppPendingIntent)
                .build()
            val posted = ReminderDeliveryLedger.withLock {
                if (ReminderDeliveryLedger.wasDelivered(context, DELIVERY_PREFS, ledgerKey)) {
                    false
                } else {
                    val result = LatestReminderNotification.notifyReminder(
                        context, "plan:${plan.id}", null, notificationId, notification
                    )
                    if (result) ReminderDeliveryLedger.markDelivered(context, DELIVERY_PREFS, ledgerKey)
                    result
                }
            }
            if (posted) CloudFileSyncManager.requestSync(context)
            ReminderDebug.log("plan delivery finished source=$source planId=$planId posted=$posted")
            return posted
        }

        private fun buildReminderBody(context: Context, plan: PlanEntity): String {
            val dueText = context.getString(
                R.string.task_reminder_due_summary,
                plan.dueDate.toString(),
                String.format("%02d:%02d", plan.dueHour, plan.dueMinute)
            )
            return buildString {
                append(context.getString(R.string.plan_reminder_notification_body, plan.title))
                if (plan.subject.isNotBlank()) {
                    append("\n")
                    append(context.getString(R.string.task_reminder_subject_summary, plan.subject))
                }
                append("\n")
                append(dueText)
            }
        }

        private fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.plan_reminder_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.plan_reminder_channel_desc)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                    enableVibration(true)
                }
            )
        }

        private fun alarmPendingIntent(
            context: Context,
            planId: Long,
            reminderAt: LocalDateTime?
        ): PendingIntent {
            val intent = Intent(context, PlanReminderAlarmReceiver::class.java).apply {
                data = Uri.parse("nittcsc://plan-reminder/$planId")
                putExtra(PlanReminderAlarmReceiver.EXTRA_PLAN_ID, planId)
                // 配信時に現在の設定と照合し、古い予約の発火を弾く（課題側と対称）。
                putExtra(PlanReminderAlarmReceiver.EXTRA_TRIGGER_AT, reminderAt?.toString())
            }
            return PendingIntent.getBroadcast(
                context,
                planReminderNotificationId(planId),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun planReminderNotificationId(planId: Long): Int {
            return (planId % Int.MAX_VALUE).toInt() + 20_000
        }
    }
}

/**
 * 予定掃除台帳の差分。台帳にあって現存予定に無いIDが掃除対象。
 * 数値でない壊れた台帳エントリは掃除対象に含めず、次回の台帳上書きで消える。
 */
internal fun staleScheduledPlanIds(
    recordedIds: Set<String>,
    currentPlanIds: Collection<Long>
): List<Long> {
    val current = currentPlanIds.mapTo(mutableSetOf()) { it.toString() }
    return (recordedIds - current).mapNotNull { it.toLongOrNull() }
}

/** 台帳へ予定IDを1件追加した集合。既に載っていれば元の集合のまま。 */
internal fun scheduledPlanIdsWith(recordedIds: Set<String>, planId: Long): Set<String> =
    if (planId.toString() in recordedIds) recordedIds else recordedIds + planId.toString()
