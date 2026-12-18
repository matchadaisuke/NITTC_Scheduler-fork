package jp.linkserver.nittcsc.sync

import jp.linkserver.nittcsc.data.CURRENT_SYNC_PROTOCOL_VERSION
import jp.linkserver.nittcsc.data.syncProtocolVersionOrLegacy
import org.json.JSONObject
import java.security.MessageDigest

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

internal fun cloudSyncDispositionForMegaError(code: Int?): CloudSyncDisposition =
    when (code) {
        // Authentication/session errors require user action; retrying in the background is wasteful.
        -9, -15, -26 -> CloudSyncDisposition.PERMANENT_FAILURE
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

/**
 * 同期内容の同一判定用に、キー順と揮発フィールド（exportedAt）を除いた正規形を作る。
 * 取り込み直後の誤dirtyで同一内容を再アップロードし、相手端末と無限ピンポンするのを防ぐ。
 */
internal fun canonicalSyncPayload(payload: JSONObject): String {
    val copy = JSONObject(payload.toString())
    copy.remove("exportedAt")
    return canonicalJsonValue(copy)
}

internal fun isSameSyncContent(localPayload: JSONObject, remotePayload: String): Boolean =
    runCatching {
        canonicalSyncPayload(localPayload) == canonicalSyncPayload(JSONObject(remotePayload))
    }.getOrDefault(false)

private fun canonicalJsonValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
        JSONObject.quote(key) + ":" + canonicalJsonValue(value.opt(key))
    }
    is org.json.JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { index ->
        canonicalJsonValue(value.opt(index))
    }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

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
