package jp.linkserver.nittcsc.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 通知送信の「前」に同期を確認するための単一アラーム。
 *
 * 設計の要点（通知を遅らせない）:
 * - 通知アラーム自体には一切触らない。最直近の通知の [PRE_NOTIFICATION_SYNC_LEAD_MS]
 *   前に、別アラームで同期を開始するだけ。
 * - 事前同期が失敗・未完了でも通知は定刻にローカルデータで配信され、定刻にも
 *   [CloudFileSyncManager.syncAlongsideNotification] が並行して走る。
 * - 保持するのは最直近の1件だけ（AlarmManager の per-UID quota を圧迫しない）。
 * - 発火時は同期開始だけを行う。通知スケジュールの組み直し（rebuild）は
 *   通知の5分前にアラーム全キャンセル→再登録の窓を作るため行わない。
 *   次の通知ぶんの事前同期は、同期で変更を取り込んだ場合の rebuild、
 *   通知配信時の再スケジュール、アプリ起動時の rebuild のいずれかで登録される。
 * - 通知がキャンセル・変更されて古い時刻に発火しても、余分な同期が1回走るだけで害はない。
 * - このクラスの公開関数は例外を投げない。通知アラーム登録の成否判定に
 *   事前同期の失敗を持ち込まないため。
 */
object PreNotificationSyncScheduler {
    private const val TAG = "MegaSync"
    private const val PREFS = "pre_notification_sync"
    private const val KEY_NEXT_AT = "next_at"
    private const val REQUEST_CODE = 0x5052 // "PR"

    private val lock = Any()

    /** 通知時刻 [triggerAtMillis] に対して、必要なら事前同期アラームを（再）登録する。例外は投げない。 */
    fun scheduleFor(context: Context, triggerAtMillis: Long) {
        // isConfigured / prefs 読みも含め全体を非例外化する。ここで例外が出ると
        // 呼び出し側で「通知アラーム登録成功」が失敗扱いになり得るため。
        runCatching {
            val appContext = context.applicationContext
            if (!CloudFileSyncManager.isConfigured(appContext)) return
            val now = System.currentTimeMillis()
            val candidate = preNotificationSyncAt(triggerAtMillis, now) ?: return
            synchronized(lock) {
                val preferences =
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val existing = preferences.getLong(KEY_NEXT_AT, 0L)
                if (!shouldReplacePreNotificationSync(existing, candidate, now)) return
                val alarmManager = appContext.getSystemService(AlarmManager::class.java)
                val pendingIntent = pendingIntent(appContext)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    alarmManager.canScheduleExactAlarms()
                ) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        candidate,
                        pendingIntent
                    )
                } else {
                    // 正確なアラームが使えなくても、5分のリードで多少の遅れは吸収できる。
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        candidate,
                        pendingIntent
                    )
                }
                // apply() だと直後のプロセス終了で「アラームはあるが記録がない」
                // 状態になり、より遅い候補で最直近アラームを上書きし得る。
                // commit() で確定し、失敗したらアラームも取り消して記録と一致させる
                // （次回の scheduleFor で再登録できる）。
                val stored = preferences.edit().putLong(KEY_NEXT_AT, candidate).commit()
                if (!stored) {
                    runCatching { alarmManager.cancel(pendingIntent) }
                    Log.w(TAG, "pre-notification sync time could not be persisted")
                    return
                }
                Log.i(TAG, "pre-notification sync scheduled at=$candidate triggerAt=$triggerAtMillis")
            }
        }.onFailure {
            Log.w(TAG, "pre-notification sync schedule failed", it)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            synchronized(lock) {
                runCatching {
                    appContext.getSystemService(AlarmManager::class.java)
                        .cancel(pendingIntent(appContext))
                }
                appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY_NEXT_AT).commit()
            }
        }.onFailure {
            Log.w(TAG, "pre-notification sync cancel failed", it)
        }
    }

    internal fun onFired(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            synchronized(lock) {
                val preferences =
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (preferences.getLong(KEY_NEXT_AT, 0L) <= System.currentTimeMillis()) {
                    // 次回登録が古い記録に阻まれないよう commit() で消す。
                    preferences.edit().remove(KEY_NEXT_AT).commit()
                }
            }
        }.onFailure {
            Log.w(TAG, "pre-notification sync fired handling failed", it)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, PreNotificationSyncReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}

class PreNotificationSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        PreNotificationSyncScheduler.onFired(appContext)
        // 同期は待たない。別コルーチン＋WorkManager（expedited）で走らせ、
        // 5分後の通知は結果によらず定刻に配信される。
        // ここで通知スケジュールの rebuild はしない: 同期完了前に走るため
        // 取り込んだ変更を反映できず、直近通知アラームの再登録窓だけが増える。
        // 変更を取り込んだ場合は同期側（マージ/プル完了時）の rebuild が
        // 以降の通知と次回事前同期を登録し、変更が無い場合は通知配信時の
        // 再スケジュールが次回事前同期を登録する。
        CloudFileSyncManager.syncAlongsideNotification(appContext, "pre_notification")
    }
}
