package jp.linkserver.nittcsc.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同期不安定修正（実装C）の回帰テスト。
 * MEGAランタイム終了・ノード監視の絞り込み／自己発火抑制・
 * ソフト同期とWorkManagerの二重実行集約・未来バージョン表示を対象にする。
 */
class CloudSyncStabilityTest {

    // --- 未来バージョンの区別 ---

    private fun envelopeWithVersion(version: Int): String = JSONObject(
        buildCloudEnvelope(
            updatedAt = 123L,
            deviceId = "device-a",
            commitId = "commit-a",
            payload = JSONObject().put("schema", "nittc-scheduler").put("version", 16),
            syncPayload = JSONObject().put("syncProtocolVersion", 3)
        )
    ).put("version", version).toString()

    @Test
    fun futureCloudEnvelopeIsDistinguishedFromCorruption() {
        val future = envelopeWithVersion(CURRENT_CLOUD_ENVELOPE_VERSION + 1)
        assertTrue(isFutureCloudEnvelope(future))
        // 安全側で読み込まないことは維持する（表示だけを区別する）。
        assertNull(parseCloudRemote(future))
    }

    @Test
    fun currentAndCorruptedEnvelopesAreNotFutureVersion() {
        assertFalse(isFutureCloudEnvelope(envelopeWithVersion(CURRENT_CLOUD_ENVELOPE_VERSION)))
        assertFalse(isFutureCloudEnvelope(envelopeWithVersion(CURRENT_CLOUD_ENVELOPE_VERSION - 1)))
        assertFalse(isFutureCloudEnvelope("not json"))
        assertFalse(isFutureCloudEnvelope(""))
        assertFalse(isFutureCloudEnvelope("""{"schema":"unknown","version":999}"""))
    }

    @Test
    fun updateRequiredMessageAsksUserToUpdateApp() {
        assertTrue(CLOUD_SYNC_UPDATE_REQUIRED_MESSAGE.contains("アプリを更新してください"))
    }

    // --- ノード変更の絞り込み ---

    @Test
    fun nodeChangesReactOnlyToSyncFolderOrFile() {
        val folder = "NITTC Scheduler"
        val file = "scheduler-sync.json"
        assertTrue(shouldReactToMegaNodeChanges(listOf(file), folder, file))
        assertTrue(shouldReactToMegaNodeChanges(listOf(folder), folder, file))
        assertTrue(shouldReactToMegaNodeChanges(listOf("photo.jpg", file), folder, file))
        assertFalse(shouldReactToMegaNodeChanges(listOf("photo.jpg", "documents"), folder, file))
        assertFalse(shouldReactToMegaNodeChanges(emptyList(), folder, file))
        assertFalse(shouldReactToMegaNodeChanges(listOf(null, null), folder, file))
    }

    @Test
    fun unknownNodeChangeScopeReactsOnSafeSide() {
        // 変更範囲不明（ツリー全体の更新）では取りこぼさないよう反応する。
        assertTrue(shouldReactToMegaNodeChanges(null, "NITTC Scheduler", "scheduler-sync.json"))
    }

    // --- 自己発火の抑制 ---

    @Test
    fun selfNodeChangeIsSuppressedOnlyOnceWithinWindow() {
        val suppressor = SelfNodeChangeSuppressor()
        assertFalse(suppressor.consumeIfArmed(1_000L))
        suppressor.armUntil(10_000L)
        assertTrue(suppressor.consumeIfArmed(5_000L))
        // 2回目は相手端末の変更かもしれないので捨てない。
        assertFalse(suppressor.consumeIfArmed(6_000L))
    }

    @Test
    fun selfNodeChangeSuppressionExpiresAndDisarms() {
        val suppressor = SelfNodeChangeSuppressor()
        suppressor.armUntil(10_000L)
        assertFalse(suppressor.consumeIfArmed(10_001L))
        suppressor.armUntil(20_000L)
        suppressor.disarm()
        assertFalse(suppressor.consumeIfArmed(15_000L))
    }

    @Test
    fun consumedNotificationIsReportedOnDisarmForFailureRecovery() {
        // アップロード失敗時に、吸収した通知が相手端末の変更だった可能性を
        // 呼び出し側へ伝え、再同期を積めるようにする。
        val suppressor = SelfNodeChangeSuppressor()
        suppressor.armUntil(100_000L)
        assertFalse(suppressor.disarmAndWasConsumed())
        suppressor.armUntil(100_000L)
        assertTrue(suppressor.consumeIfArmed(1_000L))
        assertTrue(suppressor.disarmAndWasConsumed())
        // 報告は1回だけ。次の武装では吸収記録がリセットされる。
        assertFalse(suppressor.disarmAndWasConsumed())
        suppressor.armUntil(100_000L)
        assertFalse(suppressor.disarmAndWasConsumed())
    }

    @Test
    fun shortenUntilDoesNotRearmAfterConsumption() {
        val suppressor = SelfNodeChangeSuppressor()
        suppressor.armUntil(100_000L)
        assertTrue(suppressor.consumeIfArmed(1_000L))
        // 吸収済みの後に期限短縮を呼んでも再武装しない。
        suppressor.shortenUntil(50_000L)
        assertFalse(suppressor.consumeIfArmed(2_000L))
        // 武装中なら期限だけが短くなる。
        suppressor.armUntil(100_000L)
        suppressor.shortenUntil(10_000L)
        assertFalse(suppressor.consumeIfArmed(10_001L))
        suppressor.armUntil(100_000L)
        suppressor.shortenUntil(10_000L)
        assertTrue(suppressor.consumeIfArmed(9_999L))
    }

    // --- 直前成功による二重実行の集約 ---

    private fun shouldSkip(
        nowMillis: Long = 100_000L,
        lastSuccessAtMillis: Long = 90_000L,
        localDirty: Boolean = false,
        requestGeneration: Long = 5L,
        generationAtLastSuccess: Long = 5L,
        force: Boolean = false
    ): Boolean = shouldSkipSyncAfterRecentSuccess(
        nowMillis = nowMillis,
        lastSuccessAtMillis = lastSuccessAtMillis,
        localDirty = localDirty,
        requestGeneration = requestGeneration,
        generationAtLastSuccess = generationAtLastSuccess,
        force = force
    )

    @Test
    fun recentSuccessAggregatesDuplicateExecution() {
        // 同じ要求世代のまま直前に成功していれば、後から来た実行は集約する。
        assertTrue(shouldSkip())
        assertTrue(shouldSkip(requestGeneration = 4L))
        // 窓の内側ぎりぎりは集約し、窓を過ぎたら実行する。
        assertTrue(shouldSkip(nowMillis = 90_000L + CLOUD_SYNC_RECENT_SUCCESS_SKIP_MS - 1L))
        assertFalse(shouldSkip(nowMillis = 90_000L + CLOUD_SYNC_RECENT_SUCCESS_SKIP_MS))
    }

    @Test
    fun newRequestAfterSuccessIsNotAggregated() {
        // 成功後に来た要求（相手端末の変更など）は直前の成功で満たされていない。
        assertFalse(shouldSkip(requestGeneration = 6L))
    }

    @Test
    fun requestArrivedDuringSyncIsNotAggregatedByThatSyncSuccess() {
        // 同期開始時点の世代=5、同期中にプル要求が来て世代=6、成功時に記録する
        // 世代は開始時点の5。完了時点の6を記録すると次の実行が集約されて
        // 同期中に来た要求を取りこぼす（回帰防止）。
        val generationAtSyncStart = 5L
        val generationAtSyncCompletion = 6L
        assertFalse(
            shouldSkip(
                requestGeneration = generationAtSyncCompletion,
                generationAtLastSuccess = generationAtSyncStart
            )
        )
        // 対照: 完了時点世代を記録していたら集約されてしまう。
        assertTrue(
            shouldSkip(
                requestGeneration = generationAtSyncCompletion,
                generationAtLastSuccess = generationAtSyncCompletion
            )
        )
    }

    @Test
    fun dirtyAndForcedSyncAreNeverAggregated() {
        assertFalse(shouldSkip(localDirty = true))
        assertFalse(shouldSkip(force = true))
    }

    @Test
    fun forcedStartOrResumeSyncIsNotAggregatedByRecentSuccess() {
        // 回帰: 成功30秒後に相手端末が更新し、プロセス再起動して開いた場合。
        // 再起動直後はノード通知を受けていないため要求世代は進んでおらず、
        // dirtyも無いので、force無しでは直前成功の集約で起動同期が消え、
        // 定期同期（15分）まで取り込まれなかった。
        // 起動・復帰トリガ（CloudFileSyncManager.syncSoon）は force=true で
        // launchSoftSync（予約経由でも保持）→ syncWithRetry → 集約判定へ渡す前提を固定する。
        val successAt = 90_000L
        val reopenedAt = successAt + 30_000L
        assertTrue(
            shouldSkip(
                nowMillis = reopenedAt,
                lastSuccessAtMillis = successAt,
                localDirty = false,
                requestGeneration = 5L,
                generationAtLastSuccess = 5L,
                force = false
            )
        )
        assertFalse(
            shouldSkip(
                nowMillis = reopenedAt,
                lastSuccessAtMillis = successAt,
                localDirty = false,
                requestGeneration = 5L,
                generationAtLastSuccess = 5L,
                force = true
            )
        )
    }

    @Test
    fun missingOrLegacySuccessRecordIsNotAggregated() {
        assertFalse(shouldSkip(lastSuccessAtMillis = 0L))
        // 世代記録が無い旧データ（-1）では安全側で実行する。
        assertFalse(shouldSkip(generationAtLastSuccess = -1L, requestGeneration = 0L))
        // 壁時計の巻き戻りで成功時刻が未来に見える場合も実行する。
        assertFalse(shouldSkip(nowMillis = 80_000L))
    }

    @Test
    fun recentSuccessWindowIsBounded() {
        assertEquals(60_000L, CLOUD_SYNC_RECENT_SUCCESS_SKIP_MS)
    }
}
