package jp.linkserver.nittcsc.sync

import android.annotation.SuppressLint

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.room.InvalidationTracker
import jp.linkserver.nittcsc.data.AppDatabase
import jp.linkserver.nittcsc.data.SchedulerRepository
import jp.linkserver.nittcsc.data.UiDesignPreferences
import jp.linkserver.nittcsc.calendar.CalendarScheduleAutoSwitch
import jp.linkserver.nittcsc.reminder.NotificationRebuildCoordinator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID

/**
 * Standalone MEGA-backed sync.
 *
 * The user only signs in to MEGA. We store MEGA's session token (not the account password),
 * keep one JSON file under /NITTC Scheduler/, and synchronize that file against the local DB.
 * MEGA SDK classes are accessed through reflection so ordinary source builds still compile when
 * the SDK AAR has not been vendored yet; runtime setup reports a clear error in that case.
 */
object CloudFileSyncManager {
    private const val PREFS = "mega_sync"
    private const val KEY_SESSION = "session"
    private const val KEY_EMAIL = "email"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_LAST_REMOTE_UPDATED_AT = "last_remote_updated_at"
    private const val KEY_LOCAL_DIRTY = "local_dirty"
    private const val KEY_LOCAL_DIRTY_AT = "local_dirty_at"
    private const val KEY_LAST_STATUS = "last_status"
    private const val KEY_LAST_SUCCESS_AT = "last_success_at"
    private const val KEY_LAST_SUCCESS_GENERATION = "last_success_generation"

    private const val REMOTE_FOLDER_NAME = "NITTC Scheduler"
    private const val REMOTE_FILE_NAME = "scheduler-sync.json"
    private const val USER_AGENT = "NITTC-Scheduler/MEGA-Sync"
    private const val TAG = "MegaSync"
    private const val SOFT_SYNC_MIN_INTERVAL_MS = 30_000L
    private const val NOTIFICATION_SYNC_FRESH_MS = 60_000L

    /** 変更検知のたびにWorkManagerへ積むとAPPENDチェーンが伸びるため、バックアップ投入を間引く間隔。 */
    private const val IMMEDIATE_WORKER_ENQUEUE_MIN_INTERVAL_MS = 15_000L

    /** 自端末アップロードの自己発火通知を吸収する期限（アップロード中／完了直後）。 */
    private const val SELF_NODE_CHANGE_SUPPRESS_IN_FLIGHT_MS = 180_000L
    private const val SELF_NODE_CHANGE_SUPPRESS_AFTER_UPLOAD_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val runtimeMutex = Mutex()
    private val dirtyStateLock = Any()
    private val suppressDirtyDepth = AtomicInteger(0)
    private var databaseObserver: InvalidationTracker.Observer? = null

    @Volatile
    private var runtime: MegaRuntime? = null

    private val _state = MutableStateFlow(CloudSyncState())

    /** UIが同期中・最終成功時刻・直近の結果を直感的に表示するための状態。 */
    val state: StateFlow<CloudSyncState> = _state.asStateFlow()

    private val activeSyncCount = AtomicInteger(0)
    private val lastSuccessElapsed = AtomicLong(-1L)

    /** 自端末アップロード由来のノード変更通知を1回だけ吸収する（ランタイム再作成をまたいで保持）。 */
    private val selfNodeChangeSuppressor = SelfNodeChangeSuppressor()

    // ソフト同期の単一実行＋追加実行1回分の予約。softSyncLock で守る。
    private val softSyncLock = Any()
    private var softSyncRunning = false
    private var pendingSoftSyncReason: String? = null
    private var pendingSoftSyncMaxAttempts = 0
    private var pendingSoftSyncForce = false

    // scheduleImmediatePush は InvalidationTracker のスレッドから並行に呼ばれ得る。
    private val changeSyncLock = Any()
    private var changeSyncJob: Job? = null
    private val databaseObserverLock = Any()
    private val lastImmediateWorkerEnqueueElapsed = AtomicLong(-1L)

    private val watchedTables = arrayOf(
        "settings",
        "day_types",
        "long_breaks",
        "lessons",
        "cancelled_lessons",
        "changed_lessons",
        "lesson_notes",
        "exam_day_schedules",
        "exam_lessons",
        "lesson_notification_exclusions",
        "tasks",
        "plans"
    )

    fun start(context: Context) {
        val appContext = context.applicationContext
        ensureBackgroundSync(appContext)
        if (!isConfigured(appContext)) return
        // 起動時は WorkManager 任せにせず、アプリ内で即座に（失敗時は何度か）同期する。
        syncSoon(appContext, "app_start", minIntervalMs = 0L)
    }

    /**
     * プロセス生成のたびに呼ぶ軽量な初期化。即時同期はしない。
     * MainActivity を経由しないプロセス（アラーム/Worker/ウィジェット起動）でも
     * DB変更監視と定期同期（15分）が有効になるよう、Application から呼ぶ。
     */
    fun ensureBackgroundSync(context: Context) {
        val appContext = context.applicationContext
        registerDatabaseObserver(appContext)
        refreshState(appContext)
        if (isConfigured(appContext)) {
            CloudFileSyncWorker.schedule(appContext)
        }
    }

    /** 保存済みの最終成功時刻・結果文をUI状態へ反映する。 */
    fun refreshState(context: Context) {
        val appContext = context.applicationContext
        val preferences = prefs(appContext)
        _state.update {
            it.copy(
                lastSuccessAt = preferences.getLong(KEY_LAST_SUCCESS_AT, 0L),
                message = preferences.getString(KEY_LAST_STATUS, null).orEmpty()
            )
        }
    }

    /**
     * 画面復帰・起動などの「そろそろ同期したい」タイミング用。多重実行を避け、
     * 直近の成功から [minIntervalMs] 以内なら何もしない。失敗時は [syncWithRetry] が再試行する。
     *
     * 実行する場合は force で直前成功の集約（[shouldSkipSyncAfterRecentSuccess]）を回避する。
     * プロセス再起動直後は相手端末の変更通知（ノード通知）をまだ受けていないため、
     * 永続化された直前成功と要求世代不進だけでは「リモートが変わっていない」とは言えず、
     * 集約すると定期同期（15分）まで取り込まれない。プロセス内での連打抑制は
     * [minIntervalMs]（起動時は0、復帰時は既定値）が担う。
     */
    fun syncSoon(context: Context, reason: String, minIntervalMs: Long = SOFT_SYNC_MIN_INTERVAL_MS) {
        val appContext = context.applicationContext
        if (!isConfigured(appContext)) return
        val last = lastSuccessElapsed.get()
        if (minIntervalMs > 0L && last >= 0L && SystemClock.elapsedRealtime() - last < minIntervalMs) return
        launchSoftSync(appContext, reason, force = true)
    }

    /**
     * アプリがバックグラウンドへ移る/終了するときに、未送信の変更があれば送る。
     * プロセスが先に終了しても取りこぼさないよう、WorkManager（expedited）にも積む。
     */
    fun syncOnLeave(context: Context) {
        val appContext = context.applicationContext
        if (!isConfigured(appContext)) return
        val dirty = prefs(appContext).getBoolean(KEY_LOCAL_DIRTY, false)
        if (!dirty) return
        CloudFileSyncWorker.enqueueImmediate(appContext)
        launchSoftSync(appContext, "app_leave", maxAttempts = 2)
    }

    /**
     * 通知の配信と「同時に」最新データへ追従する。通知は待たせない（この関数は即座に戻る）。
     * - 同期は別コルーチンで開始し、失敗時は [syncWithRetry] が数回やり直す
     * - 通知直後にプロセスが終了しても完了するよう、WorkManager（expedited）にも積む
     * - 未設定・オフライン・直近に同期済みなら何もしない。例外は投げない
     * 同期で内容が変わった場合は、取り込み後の再スケジュールで以降の通知に反映される。
     */
    fun syncAlongsideNotification(context: Context, reason: String) {
        val appContext = context.applicationContext
        try {
            if (!isConfigured(appContext)) return
            val last = lastSuccessElapsed.get()
            if (last >= 0L && SystemClock.elapsedRealtime() - last < NOTIFICATION_SYNC_FRESH_MS) return
            // オフラインでも CONNECTED 制約付きWorkを先に積み、接続回復時に必ず実行させる。
            // 以前はオフラインだと何も積まずに捨てていたため、定期同期まで取りこぼしていた。
            CloudFileSyncWorker.enqueueImmediate(appContext)
            if (!isNetworkAvailable(appContext)) return
            launchSoftSync(appContext, reason, maxAttempts = 3)
        } catch (error: Throwable) {
            Log.w(TAG, "sync alongside notification failed reason=$reason", error)
        }
    }

    /**
     * ソフト同期を単一実行で開始する。実行中に呼ばれた場合は捨てずに「追加で1回だけ」
     * 予約し、何回呼ばれても追加実行は1回に集約する（取りこぼし防止と連鎖防止の両立）。
     * 呼び出し側は待たされないため、通知配信を遅らせることはない。
     */
    private fun launchSoftSync(
        context: Context,
        reason: String,
        maxAttempts: Int = CLOUD_SYNC_IN_PROCESS_MAX_ATTEMPTS,
        force: Boolean = false
    ) {
        val appContext = context.applicationContext
        synchronized(softSyncLock) {
            if (softSyncRunning) {
                pendingSoftSyncReason = reason
                // 予約側の試行回数を落とさない（例: 通知時3回が既定4回に化ける/その逆を防ぐ）。
                pendingSoftSyncMaxAttempts = maxOf(pendingSoftSyncMaxAttempts, maxAttempts)
                // 予約に集約されても force を落とさない。複数のトリガが1回の追加実行に
                // まとまる場合は、どれか1つでも force ならその実行は集約を回避する。
                pendingSoftSyncForce = pendingSoftSyncForce || force
                return
            }
            softSyncRunning = true
        }
        scope.launch {
            var nextReason: String? = reason
            var nextMaxAttempts = maxAttempts
            var nextForce = force
            try {
                while (nextReason != null) {
                    syncWithRetry(
                        appContext,
                        nextReason,
                        maxAttempts = nextMaxAttempts,
                        force = nextForce
                    )
                    synchronized(softSyncLock) {
                        nextReason = pendingSoftSyncReason
                        nextMaxAttempts = pendingSoftSyncMaxAttempts
                        nextForce = pendingSoftSyncForce
                        pendingSoftSyncReason = null
                        pendingSoftSyncMaxAttempts = 0
                        pendingSoftSyncForce = false
                        if (nextReason == null) softSyncRunning = false
                    }
                }
            } catch (error: Throwable) {
                synchronized(softSyncLock) {
                    softSyncRunning = false
                    pendingSoftSyncReason = null
                    pendingSoftSyncMaxAttempts = 0
                    pendingSoftSyncForce = false
                }
                if (error is CancellationException) throw error
                Log.w(TAG, "soft sync failed reason=$reason", error)
            }
        }
    }

    /**
     * 失敗しても諦めず、間隔を空けて [maxAttempts] 回まで同期する。
     * オフラインなら試行せず、接続回復時に WorkManager が実行するよう積む。
     * 認証切れなど利用者の操作が要る失敗（PERMANENT_FAILURE）では再試行しない。
     */
    internal suspend fun syncWithRetry(
        context: Context,
        reason: String,
        preferRemote: Boolean = false,
        maxAttempts: Int = CLOUD_SYNC_IN_PROCESS_MAX_ATTEMPTS,
        force: Boolean = false
    ): CloudSyncExecutionResult {
        val appContext = context.applicationContext
        if (!isConfigured(appContext)) {
            return CloudSyncExecutionResult(CloudSyncDisposition.SUCCESS, "MEGA同期は未設定です")
        }
        if (!isNetworkAvailable(appContext)) {
            CloudFileSyncWorker.enqueueImmediate(appContext)
            return syncResult(
                appContext,
                CloudSyncDisposition.RETRY,
                "オフラインです。接続が回復したら自動で同期します"
            )
        }
        var last: CloudSyncExecutionResult? = null
        for (attempt in 0 until maxAttempts.coerceAtLeast(1)) {
            val result = executeSync(appContext, preferRemote, force)
            last = result
            Log.i(TAG, "sync attempt=${attempt + 1}/$maxAttempts reason=$reason disposition=${result.disposition}")
            if (result.disposition != CloudSyncDisposition.RETRY) return result
            if (attempt < maxAttempts - 1) delay(cloudSyncRetryDelayMillis(attempt))
        }
        // アプリ内の再試行を使い切った。回線回復や端末スリープ後に備え、WorkManagerへ引き継ぐ。
        CloudFileSyncWorker.enqueueImmediate(appContext)
        return last ?: CloudSyncExecutionResult(CloudSyncDisposition.RETRY, "同期できませんでした")
    }

    fun isNetworkAvailable(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** 未送信のローカル変更が残っているか（Work終了時の追加実行判定用）。 */
    internal fun hasLocalDirty(context: Context): Boolean =
        prefs(context.applicationContext).getBoolean(KEY_LOCAL_DIRTY, false)

    fun isConfigured(context: Context): Boolean =
        prefs(context).getString(KEY_SESSION, null).isNullOrBlank().not()

    fun linkedEmail(context: Context): String? =
        prefs(context).getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }

    fun sdkAvailable(): Boolean = runCatching {
        Class.forName("nz.mega.sdk.MegaApiAndroid", false, CloudFileSyncManager::class.java.classLoader)
        true
    }.getOrDefault(false)

    fun lastStatus(context: Context): String =
        prefs(context).getString(KEY_LAST_STATUS, null)
            ?: if (isConfigured(context)) "MEGAに接続済み" else "未設定"

    /**
     * Log in without persisting the password. If [pin] is supplied, MEGA's MFA login endpoint
     * is used. A successful login persists only dumpSession() and the account email.
     */
    suspend fun login(
        context: Context,
        email: String,
        password: String,
        pin: String? = null
    ): String {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return setStatus(appContext, "MEGA同期はAndroid 9以降で利用できます")
        }
        if (!sdkAvailable()) {
            return setStatus(appContext, "MEGA SDKがアプリに組み込まれていません")
        }
        val normalizedEmail = email.trim().lowercase()
        if (normalizedEmail.isBlank() || password.isBlank()) {
            return setStatus(appContext, "MEGAのメールアドレスとパスワードを入力してください")
        }

        val loginFailure = runtimeMutex.withLock {
            val candidate = runCatching { MegaRuntime(appContext) }
                .getOrElse {
                    return@withLock "MEGA SDKの初期化に失敗しました: ${it.userMessage()}"
                }
            try {
                candidate.login(normalizedEmail, password, pin?.trim()?.takeIf { it.isNotEmpty() })
                candidate.fetchNodes()
                val session = candidate.dumpSession()
                require(session.isNotBlank()) { "MEGAセッションを取得できませんでした" }
                candidate.observeNodeChanges { changedNodeNames ->
                    handleMegaNodeChanges(appContext, changedNodeNames)
                }
                val sessionStored = prefs(appContext).edit()
                    .putString(KEY_SESSION, session)
                    .putString(KEY_EMAIL, normalizedEmail)
                    .putLong(KEY_LAST_REMOTE_UPDATED_AT, 0L)
                    .putBoolean(KEY_LOCAL_DIRTY, true)
                    .putLong(KEY_LOCAL_DIRTY_AT, System.currentTimeMillis())
                    .commit()
                check(sessionStored) { "MEGAセッションを端末へ保存できませんでした" }
                val previousRuntime = runtime
                runtime = candidate
                if (previousRuntime != null) {
                    // 旧ランタイムを使っている同期があれば、その終了後に終了させる。
                    // runtimeMutex 保持中に syncMutex を取るとデッドロックするため非同期にする。
                    scope.launch { syncMutex.withLock { previousRuntime.close() } }
                }
                CloudFileSyncWorker.schedule(appContext)
                registerDatabaseObserver(appContext)
                null
            } catch (timeout: TimeoutCancellationException) {
                candidate.close()
                "MEGAへのログインがタイムアウトしました。通信状況を確認して再度お試しください"
            } catch (cancelled: CancellationException) {
                candidate.close()
                throw cancelled
            } catch (error: Throwable) {
                candidate.close()
                val megaError = error as? MegaOperationException
                when {
                    // -9/-26 が認証失敗を意味するのはログイン操作のときだけ。
                    // ログイン成功後の fetchNodes 等の -9 をパスワード誤りと表示しない。
                    megaError?.operation == MegaOperation.LOGIN && megaError.code == -26 ->
                        "2段階認証が有効です。認証コードを入力して再度ログインしてください"
                    megaError?.operation == MegaOperation.LOGIN && megaError.code == -9 ->
                        "MEGAのメールアドレスまたはパスワードが正しくありません"
                    else -> "MEGAへのログインに失敗しました: ${error.userMessage()}"
                }
            }
        }
        if (loginFailure != null) return setStatus(appContext, loginFailure)
        // Never acquire syncMutex while runtimeMutex is held. Background restore takes them
        // in the opposite order and would otherwise deadlock with an interactive login.
        return syncNow(appContext, preferRemote = true)
    }

    fun disconnect(context: Context) {
        val appContext = context.applicationContext
        val previousDeviceId = prefs(appContext).getString(KEY_DEVICE_ID, null)
        val active = runtime
        runtime = null
        selfNodeChangeSuppressor.disarm()
        if (active != null) {
            // ログアウト完了後に旧ランタイムを終了させる。実行中の同期が
            // 使っている場合は、その終了を待ってから閉じる。
            scope.launch {
                syncMutex.withLock {
                    runCatching { active.logout() }
                    active.close()
                }
            }
        }
        prefs(appContext).edit().clear().commit()
        previousDeviceId?.let { prefs(appContext).edit().putString(KEY_DEVICE_ID, it).commit() }
        CloudFileSyncWorker.cancel(appContext)
        PreNotificationSyncScheduler.cancel(appContext)
    }

    fun requestImmediateSync(context: Context) {
        val appContext = context.applicationContext
        markLocalDirty(appContext)
        scheduleImmediatePush(appContext)
    }

    /**
     * Requests a near-term two-way sync without declaring that local scheduler data changed.
     * Use this for lifecycle/side-effect triggers such as notification delivery. Marking the
     * database dirty here would incorrectly make an unrelated notification look like a local
     * data edit and could bias conflict resolution toward an unnecessary upload.
     */
    fun requestSync(context: Context) {
        val appContext = context.applicationContext
        if (!isConfigured(appContext)) return
        // enqueueImmediate が要求世代を記録するため、同期実行中に来ても
        // 終了後の追加実行で拾われる（プル要求の取りこぼし防止）。
        CloudFileSyncWorker.enqueueImmediate(appContext)
    }

    /** 手動同期。失敗しても自動で数回やり直し、最終結果の文言を返す。直前成功でも集約しない。 */
    suspend fun syncNow(context: Context, preferRemote: Boolean = false): String =
        syncWithRetry(context.applicationContext, "manual", preferRemote, force = true).message

    internal suspend fun syncForBackground(context: Context): CloudSyncExecutionResult =
        syncWithRetryInProcess(context.applicationContext)

    // WorkManager 側にも独自のバックオフがあるため、ここでの再試行は短く留める。
    private suspend fun syncWithRetryInProcess(context: Context): CloudSyncExecutionResult {
        var last: CloudSyncExecutionResult? = null
        for (attempt in 0 until CLOUD_SYNC_BACKGROUND_ATTEMPTS) {
            val result = executeSync(context, preferRemote = false)
            last = result
            if (result.disposition != CloudSyncDisposition.RETRY) return result
            if (attempt < CLOUD_SYNC_BACKGROUND_ATTEMPTS - 1) delay(cloudSyncRetryDelayMillis(attempt))
        }
        return last!!
    }

    private suspend fun executeSync(
        context: Context,
        preferRemote: Boolean,
        force: Boolean = false
    ): CloudSyncExecutionResult {
        val appContext = context.applicationContext
        beginSyncState()
        try {
            val result = try {
                executeSyncLocked(appContext, preferRemote, force)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // 想定外の例外でプロセスごと落とさず、再試行可能な失敗として扱う。
                failureResult(appContext, "同期中に予期しないエラーが発生しました", error)
            }
            if (result.recreateRuntime) {
                // 通信断などで壊れたMEGAセッションを使い回さず、次回は復元からやり直す。
                syncMutex.withLock { invalidateRuntime() }
            }
            return result
        } finally {
            endSyncState()
        }
    }

    private fun beginSyncState() {
        activeSyncCount.incrementAndGet()
        _state.update { it.copy(isSyncing = true) }
    }

    private fun endSyncState() {
        if (activeSyncCount.decrementAndGet() <= 0) {
            activeSyncCount.set(0)
            _state.update { it.copy(isSyncing = false) }
        }
    }

    private fun invalidateRuntime() {
        val active = runtime
        runtime = null
        runCatching { active?.close() }
    }

    /**
     * MEGAのノード変更通知。同期フォルダ／同期ファイルに関係する変更だけを
     * 即時同期の契機にし、自端末アップロードの自己発火は1回だけ吸収する。
     */
    private fun handleMegaNodeChanges(context: Context, changedNodeNames: List<String?>?) {
        if (!shouldReactToMegaNodeChanges(changedNodeNames, REMOTE_FOLDER_NAME, REMOTE_FILE_NAME)) {
            Log.i(TAG, "node change ignored: not related to sync file names=$changedNodeNames")
            return
        }
        if (selfNodeChangeSuppressor.consumeIfArmed(SystemClock.elapsedRealtime())) {
            Log.i(TAG, "node change ignored: own upload echo")
            return
        }
        CloudFileSyncWorker.enqueueImmediate(context.applicationContext)
    }

    private suspend fun executeSyncLocked(
        appContext: Context,
        preferRemote: Boolean,
        force: Boolean = false
    ): CloudSyncExecutionResult {
        return syncMutex.withLock {
            // ソフト同期とWorkManagerの二重実行の集約判定は syncMutex 内で行う。
            // 外で判定すると、同時開始した2実行が両方とも判定を通り、直列化後に
            // 両方ともフル同期してしまう。成功時刻を更新しないので、集約が
            // 繰り返されて窓が延びることはない。
            if (!preferRemote && isConfigured(appContext)) {
                val preferences = prefs(appContext)
                if (shouldSkipSyncAfterRecentSuccess(
                        nowMillis = System.currentTimeMillis(),
                        lastSuccessAtMillis = preferences.getLong(KEY_LAST_SUCCESS_AT, 0L),
                        localDirty = preferences.getBoolean(KEY_LOCAL_DIRTY, false),
                        requestGeneration = CloudFileSyncWorker.currentRequestGeneration(appContext),
                        generationAtLastSuccess = preferences.getLong(KEY_LAST_SUCCESS_GENERATION, -1L),
                        // 起動・復帰（syncSoon）と手動同期は force で集約を回避する。
                        // 集約が残るのはソフト同期とWorkManagerの二重実行など他経路のみ。
                        force = force
                    )
                ) {
                    Log.i(TAG, "sync skipped: already satisfied by recent success")
                    return@withLock CloudSyncExecutionResult(
                        CloudSyncDisposition.SUCCESS,
                        "MEGA同期済み"
                    )
                }
            }
            // 成功時に記録する要求世代は同期開始時点のものにする。完了時点の
            // 世代を記録すると、同期中に来たプル要求（相手端末の変更通知等）まで
            // 「満たされた」扱いになり、直前成功の集約で取りこぼす。
            val generationAtSyncStart = CloudFileSyncWorker.currentRequestGeneration(appContext)
            Log.i(TAG, "sync started preferRemote=$preferRemote")
            if (!isConfigured(appContext)) {
                return@withLock syncResult(
                    appContext,
                    CloudSyncDisposition.SUCCESS,
                    "MEGA同期は未設定です",
                    successGeneration = generationAtSyncStart
                )
            }
            val mega = try {
                ensureRuntime(appContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return@withLock failureResult(
                    appContext,
                    "MEGAセッションの復元に失敗しました",
                    error
                )
            }
            val preferences = prefs(appContext)
            val localDeviceId = deviceId(appContext)

            val folder = captureSyncFailure { mega.ensureFolder(REMOTE_FOLDER_NAME) }.getOrElse {
                return@withLock failureResult(appContext, "MEGA同期フォルダを開けません", it)
            }
            val remoteNode = captureSyncFailure {
                mega.getChild(folder, REMOTE_FILE_NAME)
            }.getOrElse {
                return@withLock failureResult(
                    appContext,
                    "MEGA上の同期ファイルを確認できません",
                    it
                )
            }
            val remoteText = if (remoteNode != null) {
                captureSyncFailure { mega.downloadText(remoteNode) }.getOrElse {
                    return@withLock failureResult(
                        appContext,
                        "MEGAから同期ファイルを取得できません",
                        it
                    )
                }
            } else {
                null
            }
            val remote = remoteText?.let(::parseCloudRemote)?.withoutIncompatibleSyncPayload()
            if (!remoteText.isNullOrBlank() && remote == null) {
                return@withLock syncResult(
                    appContext,
                    CloudSyncDisposition.PERMANENT_FAILURE,
                    if (isFutureCloudEnvelope(remoteText.orEmpty())) {
                        CLOUD_SYNC_UPDATE_REQUIRED_MESSAGE
                    } else {
                        "MEGA上の同期ファイル形式を読み取れません"
                    }
                )
            }

            val dirty = preferences.getBoolean(KEY_LOCAL_DIRTY, false)
            val dirtyAt = preferences.getLong(KEY_LOCAL_DIRTY_AT, 0L)
            val lastRemote = preferences.getLong(KEY_LAST_REMOTE_UPDATED_AT, 0L)
            val remoteChanged = remote != null &&
                remote.updatedAt > lastRemote &&
                remote.deviceId != localDeviceId
            val snapshotChoice = remote?.let {
                chooseCloudSnapshot(
                    localDirty = dirty,
                    localUpdatedAt = dirtyAt,
                    remoteUpdatedAt = it.updatedAt
                )
            }
            var mergedRemoteChanges = false
            var quarantinedLessonRows = 0
            if (!preferRemote && dirty && remoteChanged && remote.syncPayload != null) {
                val mergedPayload = captureSyncFailure {
                    val localPayload = repository(appContext)
                        .exportSyncPayload(includeSettings = true)
                    SyncPayloadCoordinator().buildMergedPayload(
                        localPayload = localPayload,
                        remotePayload = remote.syncPayload,
                        remoteDeviceId = remote.deviceId,
                        resolutions = emptyMap()
                    )
                }.getOrElse {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.PERMANENT_FAILURE,
                        "MEGA同期データの競合を解決できません: ${it.userMessage()}"
                    )
                }
                val applied = applyRemoteGuarded(appContext) {
                    repository(appContext)
                        .applySyncPayload(mergedPayload, acceptSettings = true)
                }
                if (applied.isFailure) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.PERMANENT_FAILURE,
                        "MEGA同期データの統合に失敗しました: ${applied.exceptionOrNull().userMessage()}"
                    )
                }
                val quarantined = applied.getOrNull() ?: 0
                quarantinedLessonRows += quarantined
                if (quarantined > 0) {
                    // 不正行は隔離し、既存ローカル行は保持されている（空は伝播しない）。
                    // この後のアップロードで保持した内容がリモートへ反映され、次回は再発しない。
                    Log.w(TAG, "quarantined $quarantined invalid lesson row(s) during merge")
                }
                // 受信したカレンダー判定（時程）を適用してから組み直す。
                CalendarScheduleAutoSwitch.checkToday(appContext)
                NotificationRebuildCoordinator.rebuild(appContext, "cloud_sync_merge")
                mergedRemoteChanges = true
                Log.i(TAG, "concurrent cloud edits merged by dataset metadata")
            }
            // 隔離プル後の再試行では、適用済みリモートを再プルせず保持内容を
            // アップロードする。preferRemote（ログイン時）でも、lastRemote が
            // 既にこのリモートを指し dirty の方が新しい場合は回復アップロードを優先する。
            val alreadyAppliedRemoteWithNewerDirty = remote != null && dirty &&
                remote.updatedAt <= lastRemote && dirtyAt > remote.updatedAt
            val shouldPull = remote != null && remote.payload.isNotBlank() && (
                (preferRemote && !alreadyAppliedRemoteWithNewerDirty) ||
                    (remoteChanged && !mergedRemoteChanges &&
                        snapshotChoice == CloudSnapshotChoice.REMOTE)
            )

            if (remote != null && dirty && remote.deviceId != localDeviceId) {
                Log.i(
                    TAG,
                    "snapshot conflict resolved choice=$snapshotChoice " +
                        "localUpdatedAt=$dirtyAt remoteUpdatedAt=${remote.updatedAt} " +
                        "lastRemoteUpdatedAt=$lastRemote"
                )
            }

            if (shouldPull) {
                val imported = applyRemoteGuarded(appContext) {
                    repository(appContext)
                        .importCloudSnapshot(remote.payload, remote.syncPayload)
                }
                if (imported.isFailure) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.PERMANENT_FAILURE,
                        "MEGA同期データの適用に失敗しました: ${imported.exceptionOrNull().userMessage()}"
                    )
                }
                val quarantinedOnPull = imported.getOrNull() ?: 0
                quarantinedLessonRows += quarantinedOnPull
                if (quarantinedOnPull > 0) {
                    Log.w(TAG, "quarantined $quarantinedOnPull invalid lesson row(s) during pull")
                }
                CalendarScheduleAutoSwitch.checkToday(appContext)
                NotificationRebuildCoordinator.rebuild(appContext, "cloud_sync_pull")
                val (stateStored, changedDuringPull) = synchronized(dirtyStateLock) {
                    val latestDirtyAt = preferences.getLong(KEY_LOCAL_DIRTY_AT, 0L)
                    val changed = latestDirtyAt != dirtyAt
                    val editor = preferences.edit().putLong(KEY_LAST_REMOTE_UPDATED_AT, remote.updatedAt)
                    if (!changed && quarantinedOnPull == 0) {
                        editor
                            .putBoolean(KEY_LOCAL_DIRTY, false)
                            .putLong(KEY_LOCAL_DIRTY_AT, 0L)
                    } else if (!changed && quarantinedOnPull > 0) {
                        // 隔離時は既存行を保持した状態がリモートと食い違う。
                        // 成功として確定せず dirty を立て、再同期で保持内容を
                        // アップロードしてリモートを回復させる（空の伝播防止）。
                        editor
                            .putBoolean(KEY_LOCAL_DIRTY, true)
                            .putLong(
                                KEY_LOCAL_DIRTY_AT,
                                nextCloudDirtyTimestamp(
                                    System.currentTimeMillis(),
                                    latestDirtyAt
                                )
                            )
                    }
                    editor.commit() to changed
                }
                if (!stateStored || changedDuringPull || quarantinedOnPull > 0) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.RETRY,
                        when {
                            !stateStored ->
                                "MEGAからの同期後、同期状態を端末へ保存できませんでした"
                            changedDuringPull ->
                                "同期中に新しい変更を検出したため再同期します"
                            else ->
                                "不正な時間割行${quarantinedOnPull}件を隔離し既存データを" +
                                    "保持しました。再同期して回復します"
                        }
                    )
                }
                return@withLock syncResult(
                    appContext,
                    CloudSyncDisposition.SUCCESS,
                    "MEGAから同期しました",
                    successGeneration = generationAtSyncStart
                )
            }

            if (remote == null || dirty || mergedRemoteChanges) {
                val payloads = captureSyncFailure {
                    val repository = repository(appContext)
                    JSONObject(repository.exportAllData(forSync = true)) to
                        repository.exportSyncPayload(includeSettings = true)
                }.getOrElse {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.PERMANENT_FAILURE,
                        "同期データの作成に失敗しました: ${it.userMessage()}"
                    )
                }
                if (remote != null) {
                    // 無効化カテゴリは相手のクラウドコピーを引き継ぎ、消さない。
                    carryForwardDisabledDatasets(
                        localPayload = payloads.first,
                        localSyncPayload = payloads.second,
                        remotePayload = remote.payload,
                        remoteSyncPayload = remote.syncPayload,
                        disabledDatasetKeys = SyncCategory.entries
                            .filter { !SyncCategoryPreferences.isEnabled(appContext, it) }
                            .flatMap { it.datasetKeys }
                            .toSet(),
                    )
                }
                if (remote != null && isSameSyncEnvelopeContent(
                        localPayload = payloads.first,
                        localSyncPayload = payloads.second,
                        remotePayload = remote.payload,
                        remoteSyncPayload = remote.syncPayload,
                    )
                ) {
                    // 内容がリモートと同一なら送らない。取り込み直後の誤dirtyや
                    // マージ結果が同一の場合に再アップロードすると、相手端末が
                    // プルして同じ理由で送り返す無限ピンポンになる。
                    // スナップショットだけでなく syncPayload（メタ時刻・
                    // データセット）も比較し、そちらだけ違う場合は送る。
                    val (stateStored, changedDuringCheck) = synchronized(dirtyStateLock) {
                        val latestDirtyAt = preferences.getLong(KEY_LOCAL_DIRTY_AT, 0L)
                        val changed = latestDirtyAt != dirtyAt
                        val editor = preferences.edit()
                            .putLong(KEY_LAST_REMOTE_UPDATED_AT, remote.updatedAt)
                        if (!changed) {
                            editor
                                .putBoolean(KEY_LOCAL_DIRTY, false)
                                .putLong(KEY_LOCAL_DIRTY_AT, 0L)
                        }
                        editor.commit() to changed
                    }
                    if (!stateStored || changedDuringCheck) {
                        return@withLock syncResult(
                            appContext,
                            CloudSyncDisposition.RETRY,
                            "同期中に新しい変更を検出したため再同期します"
                        )
                    }
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.SUCCESS,
                        "MEGA同期済み",
                        successGeneration = generationAtSyncStart
                    )
                }
                val updatedAt = maxOf(System.currentTimeMillis(), (remote?.updatedAt ?: 0L) + 1L)
                val commitId = UUID.randomUUID().toString()
                val envelope = buildCloudEnvelope(
                    updatedAt = updatedAt,
                    deviceId = localDeviceId,
                    commitId = commitId,
                    payload = payloads.first,
                    syncPayload = payloads.second
                )
                // 自端末アップロードで発火するノード変更通知を自己発火として吸収する。
                selfNodeChangeSuppressor.armUntil(
                    SystemClock.elapsedRealtime() + SELF_NODE_CHANGE_SUPPRESS_IN_FLIGHT_MS
                )
                val uploaded = captureSyncFailure {
                    mega.uploadText(folder, REMOTE_FILE_NAME, envelope)
                }
                if (uploaded.isFailure) {
                    // 吸収した通知が相手端末の変更だった場合に備え、再同期を積む。
                    // 失敗時は自己発火通知が来ないことがあり、そのままでは取りこぼす。
                    if (selfNodeChangeSuppressor.disarmAndWasConsumed()) {
                        CloudFileSyncWorker.enqueueImmediate(appContext)
                    }
                    return@withLock failureResult(
                        appContext,
                        "MEGAへのアップロードに失敗しました",
                        uploaded.exceptionOrNull()
                    )
                }
                val verified = captureSyncFailure {
                    val uploadedNode = mega.getChild(folder, REMOTE_FILE_NAME)
                        ?: error("アップロードした同期ファイルが見つかりません")
                    val uploadedText = mega.downloadText(uploadedNode)
                    val uploadedRemote = parseCloudRemote(uploadedText) ?: run {
                        if (isFutureCloudEnvelope(uploadedText)) {
                            throw CloudSyncPermanentException(CLOUD_SYNC_UPDATE_REQUIRED_MESSAGE)
                        }
                        error("アップロードした同期ファイルの検証に失敗しました")
                    }
                    check(uploadedRemote.commitId == commitId) {
                        "別端末の更新と競合したため、再同期が必要です"
                    }
                }
                if (verified.isFailure) {
                    if (selfNodeChangeSuppressor.disarmAndWasConsumed()) {
                        CloudFileSyncWorker.enqueueImmediate(appContext)
                    }
                    return@withLock failureResult(
                        appContext,
                        "MEGAへのアップロードを確認できません",
                        verified.exceptionOrNull()
                    )
                }
                // 自己発火通知がまだ届いていなければ、完了直後の短い窓だけ吸収する。
                // 既に吸収済みなら再武装しない（相手端末の変更を食わないため）。
                selfNodeChangeSuppressor.shortenUntil(
                    SystemClock.elapsedRealtime() + SELF_NODE_CHANGE_SUPPRESS_AFTER_UPLOAD_MS
                )
                val (stateStored, changedDuringUpload) = synchronized(dirtyStateLock) {
                    val latestDirtyAt = preferences.getLong(KEY_LOCAL_DIRTY_AT, 0L)
                    val changed = latestDirtyAt != dirtyAt
                    val stateEditor = preferences.edit()
                        .putLong(KEY_LAST_REMOTE_UPDATED_AT, updatedAt)
                    if (!changed) {
                        stateEditor
                            .putBoolean(KEY_LOCAL_DIRTY, false)
                            .putLong(KEY_LOCAL_DIRTY_AT, 0L)
                    }
                    stateEditor.commit() to changed
                }
                if (!stateStored) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.RETRY,
                        "MEGAへの同期後、同期状態を端末へ保存できませんでした"
                    )
                }
                if (changedDuringUpload) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.RETRY,
                        "同期中に新しい変更を検出したため再同期します"
                    )
                }
                return@withLock syncResult(
                    appContext,
                    CloudSyncDisposition.SUCCESS,
                    if (quarantinedLessonRows > 0) {
                        "MEGAへ同期しました（不正な時間割行${quarantinedLessonRows}件を" +
                            "隔離し、既存データを保持しました）"
                    } else {
                        "MEGAへ同期しました"
                    },
                    successGeneration = generationAtSyncStart
                )
            }

            if (remote.updatedAt > lastRemote) {
                if (!preferences.edit().putLong(KEY_LAST_REMOTE_UPDATED_AT, remote.updatedAt).commit()) {
                    return@withLock syncResult(
                        appContext,
                        CloudSyncDisposition.RETRY,
                        "同期状態を端末へ保存できませんでした"
                    )
                }
            }
            syncResult(
                appContext,
                CloudSyncDisposition.SUCCESS,
                "MEGA同期済み",
                successGeneration = generationAtSyncStart
            )
        }
    }

    private suspend fun ensureRuntime(context: Context): MegaRuntime {
        runtime?.let { return it }
        return runtimeMutex.withLock {
            runtime?.let { return@withLock it }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                throw CloudSyncPermanentException("MEGA同期はAndroid 9以降で利用できます")
            }
            if (!sdkAvailable()) {
                throw CloudSyncPermanentException("MEGA SDKがアプリに組み込まれていません")
            }
            val session = prefs(context).getString(KEY_SESSION, null)?.takeIf { it.isNotBlank() }
                ?: throw CloudSyncPermanentException("MEGA同期は未設定です")
            var createdRuntime: MegaRuntime? = null
            val createdResult = try {
                captureSyncFailure {
                    MegaRuntime(context).also { api ->
                        createdRuntime = api
                        api.fastLogin(session)
                        api.fetchNodes()
                        api.observeNodeChanges { changedNodeNames ->
                            handleMegaNodeChanges(context, changedNodeNames)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                // 復元に失敗したインスタンスを残さない（再試行のたびに増えるため）。
                createdRuntime?.close()
                throw cancelled
            }
            val created = createdResult.getOrElse { error ->
                createdRuntime?.close()
                if (error is TimeoutCancellationException) {
                    // CancellationException のまま投げると同期全体が「キャンセル」扱いになり再試行されない。
                    throw java.io.IOException("MEGAへの接続がタイムアウトしました", error)
                }
                val megaError = error as? MegaOperationException
                // セッション復元そのものの -15/-9 はセッション無効で再ログインが要る。
                // 復元後の fetchNodes の -9 は一時的障害として再試行に回す。
                if (megaError?.operation == MegaOperation.SESSION_RESTORE &&
                    (megaError.code == -15 || megaError.code == -9)
                ) {
                    throw CloudSyncPermanentException(
                        "MEGAセッションの有効期限が切れました。再ログインしてください",
                        error
                    )
                }
                throw error
            }
            runtime = created
            created
        }
    }

    /**
     * リモート適用中のDB書き込みをローカル変更と誤認しないためのガード。
     * InvalidationTracker の通知はコミット後に非同期配送されるため、適用直後に
     * ガードを解くと遅れた通知がすり抜けて誤dirtyになる。保留中の通知を
     * refreshVersionsSync で排出してから解く。
     */
    private suspend fun <T> applyRemoteGuarded(
        context: Context,
        block: suspend () -> T
    ): Result<T> = captureSyncFailure { suppressLocalDirtyDuring(context, block) }

    /**
     * ブロック内のDB書き込みをローカル変更と誤認させない。
     * リモート判定の適用（時程settings書き込み）や自動切替そのものが
     * dirty化して送り返すピンポンを防ぐ。保留中の無効化通知は排出してから解く。
     */
    @SuppressLint("RestrictedApi") // 誤dirty防止に保留中の無効化通知を排出する
    internal suspend fun <T> suppressLocalDirtyDuring(
        context: Context,
        block: suspend () -> T
    ): T {
        // 参照カウント方式: 並行する抑止区間が重なっても、先に終わった側が
        // 他方のガードまで解いてしまわない。
        suppressDirtyDepth.incrementAndGet()
        try {
            return block()
        } finally {
            runCatching {
                AppDatabase.getInstance(context).invalidationTracker.refreshVersionsSync()
            }
            suppressDirtyDepth.decrementAndGet()
        }
    }

    private fun registerDatabaseObserver(context: Context) {
        // Application / MainActivity / ログイン完了から並行に呼ばれても二重登録しない。
        synchronized(databaseObserverLock) {
            if (databaseObserver != null) return
            registerDatabaseObserverLocked(context)
        }
    }

    private fun registerDatabaseObserverLocked(context: Context) {
        val db = AppDatabase.getInstance(context)
        val observer = object : InvalidationTracker.Observer(watchedTables) {
            override fun onInvalidated(tables: Set<String>) {
                if (suppressDirtyDepth.get() > 0) return
                // 無効化カテゴリだけの変更では dirty 化しない（送る内容が無いため）。
                val categories = tables.mapNotNull { table ->
                    when (table) {
                        "settings" -> SyncCategory.SETTINGS
                        "day_types" -> SyncCategory.DAY_TYPES
                        "long_breaks" -> SyncCategory.LONG_BREAKS
                        "lessons" -> SyncCategory.TIMETABLE
                        "cancelled_lessons", "changed_lessons" -> SyncCategory.LESSON_CHANGES
                        "lesson_notes" -> SyncCategory.LESSON_NOTES
                        "exam_day_schedules", "exam_lessons" -> SyncCategory.EXAM_TIMETABLES
                        "lesson_notification_exclusions" -> SyncCategory.NOTIFICATION_EXCLUSIONS
                        "tasks" -> SyncCategory.TASKS
                        "plans" -> SyncCategory.PLANS
                        else -> null
                    }
                }
                if (categories.isNotEmpty() &&
                    categories.none { SyncCategoryPreferences.isEnabled(context, it) }
                ) {
                    return
                }
                markLocalDirty(context)
                scheduleImmediatePush(context)
            }
        }
        db.invalidationTracker.addObserver(observer)
        databaseObserver = observer
    }

    private fun markLocalDirty(context: Context) {
        if (!isConfigured(context)) return
        val preferences = prefs(context)
        val stored = synchronized(dirtyStateLock) {
            val previousDirtyAt = preferences.getLong(KEY_LOCAL_DIRTY_AT, 0L)
            val dirtyAt = nextCloudDirtyTimestamp(System.currentTimeMillis(), previousDirtyAt)
            preferences.edit()
                .putBoolean(KEY_LOCAL_DIRTY, true)
                .putLong(KEY_LOCAL_DIRTY_AT, dirtyAt)
                .commit()
        }
        if (!stored) Log.w(TAG, "local dirty state could not be persisted")
    }

    /**
     * ローカル変更後の自動同期。WorkManager の実行待ち（expedited枠・Doze）に依存せず、
     * 短い集約待ちの後にアプリ内で同期する。プロセス終了に備えたWork投入は間引いて
     * APPENDチェーンが変更のたびに伸びるのを防ぐ（dirty フラグは永続化済みで、
     * 間引いた分はアプリ内同期・定期同期が拾う）。
     */
    private fun scheduleImmediatePush(context: Context) {
        if (!isConfigured(context)) return
        val appContext = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        val lastEnqueue = lastImmediateWorkerEnqueueElapsed.get()
        if (lastEnqueue < 0L || now - lastEnqueue >= IMMEDIATE_WORKER_ENQUEUE_MIN_INTERVAL_MS) {
            if (lastImmediateWorkerEnqueueElapsed.compareAndSet(lastEnqueue, now)) {
                CloudFileSyncWorker.enqueueImmediate(appContext)
            }
        }
        synchronized(changeSyncLock) {
            changeSyncJob?.cancel()
            changeSyncJob = scope.launch {
                delay(CHANGE_SYNC_DEBOUNCE_MS)
                launchSoftSync(appContext, "local_change")
            }
        }
    }

    private fun repository(context: Context): SchedulerRepository = SchedulerRepository(
        AppDatabase.getInstance(context),
        UiDesignPreferences(context),
        context.applicationContext
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun deviceId(context: Context): String {
        val preferences = prefs(context)
        return preferences.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            check(preferences.edit().putString(KEY_DEVICE_ID, it).commit()) {
                "MEGA同期の端末IDを保存できませんでした"
            }
        }
    }

    private fun failureResult(
        context: Context,
        prefix: String,
        error: Throwable?
    ): CloudSyncExecutionResult {
        val unwrapped = error.unwrapReflectionException()
        val disposition = when (unwrapped) {
            is CloudSyncPermanentException -> CloudSyncDisposition.PERMANENT_FAILURE
            is MegaOperationException ->
                cloudSyncDispositionForMegaError(unwrapped.code, unwrapped.operation)
            else -> CloudSyncDisposition.RETRY
        }
        val message = if (unwrapped is CloudSyncPermanentException) {
            unwrapped.message.orEmpty().ifBlank { prefix }
        } else {
            "$prefix: ${unwrapped.userMessage()}"
        }
        return syncResult(
            context,
            disposition,
            message,
            recreateRuntime = disposition == CloudSyncDisposition.RETRY
        )
    }

    private fun syncResult(
        context: Context,
        disposition: CloudSyncDisposition,
        message: String,
        recreateRuntime: Boolean = false,
        successGeneration: Long? = null
    ): CloudSyncExecutionResult {
        setStatus(context, message)
        if (disposition == CloudSyncDisposition.SUCCESS) {
            val now = System.currentTimeMillis()
            // 直前成功による二重実行の集約判定用に、同期開始時点の要求世代を残す。
            // 完了時点の世代を使うと同期中に来た要求まで満たされた扱いになる。
            // 開始世代が不明な成功では -1 を記録して集約を無効化する（安全側）。
            // プロセス終了後でも再確認できるよう commit する。
            if (!prefs(context).edit()
                    .putLong(KEY_LAST_SUCCESS_AT, now)
                    .putLong(KEY_LAST_SUCCESS_GENERATION, successGeneration ?: -1L)
                    .commit()
            ) {
                Log.w(TAG, "sync success state could not be persisted")
            }
            lastSuccessElapsed.set(SystemClock.elapsedRealtime())
            _state.update { it.copy(lastSuccessAt = now, message = message, lastFailed = false) }
        } else {
            _state.update { it.copy(message = message, lastFailed = true) }
        }
        if (disposition == CloudSyncDisposition.SUCCESS) {
            Log.i(TAG, "sync completed disposition=$disposition message=$message")
        } else {
            Log.w(TAG, "sync completed disposition=$disposition message=$message")
        }
        return CloudSyncExecutionResult(disposition, message, recreateRuntime)
    }

    private fun setStatus(context: Context, value: String): String {
        if (!prefs(context).edit().putString(KEY_LAST_STATUS, value).commit()) {
            Log.w(TAG, "sync status could not be persisted")
        }
        return value
    }

}

private class MegaRuntime(
    private val context: Context
) {
    private val apiClass = Class.forName("nz.mega.sdk.MegaApiAndroid")
    private val requestListenerClass = Class.forName("nz.mega.sdk.MegaRequestListenerInterface")
    private val transferListenerClass = Class.forName("nz.mega.sdk.MegaTransferListenerInterface")
    private val globalListenerClass = Class.forName("nz.mega.sdk.MegaGlobalListenerInterface")
    private val api: Any
    private var globalListener: Any? = null

    /** 終了済みか。終了後のAPI呼び出しと二重終了を防ぐ。 */
    private val closed = AtomicBoolean(false)

    /** API呼び出しと終了処理（ネイティブ破棄）を直列化する。 */
    private val apiLock = Any()

    /** 進行中のリスナ。終了時にSDK側の登録も外す（静的集合に残さない）。 */
    private val activeRequestListeners: MutableSet<Any> = ConcurrentHashMap.newKeySet()
    private val activeTransferListeners: MutableSet<Any> = ConcurrentHashMap.newKeySet()

    init {
        val cache = File(context.filesDir, "mega-sdk-cache").apply { mkdirs() }
        api = apiClass
            .getConstructor(String::class.java, String::class.java, String::class.java)
            // MEGA SDK v10.19.0 keeps this legacy constructor argument but ignores it.
            .newInstance("", "NITTC-Scheduler/MEGA-Sync", cache.absolutePath)
    }

    suspend fun login(email: String, password: String, pin: String?) {
        val result = if (pin.isNullOrBlank()) {
            request("login", email, password)
        } else {
            request("multiFactorAuthLogin", email, password, pin)
        }
        result.requireOk(MegaOperation.LOGIN, "ログイン")
    }

    suspend fun fastLogin(session: String) {
        request("fastLogin", session).requireOk(MegaOperation.SESSION_RESTORE, "セッション復元")
    }

    suspend fun fetchNodes() {
        request("fetchNodes").requireOk(MegaOperation.FETCH_NODES, "ファイル一覧取得")
    }

    fun dumpSession(): String =
        invokeApi("dumpSession") as? String ?: ""

    suspend fun ensureFolder(name: String): Any {
        val root = invokeApi("getRootNode")
            ?: throw IllegalStateException("MEGAルートフォルダを取得できません")
        getChild(root, name)?.let { return it }
        val result = request("createFolder", name, root).also { it.requireOk(MegaOperation.CREATE_FOLDER, "同期フォルダ作成") }
        val handle = result.request?.let { invokeOn(it, "getNodeHandle") as? Number }?.toLong() ?: -1L
        if (handle != -1L) {
            invokeApi("getNodeByHandle", handle)?.let { return it }
        }
        return getChild(root, name)
            ?: throw IllegalStateException("作成したMEGA同期フォルダを取得できません")
    }

    fun getChild(parent: Any, name: String): Any? =
        invokeApi("getChildNode", parent, name)

    suspend fun uploadText(parent: Any, fileName: String, text: String) {
        val dir = File(context.cacheDir, "mega-sync-upload").apply { mkdirs() }
        val file = File(dir, fileName)
        file.writeText(text)
        try {
            transfer("startUpload", file.absolutePath, parent, fileName, -1L, null, false, false, null).requireOk(MegaOperation.UPLOAD, "アップロード")
        } finally {
            runCatching { file.delete() }
        }
    }

    suspend fun downloadText(node: Any): String {
        val dir = File(context.cacheDir, "mega-sync-download-${UUID.randomUUID()}").apply { mkdirs() }
        val nodeName = (invokeOn(node, "getName") as? String).orEmpty().ifBlank { "scheduler-sync.json" }
        val destination = File(dir, nodeName)
        return try {
            transfer("startDownload", node, destination.absolutePath, null, null, false, null, 5, 1).requireOk(MegaOperation.DOWNLOAD, "ダウンロード")
            destination.readText()
        } finally {
            runCatching { dir.deleteRecursively() }
        }
    }

    /**
     * ノード変更を監視する。コールバックには変更ノード名の一覧を渡す
     * （範囲不明・ツリー全体の更新では null）。絞り込みは呼び出し側で行う。
     */
    fun observeNodeChanges(onChanged: (List<String?>?) -> Unit) {
        if (globalListener != null) return
        val listener = Proxy.newProxyInstance(
            globalListenerClass.classLoader,
            arrayOf(globalListenerClass)
        ) { proxy, method, args ->
            when (method.name) {
                "onNodesUpdate" -> if (!closed.get()) {
                    val nodeList = args?.getOrNull(1) as? List<*>
                    onChanged(
                        nodeList?.map { node ->
                            node?.let {
                                runCatching { invokeOn(it, "getName") as? String }.getOrNull()
                            }
                        }
                    )
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                "toString" -> "NittcMegaGlobalListener"
            }
            defaultReturn(method.returnType)
        }
        invokeApi("addGlobalListener", listener)
        globalListener = listener
    }

    suspend fun logout() {
        if (closed.get()) return
        runCatching { request("logout").requireOk(MegaOperation.LOGOUT, "ログアウト") }
    }

    /**
     * このランタイムを終了させる。リスナ登録を外したうえで、ネイティブ側の
     * インスタンス（通信スレッド等）も破棄する。再作成のたびに旧インスタンスを
     * 残すと、同じキャッシュを共有するクライアントが増え続けて不安定になる。
     * 保存済みセッションは無効化しないため、次回は fastLogin で復元できる。
     */
    fun close() {
        synchronized(apiLock) {
            if (!closed.compareAndSet(false, true)) return
            globalListener?.let { listener ->
                runCatching { invokeCompatible(api, "removeGlobalListener", arrayOf(listener)) }
            }
            globalListener = null
            activeRequestListeners.forEach { listener ->
                runCatching { invokeCompatible(api, "removeRequestListener", arrayOf(listener)) }
            }
            activeRequestListeners.clear()
            activeTransferListeners.forEach { listener ->
                runCatching { invokeCompatible(api, "removeTransferListener", arrayOf(listener)) }
            }
            activeTransferListeners.clear()
            terminateNativeInstance()
        }
    }

    /**
     * MegaApiJava には公開の破棄APIが無く、内部の SWIG MegaApi が finalize まで
     * 生き残る。内部インスタンスの delete() を呼んで確定的に終了させる。
     * 取得できない場合は localLogout()（セッションを無効化しないローカル終了）に落とす。
     */
    private fun terminateNativeInstance() {
        val deleted = runCatching {
            var type: Class<*>? = api.javaClass
            var field: java.lang.reflect.Field? = null
            while (type != null && field == null) {
                field = runCatching { type.getDeclaredField("megaApi") }.getOrNull()
                type = type.superclass
            }
            val nativeApi = field?.apply { isAccessible = true }?.get(api)
                ?: error("MEGA内部インスタンスを取得できません")
            nativeApi.javaClass.getDeclaredMethod("delete")
                .apply { isAccessible = true }
                .invoke(nativeApi)
            true
        }.getOrDefault(false)
        if (!deleted) {
            val loggedOut = runCatching {
                invokeCompatible(api, "localLogout", emptyArray<Any?>())
                true
            }.getOrDefault(false)
            if (!loggedOut) {
                Log.w("MegaSync", "failed to terminate MEGA runtime instance")
            }
        }
    }

    private suspend fun request(methodName: String, vararg args: Any?): RequestResult =
        withTimeout(60_000L) {
            val deferred = CompletableDeferred<RequestResult>()
            val listener = Proxy.newProxyInstance(
                requestListenerClass.classLoader,
                arrayOf(requestListenerClass)
            ) { proxy, method, callbackArgs ->
                when (method.name) {
                    "onRequestFinish" -> {
                        val request = callbackArgs?.getOrNull(1)
                        val error = callbackArgs?.getOrNull(2)
                        deferred.complete(
                            RequestResult(
                                code = error?.let { (invokeOn(it, "getErrorCode") as? Number)?.toInt() } ?: -1,
                                message = error?.let { invokeOn(it, "getErrorString") as? String },
                                request = request
                            )
                        )
                    }
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                    "equals" -> return@newProxyInstance proxy === callbackArgs?.getOrNull(0)
                    "toString" -> return@newProxyInstance "NittcMegaRequestListener"
                }
                defaultReturn(method.returnType)
            }
            activeRequestListeners.add(listener)
            try {
                invokeApi(methodName, *args, listener)
                deferred.await()
            } finally {
                // タイムアウト時もSDK側の登録を残さない（静的集合に溜まるため）。
                activeRequestListeners.remove(listener)
                synchronized(apiLock) {
                    if (!closed.get()) {
                        runCatching {
                            invokeCompatible(api, "removeRequestListener", arrayOf(listener))
                        }
                    }
                }
            }
        }

    private suspend fun transfer(methodName: String, vararg args: Any?): TransferResult =
        withTimeout(120_000L) {
            val deferred = CompletableDeferred<TransferResult>()
            val listener = Proxy.newProxyInstance(
                transferListenerClass.classLoader,
                arrayOf(transferListenerClass)
            ) { proxy, method, callbackArgs ->
                when (method.name) {
                    "onTransferFinish" -> {
                        val error = callbackArgs?.getOrNull(2)
                        deferred.complete(
                            TransferResult(
                                code = error?.let { (invokeOn(it, "getErrorCode") as? Number)?.toInt() } ?: -1,
                                message = error?.let { invokeOn(it, "getErrorString") as? String }
                            )
                        )
                    }
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                    "equals" -> return@newProxyInstance proxy === callbackArgs?.getOrNull(0)
                    "toString" -> return@newProxyInstance "NittcMegaTransferListener"
                }
                defaultReturn(method.returnType)
            }
            activeTransferListeners.add(listener)
            try {
                invokeApi(methodName, *args, listener)
                deferred.await()
            } finally {
                activeTransferListeners.remove(listener)
                synchronized(apiLock) {
                    if (!closed.get()) {
                        runCatching {
                            invokeCompatible(api, "removeTransferListener", arrayOf(listener))
                        }
                    }
                }
            }
        }

    private fun invokeApi(name: String, vararg args: Any?): Any? =
        synchronized(apiLock) {
            check(!closed.get()) { "MEGAランタイムは終了済みです" }
            invokeCompatible(api, name, args)
        }

    private fun invokeOn(target: Any, name: String, vararg args: Any?): Any? =
        invokeCompatible(target, name, args)

    private fun invokeCompatible(target: Any, name: String, args: Array<out Any?>): Any? {
        val methods = target.javaClass.methods.filter { it.name == name && it.parameterTypes.size == args.size }
        val method = methods.firstOrNull { candidate ->
            candidate.parameterTypes.zip(args).all { (parameter, argument) ->
                argument == null && !parameter.isPrimitive ||
                    argument != null && boxed(parameter).isAssignableFrom(argument.javaClass)
            }
        } ?: throw NoSuchMethodException(
            "${target.javaClass.name}.$name(${args.joinToString { it?.javaClass?.simpleName ?: "null" }})"
        )
        return method.invoke(target, *args)
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        else -> type
    }

    private data class RequestResult(
        val code: Int,
        val message: String?,
        val request: Any?
    ) {
        fun requireOk(operation: MegaOperation, label: String) {
            if (code != 0) {
                throw MegaOperationException(code, operation, "$label: ${message ?: "MEGA error $code"}")
            }
        }
    }

    private data class TransferResult(
        val code: Int,
        val message: String?
    ) {
        fun requireOk(operation: MegaOperation, label: String) {
            if (code != 0) {
                throw MegaOperationException(code, operation, "$label: ${message ?: "MEGA error $code"}")
            }
        }
    }
}

private class MegaOperationException(
    val code: Int,
    val operation: MegaOperation,
    message: String
) : IllegalStateException(message)

private class CloudSyncPermanentException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

private suspend inline fun <T> captureSyncFailure(
    crossinline block: suspend () -> T
): Result<T> = try {
    Result.success(block())
} catch (timeout: TimeoutCancellationException) {
    // withTimeout の期限切れは CancellationException の一種だが、同期の失敗として再試行対象にする。
    Result.failure(timeout)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

private fun Throwable?.unwrapReflectionException(): Throwable? {
    var current = this
    while (current is java.lang.reflect.InvocationTargetException && current.targetException != null) {
        current = current.targetException
    }
    return current
}

private fun defaultReturn(type: Class<*>): Any? = when (type) {
    java.lang.Boolean.TYPE -> false
    java.lang.Byte.TYPE -> 0.toByte()
    java.lang.Short.TYPE -> 0.toShort()
    java.lang.Integer.TYPE -> 0
    java.lang.Long.TYPE -> 0L
    java.lang.Float.TYPE -> 0f
    java.lang.Double.TYPE -> 0.0
    java.lang.Character.TYPE -> '\u0000'
    else -> null
}

private fun Throwable?.userMessage(): String {
    if (this == null) return "不明なエラー"
    val target = unwrapReflectionException() ?: this
    if (target is TimeoutCancellationException) return "通信がタイムアウトしました"
    return target.message?.takeIf { it.isNotBlank() } ?: target.javaClass.simpleName
}
