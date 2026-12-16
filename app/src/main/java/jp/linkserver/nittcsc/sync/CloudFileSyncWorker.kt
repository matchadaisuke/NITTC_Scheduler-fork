package jp.linkserver.nittcsc.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class CloudFileSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        Log.i(TAG, "background sync started attempt=$runAttemptCount")
        // 即時Workだけが「実行中要求」の追跡対象。定期Workは別unique名で、
        // その実行中に来た即時要求は即時Workとして別途積まれる。
        val isImmediateWork = tags.contains(IMMEDIATE_WORK_NAME)
        // 開始時点の要求世代を控える。待機中に来た要求はこのWorkが最新状態を
        // 読むことで満たされるため、開始後に世代が進んだ場合だけが
        // 「実行中に来た要求」として追加実行の対象になる。
        val requestGenerationAtStart = if (isImmediateWork) {
            currentRequestGeneration(applicationContext)
        } else {
            0L
        }
        val followUpDepth = inputData.getInt(KEY_FOLLOW_UP_DEPTH, 0)
        return try {
            val outcome = CloudFileSyncManager.syncForBackground(applicationContext)
            Log.i(TAG, "background sync finished disposition=${outcome.disposition}")
            if (isImmediateWork) {
                finishImmediateWork(
                    context = applicationContext,
                    disposition = outcome.disposition,
                    requestGenerationAtStart = requestGenerationAtStart,
                    followUpDepth = followUpDepth,
                    retryExhausted = outcome.disposition == CloudSyncDisposition.RETRY &&
                        !shouldRetryCloudSync(runAttemptCount)
                )
            }
            when (outcome.disposition) {
                CloudSyncDisposition.SUCCESS -> Result.success()
                CloudSyncDisposition.RETRY -> retryOrFinish(outcome.message)
                // Keep periodic work healthy, but do not enter an immediate retry loop for
                // authentication/configuration/data errors that require user action.
                CloudSyncDisposition.PERMANENT_FAILURE -> Result.success()
            }
        } catch (cancelled: CancellationException) {
            // キャンセルされたWorkは再実行されるか破棄される。追跡フラグを戻し、
            // 次の要求が APPEND で確実に積まれるようにする（余分な1回は許容）。
            if (isImmediateWork) clearImmediateWorkTracking()
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "background sync crashed attempt=$runAttemptCount", error)
            if (isImmediateWork) {
                finishImmediateWork(
                    context = applicationContext,
                    disposition = CloudSyncDisposition.RETRY,
                    requestGenerationAtStart = requestGenerationAtStart,
                    followUpDepth = followUpDepth,
                    retryExhausted = !shouldRetryCloudSync(runAttemptCount)
                )
            }
            retryOrFinish(error.message ?: error.javaClass.simpleName)
        }
    }

    private fun retryOrFinish(reason: String): Result {
        return if (shouldRetryCloudSync(runAttemptCount)) {
            Log.w(
                TAG,
                "background sync will retry retry=${runAttemptCount + 1}/$CLOUD_SYNC_MAX_RETRY_COUNT reason=$reason"
            )
            Result.retry()
        } else {
            Log.e(
                TAG,
                "background sync retry limit reached retries=$CLOUD_SYNC_MAX_RETRY_COUNT reason=$reason"
            )
            // Result.failure() would terminate periodic work entirely. Stop only this retry chain
            // so the next scheduled periodic sync can recover automatically.
            Result.success()
        }
    }

    companion object {
        private const val TAG = "MegaSync"
        internal const val PERIODIC_WORK_NAME = "mega_sync_periodic"
        internal const val IMMEDIATE_WORK_NAME = "mega_sync_immediate"

        private const val PREFS = "mega_sync_work"
        private const val KEY_REQUEST_GENERATION = "immediate_request_generation"
        private const val KEY_FOLLOW_UP_DEPTH = "follow_up_depth"

        /**
         * 即時同期の要求を世代カウンタで記録する。
         *
         * KEEP集約だけだと「実行中」に来たプル要求（MEGAノード変更・通知時同期など）が
         * 捨てられ、ローカルdirtyが無ければ定期同期まで取り込まれなかった。
         * 世代を進めて記録し、実行中Workの終了時に世代が進んでいれば追加で1回だけ積む。
         * 待機中のWorkがある場合はそのWorkが開始時に最新世代を控えるため、
         * 余分な追加実行は積まれない。
         */
        private val requestLock = Any()

        /** このプロセスで即時Workが待機中または実行中か（requestLockで守る）。 */
        private var immediateWorkQueuedOrRunning = false

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CloudFileSyncWorker>(
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(PERIODIC_WORK_NAME)
                .build()
            // 仕様は固定（15分・CONNECTED）なので KEEP。アプリ起動のたびに UPDATE すると
            // 次回実行が後ろ倒しになり得て「定期的に同期されているのか」が不透明になる。
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.i(TAG, "periodic sync schedule requested workId=${request.id}")
        }

        fun cancel(context: Context) {
            synchronized(requestLock) {
                immediateWorkQueuedOrRunning = false
            }
            WorkManager.getInstance(context.applicationContext).apply {
                cancelUniqueWork(PERIODIC_WORK_NAME)
                cancelUniqueWork(IMMEDIATE_WORK_NAME)
            }
            Log.i(TAG, "periodic sync cancellation requested")
        }

        fun enqueueImmediate(context: Context) {
            val appContext = context.applicationContext
            synchronized(requestLock) {
                val generation = recordSyncRequestLocked(appContext)
                if (immediateWorkQueuedOrRunning) {
                    // 待機中ならそのWorkが、実行中なら終了時の追加実行が拾う。
                    Log.i(TAG, "immediate sync request recorded generation=$generation")
                    return
                }
                immediateWorkQueuedOrRunning = true
                try {
                    // APPEND_OR_REPLACE: 前プロセスのWorkが残っている場合や、
                    // 終了直後の競合でも要求を捨てず後ろに1回積む。
                    // 通常は待機/実行中フラグで集約されるため連鎖しない。
                    enqueueLocked(appContext, followUpDepth = 0)
                } catch (error: Throwable) {
                    immediateWorkQueuedOrRunning = false
                    throw error
                }
            }
        }

        /** 実行中Workの後ろに1回だけ追加する。 */
        fun enqueueFollowUp(context: Context) {
            val appContext = context.applicationContext
            synchronized(requestLock) {
                immediateWorkQueuedOrRunning = true
                try {
                    enqueueLocked(appContext, followUpDepth = 1)
                } catch (error: Throwable) {
                    immediateWorkQueuedOrRunning = false
                    throw error
                }
            }
        }

        private fun enqueueLocked(context: Context, followUpDepth: Int) {
            val request = OneTimeWorkRequestBuilder<CloudFileSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf(KEY_FOLLOW_UP_DEPTH to followUpDepth))
                .addTag(IMMEDIATE_WORK_NAME)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
            Log.i(
                TAG,
                "immediate sync enqueue requested followUpDepth=$followUpDepth workId=${request.id}"
            )
        }

        private fun recordSyncRequestLocked(context: Context): Long {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val generation = preferences.getLong(KEY_REQUEST_GENERATION, 0L) + 1L
            // apply() で十分: メモリ上は即時反映され、プロセス終了時は
            // WorkManagerに残ったWork自体が再実行されて最新状態を読む。
            preferences.edit().putLong(KEY_REQUEST_GENERATION, generation).apply()
            return generation
        }

        private fun currentRequestGeneration(context: Context): Long = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_REQUEST_GENERATION, 0L)
        }.getOrDefault(0L)

        private fun clearImmediateWorkTracking() {
            synchronized(requestLock) {
                immediateWorkQueuedOrRunning = false
            }
        }

        /**
         * 即時Work終了時の後始末。実行中に要求が来ていた（世代が進んだ）か
         * dirtyが残っていれば、追加で1回だけ積む。未設定時は積まない
         * （未設定SUCCESS＋dirty残存で無限連鎖しないためのガード）。
         */
        private fun finishImmediateWork(
            context: Context,
            disposition: CloudSyncDisposition,
            requestGenerationAtStart: Long,
            followUpDepth: Int,
            retryExhausted: Boolean
        ) {
            val appContext = context.applicationContext
            var pendingRequest = false
            var followUp = false
            // 世代確認とフラグ更新を同じロック内で行う。確認後に来た要求が
            // 「記録だけされて追加実行も積まれない」競合を防ぐため。
            // ロック取得前に来た要求は世代に反映され、取得後に来た要求は
            // フラグが下りた状態で APPEND される。
            synchronized(requestLock) {
                pendingRequest =
                    currentRequestGeneration(appContext) > requestGenerationAtStart
                followUp = shouldEnqueueSyncFollowUp(
                    disposition = disposition,
                    localDirty = runCatching {
                        CloudFileSyncManager.hasLocalDirty(appContext)
                    }.getOrDefault(false),
                    configured = runCatching {
                        CloudFileSyncManager.isConfigured(appContext)
                    }.getOrDefault(false),
                    pendingRequest = pendingRequest,
                    followUpDepth = followUpDepth,
                    retryExhausted = retryExhausted
                )
                if (!followUp) {
                    immediateWorkQueuedOrRunning = false
                } else {
                    immediateWorkQueuedOrRunning = true
                    runCatching {
                        enqueueLocked(appContext, followUpDepth = followUpDepth + 1)
                    }.onFailure { error ->
                        immediateWorkQueuedOrRunning = false
                        Log.w(TAG, "immediate sync follow-up enqueue failed", error)
                    }
                }
            }
            Log.i(
                TAG,
                "immediate sync finished disposition=$disposition " +
                    "pendingRequest=$pendingRequest followUp=$followUp depth=$followUpDepth"
            )
        }
    }
}

/** 追加実行の連鎖上限。これを超えたら定期同期・次の要求に任せる。 */
internal const val MAX_SYNC_FOLLOW_UP_DEPTH = 3

/**
 * 即時Work終了時に追加実行を1回積むべきか。
 *
 * - SUCCESS: dirty残存（実行中のローカル変更）または実行中要求（プル要求）があれば積む。
 * - PERMANENT_FAILURE: 実行中要求があれば1回だけ試す（リモートが直った可能性がある）。
 *   追加実行でも失敗し、新たな要求が無ければそこで止まる。
 * - RETRY: Work自身の再試行が最新状態を読むため積まない。再試行を使い切った場合だけ、
 *   dirty/実行中要求を捨てないよう1回積む（深度上限で有界）。
 * - 未設定（セッションなし）では積まない。未設定SUCCESS＋dirty残存の無限連鎖を防ぐ。
 */
internal fun shouldEnqueueSyncFollowUp(
    disposition: CloudSyncDisposition,
    localDirty: Boolean,
    configured: Boolean,
    pendingRequest: Boolean,
    followUpDepth: Int,
    retryExhausted: Boolean = false
): Boolean {
    if (!configured) return false
    if (followUpDepth >= MAX_SYNC_FOLLOW_UP_DEPTH) return false
    return when (disposition) {
        CloudSyncDisposition.SUCCESS -> localDirty || pendingRequest
        CloudSyncDisposition.PERMANENT_FAILURE -> pendingRequest
        CloudSyncDisposition.RETRY -> retryExhausted && (localDirty || pendingRequest)
    }
}
