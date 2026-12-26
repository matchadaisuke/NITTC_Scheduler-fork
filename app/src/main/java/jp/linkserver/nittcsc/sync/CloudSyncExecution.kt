package jp.linkserver.nittcsc.sync

import jp.linkserver.nittcsc.data.CURRENT_SYNC_PROTOCOL_VERSION
import jp.linkserver.nittcsc.data.syncProtocolVersionOrLegacy
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class CloudSyncDisposition {
    SUCCESS,
    RETRY,
    PERMANENT_FAILURE
}

internal data class CloudSyncExecutionResult(
    val disposition: CloudSyncDisposition,
    val message: String,
    /** 通信断などでMEGAセッションが壊れた可能性があり、次回は再接続からやり直すべき場合 true。 */
    val recreateRuntime: Boolean = false
)

/** UIへ公開する同期状態。 */
data class CloudSyncState(
    val isSyncing: Boolean = false,
    /** 最後に同期が成功した時刻（epoch millis）。未成功は 0。 */
    val lastSuccessAt: Long = 0L,
    val message: String = "",
    val lastFailed: Boolean = false
)

/** アプリ内（プロセス内）での再試行回数。手動・起動・復帰・終了時の同期で使う。 */
internal const val CLOUD_SYNC_IN_PROCESS_MAX_ATTEMPTS = 4

/** WorkManager 内での再試行回数（WorkManager自身のバックオフと二重になるため短め）。 */
internal const val CLOUD_SYNC_BACKGROUND_ATTEMPTS = 2

/** 失敗 [attempt]（0始まり）回目の後に待つ時間。2秒→5秒→12秒→以降は20秒。 */
internal fun cloudSyncRetryDelayMillis(attempt: Int): Long = when {
    attempt <= 0 -> 2_000L
    attempt == 1 -> 5_000L
    attempt == 2 -> 12_000L
    else -> 20_000L
}

internal const val CLOUD_SYNC_MAX_RETRY_COUNT = 5

internal fun shouldRetryCloudSync(runAttemptCount: Int): Boolean =
    runAttemptCount < CLOUD_SYNC_MAX_RETRY_COUNT

/** 通知の何分前に同期を確認するか。通知時刻そのものは同期待ちで遅らせない。 */
internal const val PRE_NOTIFICATION_SYNC_LEAD_MS = 5 * 60_000L

/** 変更入力後の自動同期までの集約待ち。連続保存を1回の同期にまとめる。 */
internal const val CHANGE_SYNC_DEBOUNCE_MS = 1_500L

/**
 * 通知 [triggerAtMillis] に対する事前同期時刻。リード時間を過ぎていたら null
 * （その通知は定刻の syncAlongsideNotification に任せ、即時アラームの連鎖を作らない）。
 */
internal fun preNotificationSyncAt(
    triggerAtMillis: Long,
    nowMillis: Long,
    leadMs: Long = PRE_NOTIFICATION_SYNC_LEAD_MS
): Long? {
    val candidate = triggerAtMillis - leadMs
    return if (candidate > nowMillis) candidate else null
}

/** 事前同期アラームは最直近の1件だけ保持する。既存が過去か、候補の方が早いときだけ置き換える。 */
internal fun shouldReplacePreNotificationSync(
    existingAtMillis: Long,
    candidateAtMillis: Long,
    nowMillis: Long
): Boolean = candidateAtMillis > nowMillis &&
    (existingAtMillis <= nowMillis || candidateAtMillis < existingAtMillis)

/**
 * 即時同期Workは KEEP で集約する（実行時に最新状態を読むため、待機中の1件で足りる）。
 * ただし実行中に生じたローカル変更（dirty残存）はそのWorkでは送れていないので、
 * 成功直後に限り追加で1回だけ積む。RETRY はWork自身のバックオフ再試行が担う。
 */
internal fun shouldEnqueueSyncFollowUp(
    disposition: CloudSyncDisposition,
    localDirty: Boolean
): Boolean = disposition == CloudSyncDisposition.SUCCESS && localDirty

/** 直前の成功で二重実行（ソフト同期＋WorkManager）を集約してよい時間。 */
internal const val CLOUD_SYNC_RECENT_SUCCESS_SKIP_MS = 60_000L

/**
 * 同じトリガでソフト同期とWorkManagerが両方走ったとき、後から来た方を
 * 直前の成功で集約してよいか。
 *
 * - 成功後に新たな同期要求が来ていたら（要求世代が進んでいたら）集約しない。
 *   その要求は直前の成功では満たされていない（例: 成功後に届いた相手端末の変更）。
 * - 未送信のローカル変更（dirty）がある場合と、手動同期など [force] の場合は集約しない。
 * - [generationAtLastSuccess] が負値（この記録が無い旧データ）の場合は集約しない。
 * - 壁時計が巻き戻って成功時刻が未来に見える場合も集約しない（安全側）。
 */
internal fun shouldSkipSyncAfterRecentSuccess(
    nowMillis: Long,
    lastSuccessAtMillis: Long,
    localDirty: Boolean,
    requestGeneration: Long,
    generationAtLastSuccess: Long,
    force: Boolean = false,
    windowMs: Long = CLOUD_SYNC_RECENT_SUCCESS_SKIP_MS
): Boolean {
    if (force || localDirty) return false
    if (lastSuccessAtMillis <= 0L || generationAtLastSuccess < 0L) return false
    val ageMillis = nowMillis - lastSuccessAtMillis
    if (ageMillis < 0L || ageMillis >= windowMs) return false
    return requestGeneration <= generationAtLastSuccess
}

/**
 * MEGAのノード変更通知に反応すべきか。同期フォルダ／同期ファイルに関係する
 * 変更だけに絞り、無関係なファイル操作で同期を起こさない。
 * [changedNodeNames] が null（変更範囲不明・ツリー全体の更新）の場合は安全側で反応する。
 */
internal fun shouldReactToMegaNodeChanges(
    changedNodeNames: List<String?>?,
    syncFolderName: String,
    syncFileName: String
): Boolean = changedNodeNames == null ||
    changedNodeNames.any { it == syncFolderName || it == syncFileName }

/**
 * 自端末のアップロードで発火するノード変更通知を1回だけ吸収するための抑止。
 * アップロード開始前に [armUntil] し、期限内に来た最初の通知だけを自己発火と
 * みなして捨てる。相手端末の変更が先に来て吸収されても、続く自己発火通知で
 * 同期が走って取り込めるため、取りこぼしにはならない。
 */
internal class SelfNodeChangeSuppressor {
    private val armedUntilElapsedMillis = AtomicLong(0L)

    /** 武装後に通知を1回吸収したか。吸収した通知が相手端末の変更だった可能性を残す。 */
    private val consumedSinceArm = AtomicBoolean(false)

    fun armUntil(elapsedMillis: Long) {
        // 先に吸収記録を消してから武装する。逆順だと武装直後に吸収した通知の記録を消し得る。
        consumedSinceArm.set(false)
        armedUntilElapsedMillis.set(elapsedMillis)
    }

    fun disarm() {
        armedUntilElapsedMillis.set(0L)
        consumedSinceArm.set(false)
    }

    /**
     * 解除し、武装後に通知を吸収していたかを返す。
     * アップロード失敗時は自己発火通知が来ない場合があり、吸収した通知が
     * 相手端末の変更だと取りこぼすため、呼び出し側が再同期を積む判断に使う。
     */
    fun disarmAndWasConsumed(): Boolean {
        armedUntilElapsedMillis.set(0L)
        return consumedSinceArm.getAndSet(false)
    }

    /** 武装中の場合だけ期限を短縮する。吸収済みなら再武装しない（相手の変更を食わないため）。 */
    fun shortenUntil(elapsedMillis: Long) {
        while (true) {
            val until = armedUntilElapsedMillis.get()
            if (until <= elapsedMillis) return
            if (armedUntilElapsedMillis.compareAndSet(until, elapsedMillis)) return
        }
    }

    /** 期限内に武装されていれば解除して true（この通知は自己発火として捨てる）。 */
    fun consumeIfArmed(nowElapsedMillis: Long): Boolean {
        while (true) {
            val until = armedUntilElapsedMillis.get()
            if (until <= 0L || nowElapsedMillis > until) return false
            if (armedUntilElapsedMillis.compareAndSet(until, 0L)) {
                consumedSinceArm.set(true)
                return true
            }
        }
    }
}

/** MEGA操作の種別。同じエラーコードでも操作によって恒久失敗か再試行かが変わる。 */
internal enum class MegaOperation {
    LOGIN,
    SESSION_RESTORE,
    FETCH_NODES,
    CREATE_FOLDER,
    DOWNLOAD,
    UPLOAD,
    LOGOUT
}

/**
 * MEGAエラーコードの分類。
 *
 * - -15 (API_ESID: セッション無効) と -26 (2段階認証が必要) は利用者の操作が
 *   要るため全操作で恒久失敗。
 * - -9 (API_ENOENT: 対象が見つからない) は操作で意味が違う。ログイン／
 *   セッション復元では認証情報・セッションが無効なので恒久失敗だが、
 *   ファイル一覧取得・フォルダ作成・ダウンロード・アップロードでは
 *   「相手端末が削除／置き換えた」「ノードツリーが古い」等の一時的状態であり、
 *   再試行すればランタイム再作成（fastLogin＋fetchNodes）後にフォルダ／
 *   ファイルの再作成経路へ入れるため RETRY にする。
 */
internal fun cloudSyncDispositionForMegaError(
    code: Int?,
    operation: MegaOperation
): CloudSyncDisposition = when (code) {
    -15, -26 -> CloudSyncDisposition.PERMANENT_FAILURE
    -9 -> when (operation) {
        MegaOperation.LOGIN, MegaOperation.SESSION_RESTORE ->
            CloudSyncDisposition.PERMANENT_FAILURE
        MegaOperation.FETCH_NODES, MegaOperation.CREATE_FOLDER,
        MegaOperation.DOWNLOAD, MegaOperation.UPLOAD, MegaOperation.LOGOUT ->
            CloudSyncDisposition.RETRY
    }
    else -> CloudSyncDisposition.RETRY
}

internal fun nextCloudDirtyTimestamp(nowMillis: Long, previousMillis: Long): Long =
    maxOf(nowMillis, previousMillis + 1L)

internal enum class CloudSnapshotChoice {
    LOCAL,
    REMOTE
}

internal const val CLOUD_ENVELOPE_SCHEMA = "nittc-scheduler-cloud-sync"
// 3 -> 4: 同期カテゴリ無効化でスナップショットのキーが省略され得るため。
// 旧版はキー欠落を削除として取り込むので、旧版には読ませず同期を止める（安全側）。
internal const val CURRENT_CLOUD_ENVELOPE_VERSION = 4

internal data class CloudRemoteSnapshot(
    val updatedAt: Long,
    val deviceId: String,
    val payload: String,
    val syncPayload: JSONObject?,
    val commitId: String?
)

/**
 * 旧プロトコルで書かれた syncPayload は差分マージに使えず、そのままだと毎回失敗して同期が止まる。
 * 破棄して、全体バックアップ（payload）によるスナップショット同期（新しい方が勝つ）に切り替える。
 */
internal fun CloudRemoteSnapshot.withoutIncompatibleSyncPayload(): CloudRemoteSnapshot {
    val sync = syncPayload ?: return this
    return if (sync.syncProtocolVersionOrLegacy() == CURRENT_SYNC_PROTOCOL_VERSION) this else copy(syncPayload = null)
}

internal fun buildCloudEnvelope(
    updatedAt: Long,
    deviceId: String,
    commitId: String,
    payload: JSONObject,
    syncPayload: JSONObject
): String {
    val payloadCopy = JSONObject(payload.toString())
    val syncPayloadCopy = JSONObject(syncPayload.toString())
    return JSONObject().apply {
        put("schema", CLOUD_ENVELOPE_SCHEMA)
        put("version", CURRENT_CLOUD_ENVELOPE_VERSION)
        put("updatedAt", updatedAt)
        put("deviceId", deviceId)
        put("commitId", commitId)
        put("payload", payloadCopy)
        put("payloadSha256", sha256(payloadCopy.toString()))
        put("syncPayload", syncPayloadCopy)
        put("syncPayloadSha256", sha256(syncPayloadCopy.toString()))
    }.toString(2)
}

/** 未来バージョンの同期ファイルを読めないときの表示。破損と区別して更新を案内する。 */
internal const val CLOUD_SYNC_UPDATE_REQUIRED_MESSAGE =
    "MEGA上の同期ファイルは新しいバージョンのアプリで作成されています。アプリを更新してください"

/**
 * 同期ファイルが、このアプリより新しい envelope バージョンで書かれているか。
 * [parseCloudRemote] は安全側で null を返すため、破損と区別して
 * 「アプリを更新してください」と表示するために使う。
 */
internal fun isFutureCloudEnvelope(text: String): Boolean = runCatching {
    val root = JSONObject(text)
    root.optString("schema") == CLOUD_ENVELOPE_SCHEMA &&
        root.optInt("version", 2) > CURRENT_CLOUD_ENVELOPE_VERSION
}.getOrDefault(false)

internal fun parseCloudRemote(text: String): CloudRemoteSnapshot? = runCatching {
    val root = JSONObject(text)
    if (root.optString("schema") == CLOUD_ENVELOPE_SCHEMA) {
        val version = root.optInt("version", 2)
        val payload = root.optJSONObject("payload") ?: return@runCatching null
        val syncPayload = root.optJSONObject("syncPayload")
        val commitId = root.optString("commitId", "").takeIf { it.isNotBlank() }
        if (version > CURRENT_CLOUD_ENVELOPE_VERSION) return@runCatching null
        if (version >= 3) {
            if (
                commitId == null ||
                syncPayload == null ||
                root.optLong("updatedAt", 0L) <= 0L ||
                root.optString("deviceId", "").isBlank()
            ) {
                return@runCatching null
            }
            if (root.optString("payloadSha256") != sha256(payload.toString())) {
                return@runCatching null
            }
            if (root.optString("syncPayloadSha256") != sha256(syncPayload.toString())) {
                return@runCatching null
            }
        }
        CloudRemoteSnapshot(
            updatedAt = root.optLong("updatedAt", 0L),
            deviceId = root.optString("deviceId", ""),
            payload = payload.toString(),
            syncPayload = syncPayload?.let { JSONObject(it.toString()) },
            commitId = commitId
        )
    } else if (root.optString("schema") == "nittc-scheduler" || root.has("version")) {
        CloudRemoteSnapshot(
            updatedAt = 0L,
            deviceId = "legacy",
            payload = root.toString(),
            syncPayload = null,
            commitId = null
        )
    } else {
        null
    }
}.getOrNull()

private fun sha256(value: String): String {
    val digits = "0123456789abcdef"
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return buildString(digest.size * 2) {
        digest.forEach { byte ->
            val unsigned = byte.toInt() and 0xff
            append(digits[unsigned ushr 4])
            append(digits[unsigned and 0x0f])
        }
    }
}

/**
 * Resolves a MEGA whole-snapshot conflict by update time.
 *
 * A remote snapshot is accepted only when it is strictly newer than the pending local change.
 * Equal timestamps deliberately keep LOCAL so an unsynced local edit is never discarded on a tie.
 */
internal fun chooseCloudSnapshot(
    localDirty: Boolean,
    localUpdatedAt: Long,
    remoteUpdatedAt: Long
): CloudSnapshotChoice {
    if (!localDirty) return CloudSnapshotChoice.REMOTE
    return if (remoteUpdatedAt > localUpdatedAt) {
        CloudSnapshotChoice.REMOTE
    } else {
        CloudSnapshotChoice.LOCAL
    }
}

// 同期内容の同一判定（canonicalSyncSnapshot / isSameSyncContent /
// isSameSyncEnvelopeContent）は SyncContentCanonical.kt にある。

/**
 * この端末で無効化したカテゴリについて、クラウド上の相手データをそのまま引き継ぐ。
 * 無効化は「送らない・受け取らない」であり、相手のクラウドコピーを消す操作ではない。
 * [disabledDatasetKeys] はカテゴリの datasetKeys（lessons / examTimetables 等）。
 */
internal fun carryForwardDisabledDatasets(
    localPayload: JSONObject,
    localSyncPayload: JSONObject,
    remotePayload: String,
    remoteSyncPayload: JSONObject?,
    disabledDatasetKeys: Set<String>,
) {
    if (disabledDatasetKeys.isEmpty()) return
    val remoteSnapshot = runCatching { JSONObject(remotePayload) }.getOrNull() ?: return

    fun copySnapshotKey(key: String) {
        if (remoteSnapshot.has(key) && !remoteSnapshot.isNull(key)) {
            localPayload.put(key, remoteSnapshot.opt(key))
        }
    }
    fun copySyncKey(key: String) {
        val remoteSync = remoteSyncPayload ?: return
        if (remoteSync.has(key) && !remoteSync.isNull(key)) {
            localSyncPayload.put(key, remoteSync.opt(key))
            val remoteMeta = remoteSync.optJSONObject("metadata")?.optJSONObject(key)
            val localMeta = localSyncPayload.optJSONObject("metadata")
            if (remoteMeta != null && localMeta != null) {
                localMeta.put(key, JSONObject(remoteMeta.toString()))
            }
        }
    }

    for (key in disabledDatasetKeys) {
        when (key) {
            "lessons" -> {
                copySnapshotKey("lessons")
                remoteSyncPayload?.keys()?.asSequence()
                    ?.filter { it.startsWith("lessons/") }
                    ?.forEach(::copySyncKey)
            }
            "examTimetables" -> {
                copySnapshotKey("examDaySchedules")
                copySnapshotKey("examLessons")
                copySyncKey("examTimetables")
            }
            else -> {
                copySnapshotKey(key)
                copySyncKey(key)
            }
        }
    }
}
