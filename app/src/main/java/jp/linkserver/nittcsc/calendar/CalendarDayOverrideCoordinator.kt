package jp.linkserver.nittcsc.calendar

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import jp.linkserver.nittcsc.data.AppDatabase
import jp.linkserver.nittcsc.data.CalendarAutomationSyncStore
import jp.linkserver.nittcsc.data.CalendarDayOverrideStore
import jp.linkserver.nittcsc.data.SchedulerRepository
import jp.linkserver.nittcsc.data.UiDesignPreferences
import jp.linkserver.nittcsc.sync.CloudFileSyncManager
import jp.linkserver.nittcsc.sync.SyncCategory
import jp.linkserver.nittcsc.sync.SyncCategoryPreferences
import jp.linkserver.nittcsc.reminder.NotificationRebuildCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Issue #4 の定期確認と再登録の入口。
 *
 * 確認タイミング:
 * - アプリ起動時（[start] から一度だけ Worker を積む）
 * - アプリ復帰時（MainActivity.onResume から [refresh]）
 * - 6時間ごとの Periodic Worker（Google カレンダー同期の遅れを拾う）
 * - 端末カレンダー変更の ContentObserver（2秒デバウンス）
 * - 設定変更・権限許可の直後（設定画面から [refresh]）
 *
 * 通知送信の直前には読まない（通知を遅らせない）。判定に影響する変化が
 * あったときだけ通知・ウィジェットを組み直す。本アプリがカレンダーへ
 * 書き込んだ授業イベントでも Observer は発火するが、Reader がアプリ由来を
 * 除外するため信号は変わらず、再登録ループにはならない。
 */
object CalendarDayOverrideCoordinator {
    private const val TAG = "CalendarDayOverride"
    private const val PERIODIC_WORK_NAME = "calendar_day_override_periodic"
    private const val ONCE_WORK_NAME = "calendar_day_override_once"
    private const val OBSERVER_DEBOUNCE_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    @Volatile
    private var observerRegistered = false
    private var observerJob: Job? = null

    /**
     * Application 起動時に呼ぶ。設定を読み込み、有効なら Observer と
     * 定期 Worker を用意して、初回確認を Worker へ積む（起動を待たせない）。
     */
    fun start(context: Context) {
        val appContext = context.applicationContext
        val state = CalendarDayOverrideStore.load(appContext)
        if (!state.config.enabled) return
        registerObserver(appContext)
        schedulePeriodic(appContext)
        enqueueOnce(appContext)
    }

    /** 権限許可・設定有効化の直後に呼ぶ（Observer 登録のリトライを含む）。 */
    fun onEnabled(context: Context) {
        val appContext = context.applicationContext
        registerObserver(appContext)
        schedulePeriodic(appContext)
    }

    fun onDisabled(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(PERIODIC_WORK_NAME)
    }

    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<CalendarDayOverrideRefreshWorker>(
            repeatInterval = 6,
            repeatIntervalTimeUnit = TimeUnit.HOURS,
        ).setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                .build()
        ).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun enqueueOnce(context: Context) {
        val request = OneTimeWorkRequestBuilder<CalendarDayOverrideRefreshWorker>().build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            ONCE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private fun registerObserver(context: Context) {
        if (observerRegistered) return
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                observerJob?.cancel()
                observerJob = scope.launch {
                    delay(OBSERVER_DEBOUNCE_MS)
                    refresh(context)
                }
            }
        }
        observerRegistered = runCatching {
            context.contentResolver.registerContentObserver(
                CalendarContract.Events.CONTENT_URI,
                true,
                observer,
            )
            true
        }.onFailure { error ->
            // 権限なし等で登録できなくても、定期 Worker と復帰時確認で追従する。
            Log.w(TAG, "Cannot observe calendar changes", error)
        }.getOrDefault(false)
    }

    /**
     * カレンダーを読み直し、判定に影響する変化があれば通知・ウィジェットを
     * 組み直す。戻り値は変化があったかどうか。
     */
    suspend fun refresh(
        context: Context,
        rebuildEvenIfUnchanged: Boolean = false,
    ): Boolean = refreshMutex.withLock {
        val appContext = context.applicationContext
        try {
            val state = CalendarDayOverrideStore.load(appContext)
            if (!state.config.enabled) {
                val changed = CalendarDayOverrideStore.saveRefreshResult(appContext, null)
                // 無効化も判定結果として発行し、受信側の古い信号を消す。
                issueDaySignals(appContext, null, null, null)
                if (changed || rebuildEvenIfUnchanged) rebuild(appContext)
                return@withLock changed
            }
            var rangeStart: LocalDate? = null
            var rangeEnd: LocalDate? = null
            val signals = withContext(Dispatchers.IO) {
                val settings = AppDatabase.getInstance(appContext).schedulerDao().getSettings()
                val today = LocalDate.now()
                val from = settings?.termStart ?: today.minusDays(30)
                val to = settings?.termEnd ?: today.plusDays(370)
                rangeStart = from
                rangeEnd = to
                DeviceCalendarDayOverrideReader(appContext)
                    .readSignals(from, to, state.config)
            }
            val changed = CalendarDayOverrideStore.saveRefreshResult(appContext, signals)
            // 読めた場合のみ発行する。失敗時は発行せず受信側の鮮度切れに任せる。
            if (signals != null) {
                issueDaySignals(appContext, signals, rangeStart, rangeEnd)
            }
            if (changed || rebuildEvenIfUnchanged) rebuild(appContext)
            changed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Calendar day override refresh failed", error)
            // 失敗時は readable=false へ倒して従来判定に戻す。
            val changed = runCatching {
                CalendarDayOverrideStore.saveRefreshResult(appContext, null)
            }.getOrDefault(false)
            if (changed) rebuild(appContext)
            changed
        }
    }

    /**
     * 判定結果を同期データセットへ発行する。内容が変わった場合のみ
     * メタ時刻を進めて dirty 化する（同一内容の再送防止）。
     */
    private suspend fun issueDaySignals(
        context: Context,
        signals: Map<LocalDate, jp.linkserver.nittcsc.logic.CalendarDaySignal>?,
        rangeStart: LocalDate?,
        rangeEnd: LocalDate?,
    ) {
        val issued = runCatching {
            CalendarAutomationSyncStore.saveLocalDaySignals(
                context, signals, rangeStart, rangeEnd
            )
        }.getOrDefault(false)
        if (!issued) return
        runCatching {
            SchedulerRepository(
                AppDatabase.getInstance(context),
                UiDesignPreferences(context),
                context,
            ).touchCalendarAutomationMeta()
        }
        if (SyncCategoryPreferences.isEnabled(context, SyncCategory.CALENDAR_AUTOMATION)) {
            CloudFileSyncManager.requestImmediateSync(context)
        }
    }

    private suspend fun rebuild(context: Context) {
        // 授業開始・追加・登校前通知とウィジェットをまとめて組み直す。
        NotificationRebuildCoordinator.rebuild(context, "calendar_day_override")
    }
}

/** 定期確認用 Worker。無効・権限なしのときは [refresh] 側でフォールバックする。 */
class CalendarDayOverrideRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            CalendarDayOverrideCoordinator.refresh(applicationContext)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("CalendarDayOverride", "Periodic refresh failed", error)
            Result.retry()
        }
    }
}
