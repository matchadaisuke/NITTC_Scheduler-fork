package jp.linkserver.nittcsc.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import jp.linkserver.nittcsc.sync.CloudFileSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDateTime

class PlanReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val planId = intent.getLongExtra(EXTRA_PLAN_ID, 0L)
        val expectedReminderAt = intent.getStringExtra(EXTRA_TRIGGER_AT)
            ?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
        if (planId > 0L) {
            val pendingResult = goAsync()
            val appContext = context.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    CloudFileSyncManager.syncAlongsideNotification(appContext, "plan_alarm")
                    PlanReminderWorker.deliverAlarmNotification(appContext, planId, expectedReminderAt)
                } catch (error: Throwable) {
                    ReminderDebug.warn("plan alarm direct delivery failed planId=$planId", error)
                } finally {
                    PlanReminderWorker.enqueueNow(appContext, planId, expectedReminderAt)
                    pendingResult.finish()
                }
            }
        }
    }

    companion object {
        const val EXTRA_PLAN_ID = "plan_id"
        const val EXTRA_TRIGGER_AT = "trigger_at"
    }
}
