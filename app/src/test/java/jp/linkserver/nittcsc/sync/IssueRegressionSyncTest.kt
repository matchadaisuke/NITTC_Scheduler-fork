package jp.linkserver.nittcsc.sync

import jp.linkserver.nittcsc.data.CURRENT_SYNC_PROTOCOL_VERSION
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #5「MEGA同期が不安定」（マージ失敗の連鎖・再試行）の回帰テスト。
 * 既存 CloudSyncExecutionTest の補完として、壊れた／旧形式のリモートが
 * 同期を止め続けないことと、再試行が有限で収束することを固定する。
 */
class IssueRegressionSyncTest {

    @Test
    fun retryBudgetIsFiniteAndDelaysNeverShrink() {
        // 連鎖失敗にならないよう、再試行回数には上限がある。
        assertTrue(shouldRetryCloudSync(0))
        assertFalse(shouldRetryCloudSync(CLOUD_SYNC_MAX_RETRY_COUNT))
        assertFalse(shouldRetryCloudSync(CLOUD_SYNC_MAX_RETRY_COUNT + 100))

        val delays = (0..10).map { cloudSyncRetryDelayMillis(it) }
        assertEquals(delays.sorted(), delays)
        assertTrue(delays.all { it > 0L })
    }

    @Test
    fun legacySyncPayloadWithoutVersionIsDroppedNotRetriedForever() {
        // バージョン情報を持たない従来版 syncPayload は捨てて
        // スナップショット同期へ切り替える（毎回同じ失敗を繰り返さない）。
        val legacy = CloudRemoteSnapshot(1L, "device", "{}", JSONObject(), "commit")
        assertNull(legacy.withoutIncompatibleSyncPayload().syncPayload)

        val future = CloudRemoteSnapshot(
            1L,
            "device",
            "{}",
            JSONObject().put("syncProtocolVersion", CURRENT_SYNC_PROTOCOL_VERSION + 1),
            "commit"
        )
        assertNull(future.withoutIncompatibleSyncPayload().syncPayload)
    }

    @Test
    fun tamperedSyncPayloadIsRejectedByEnvelopeHash() {
        val envelope = buildCloudEnvelope(
            updatedAt = 123L,
            deviceId = "device-a",
            commitId = "commit-a",
            payload = JSONObject().put("schema", "nittc-scheduler").put("version", 16),
            syncPayload = JSONObject()
                .put("syncProtocolVersion", CURRENT_SYNC_PROTOCOL_VERSION)
                .put("lessons/2026/SECOND", "original")
        )
        val tampered = JSONObject(envelope).apply {
            getJSONObject("syncPayload").put("lessons/2026/SECOND", "tampered")
        }.toString()
        assertNull(parseCloudRemote(tampered))
        // 改変されていない封筒は読める（正常系を壊していない）。
        assertEquals("commit-a", parseCloudRemote(envelope)?.commitId)
    }

    @Test
    fun garbageRemoteTextIsRejectedWithoutThrowing() {
        assertNull(parseCloudRemote(""))
        assertNull(parseCloudRemote("not json"))
        assertNull(parseCloudRemote("""{"schema":"unknown"}"""))
    }
}
