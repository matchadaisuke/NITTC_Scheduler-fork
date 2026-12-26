package jp.linkserver.nittcsc.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudSyncExecutionTest {
    @Test
    fun authenticationFailuresRequireUserAction() {
        // -9 (API_ENOENT) が認証失敗を意味するのはログイン／セッション復元だけ。
        assertEquals(
            CloudSyncDisposition.PERMANENT_FAILURE,
            cloudSyncDispositionForMegaError(-9, MegaOperation.LOGIN)
        )
        assertEquals(
            CloudSyncDisposition.PERMANENT_FAILURE,
            cloudSyncDispositionForMegaError(-9, MegaOperation.SESSION_RESTORE)
        )
        // セッション無効・2段階認証は全操作で利用者の操作が要る。
        for (operation in MegaOperation.entries) {
            assertEquals(
                CloudSyncDisposition.PERMANENT_FAILURE,
                cloudSyncDispositionForMegaError(-15, operation)
            )
            assertEquals(
                CloudSyncDisposition.PERMANENT_FAILURE,
                cloudSyncDispositionForMegaError(-26, operation)
            )
        }
    }

    @Test
    fun enoentOnFileOperationsIsRetriedForRecreation() {
        // 相手端末の削除／置き換えや古いノードツリーによる -9 は、再試行時の
        // ランタイム再作成＋フォルダ／ファイル再作成で回復し得るため恒久失敗にしない。
        for (operation in listOf(
            MegaOperation.FETCH_NODES,
            MegaOperation.CREATE_FOLDER,
            MegaOperation.DOWNLOAD,
            MegaOperation.UPLOAD,
            MegaOperation.LOGOUT
        )) {
            assertEquals(
                CloudSyncDisposition.RETRY,
                cloudSyncDispositionForMegaError(-9, operation)
            )
        }
    }

    @Test
    fun networkAndUnknownFailuresAreRetried() {
        assertEquals(
            CloudSyncDisposition.RETRY,
            cloudSyncDispositionForMegaError(-3, MegaOperation.DOWNLOAD)
        )
        assertEquals(
            CloudSyncDisposition.RETRY,
            cloudSyncDispositionForMegaError(null, MegaOperation.UPLOAD)
        )
    }

    @Test
    fun retryPolicyAllowsAtMostFiveRetriesAfterInitialAttempt() {
        assertEquals(true, shouldRetryCloudSync(0))
        assertEquals(true, shouldRetryCloudSync(4))
        assertEquals(false, shouldRetryCloudSync(5))
        assertEquals(false, shouldRetryCloudSync(6))
    }

    @Test
    fun dirtyTimestampIsMonotonicWithinSameMillisecond() {
        assertEquals(1_001L, nextCloudDirtyTimestamp(nowMillis = 1_000L, previousMillis = 1_000L))
        assertEquals(2_000L, nextCloudDirtyTimestamp(nowMillis = 2_000L, previousMillis = 1_000L))
    }

    @Test
    fun newerRemoteSnapshotWinsConflict() {
        assertEquals(
            CloudSnapshotChoice.REMOTE,
            chooseCloudSnapshot(
                localDirty = true,
                localUpdatedAt = 1_000L,
                remoteUpdatedAt = 2_000L
            )
        )
    }

    @Test
    fun newerLocalSnapshotWinsConflict() {
        assertEquals(
            CloudSnapshotChoice.LOCAL,
            chooseCloudSnapshot(
                localDirty = true,
                localUpdatedAt = 2_000L,
                remoteUpdatedAt = 1_000L
            )
        )
    }

    @Test
    fun equalTimestampKeepsUnsyncedLocalSnapshot() {
        assertEquals(
            CloudSnapshotChoice.LOCAL,
            chooseCloudSnapshot(
                localDirty = true,
                localUpdatedAt = 2_000L,
                remoteUpdatedAt = 2_000L
            )
        )
    }

    @Test
    fun cleanLocalAcceptsRemoteSnapshot() {
        assertEquals(
            CloudSnapshotChoice.REMOTE,
            chooseCloudSnapshot(
                localDirty = false,
                localUpdatedAt = 0L,
                remoteUpdatedAt = 1L
            )
        )
    }

    @Test
    fun cloudEnvelopeRoundTripPreservesVerifiedPayloads() {
        val envelope = buildCloudEnvelope(
            updatedAt = 123L,
            deviceId = "device-a",
            commitId = "commit-a",
            payload = JSONObject().put("schema", "nittc-scheduler").put("version", 16),
            syncPayload = JSONObject().put("syncProtocolVersion", 3).put("changedLessons", "value")
        )

        val parsed = requireNotNull(parseCloudRemote(envelope))
        assertEquals(123L, parsed.updatedAt)
        assertEquals("device-a", parsed.deviceId)
        assertEquals("commit-a", parsed.commitId)
        assertEquals(16, JSONObject(parsed.payload).getInt("version"))
        assertEquals("value", parsed.syncPayload?.getString("changedLessons"))
    }

    @Test
    fun corruptedCloudEnvelopeIsRejected() {
        val envelope = buildCloudEnvelope(
            updatedAt = 123L,
            deviceId = "device-a",
            commitId = "commit-a",
            payload = JSONObject().put("schema", "nittc-scheduler").put("version", 16),
            syncPayload = JSONObject().put("syncProtocolVersion", 3)
        )
        val corrupted = JSONObject(envelope).apply {
            getJSONObject("payload").put("version", 15)
        }.toString()

        assertNull(parseCloudRemote(corrupted))
    }

    @Test
    fun versionTwoCloudEnvelopeRemainsReadable() {
        val legacy = JSONObject()
            .put("schema", CLOUD_ENVELOPE_SCHEMA)
            .put("version", 2)
            .put("updatedAt", 10L)
            .put("deviceId", "old-device")
            .put("payload", JSONObject().put("schema", "nittc-scheduler").put("version", 16))
            .toString()

        val parsed = requireNotNull(parseCloudRemote(legacy))
        assertEquals(10L, parsed.updatedAt)
        assertNull(parsed.syncPayload)
    }

    @Test
    fun unknownFutureCloudEnvelopeIsRejected() {
        val future = JSONObject(buildCloudEnvelope(
            updatedAt = 123L,
            deviceId = "device-a",
            commitId = "commit-a",
            payload = JSONObject().put("schema", "nittc-scheduler").put("version", 16),
            syncPayload = JSONObject().put("syncProtocolVersion", 3)
        )).put("version", CURRENT_CLOUD_ENVELOPE_VERSION + 1).toString()

        assertNull(parseCloudRemote(future))
    }

    @Test
    fun disabledDatasetsAreCarriedForwardFromRemote() {
        val localPayload = JSONObject().put("tasks", "local-task")
        val localSyncPayload = JSONObject()
            .put("tasks", "local-task")
            .put("metadata", JSONObject())
        val remotePayload = JSONObject()
            .put("tasks", "remote-task")
            .put("lessons", "remote-lessons")
            .put("examDaySchedules", "remote-exam-days")
            .put("examLessons", "remote-exam-lessons")
            .toString()
        val remoteSyncPayload = JSONObject()
            .put("lessons/2026/FIRST", "remote-partition")
            .put("examTimetables", "remote-exam")
            .put(
                "metadata",
                JSONObject()
                    .put("lessons/2026/FIRST", JSONObject().put("updatedAt", 10L))
                    .put("examTimetables", JSONObject().put("updatedAt", 20L))
            )

        carryForwardDisabledDatasets(
            localPayload = localPayload,
            localSyncPayload = localSyncPayload,
            remotePayload = remotePayload,
            remoteSyncPayload = remoteSyncPayload,
            disabledDatasetKeys = setOf("lessons", "examTimetables"),
        )

        assertEquals("local-task", localPayload.getString("tasks"))
        assertEquals("remote-lessons", localPayload.getString("lessons"))
        assertEquals("remote-exam-days", localPayload.getString("examDaySchedules"))
        assertEquals("remote-exam-lessons", localPayload.getString("examLessons"))
        assertEquals("remote-partition", localSyncPayload.getString("lessons/2026/FIRST"))
        assertEquals("remote-exam", localSyncPayload.getString("examTimetables"))
        assertEquals(
            20L,
            localSyncPayload.getJSONObject("metadata")
                .getJSONObject("examTimetables").getLong("updatedAt")
        )
    }

    @Test
    fun retryDelaysGrowAndAreCapped() {
        assertEquals(2_000L, cloudSyncRetryDelayMillis(0))
        assertEquals(5_000L, cloudSyncRetryDelayMillis(1))
        assertEquals(12_000L, cloudSyncRetryDelayMillis(2))
        assertEquals(20_000L, cloudSyncRetryDelayMillis(3))
        assertEquals(20_000L, cloudSyncRetryDelayMillis(50))
        // 負値でも最短待機に丸め、例外やゼロ待機（連打）にならない。
        assertEquals(2_000L, cloudSyncRetryDelayMillis(-1))
    }

    @Test
    fun inProcessRetryBudgetIsLargerThanBackgroundBudget() {
        assertTrue(CLOUD_SYNC_IN_PROCESS_MAX_ATTEMPTS > CLOUD_SYNC_BACKGROUND_ATTEMPTS)
        assertTrue(CLOUD_SYNC_BACKGROUND_ATTEMPTS >= 1)
    }

    @Test
    fun executionResultDoesNotRecreateRuntimeByDefault() {
        val result = CloudSyncExecutionResult(CloudSyncDisposition.RETRY, "x")
        assertFalse(result.recreateRuntime)
        assertTrue(CloudSyncExecutionResult(CloudSyncDisposition.RETRY, "x", true).recreateRuntime)
    }

    @Test
    fun initialSyncStateIsIdleAndNeverSynced() {
        val state = CloudSyncState()
        assertFalse(state.isSyncing)
        assertEquals(0L, state.lastSuccessAt)
        assertFalse(state.lastFailed)
    }

    @Test
    fun preNotificationSyncRunsFiveMinutesBeforeNotification() {
        val now = 1_000_000L
        val trigger = now + 60 * 60_000L
        assertEquals(trigger - PRE_NOTIFICATION_SYNC_LEAD_MS, preNotificationSyncAt(trigger, now))
    }

    @Test
    fun preNotificationSyncIsSkippedWhenLeadTimeAlreadyPassed() {
        val now = 1_000_000L
        // 通知まで5分未満なら事前確認は作らない（定刻の同時同期に任せ、即時アラーム連鎖を避ける）。
        assertNull(preNotificationSyncAt(now + PRE_NOTIFICATION_SYNC_LEAD_MS, now))
        assertNull(preNotificationSyncAt(now + 60_000L, now))
        assertNull(preNotificationSyncAt(now - 60_000L, now))
    }

    @Test
    fun onlyEarliestPreNotificationSyncIsKept() {
        val now = 1_000_000L
        // 未登録・期限切れなら登録する。
        assertTrue(shouldReplacePreNotificationSync(0L, now + 10_000L, now))
        assertTrue(shouldReplacePreNotificationSync(now - 1L, now + 10_000L, now))
        // 既存より早い候補だけが置き換える。遅い候補・過去の候補は無視する。
        assertTrue(shouldReplacePreNotificationSync(now + 20_000L, now + 10_000L, now))
        assertFalse(shouldReplacePreNotificationSync(now + 10_000L, now + 20_000L, now))
        assertFalse(shouldReplacePreNotificationSync(0L, now, now))
    }

    @Test
    fun syncFollowUpOnlyWhenDirtyRemainsAfterSuccess() {
        // KEEP集約で捨てられた実行中の変更だけを追加1回で拾う。
        assertTrue(shouldEnqueueSyncFollowUp(CloudSyncDisposition.SUCCESS, localDirty = true))
        assertFalse(shouldEnqueueSyncFollowUp(CloudSyncDisposition.SUCCESS, localDirty = false))
        // RETRY はWork自身のバックオフ、PERMANENT_FAILURE は利用者操作待ち。
        assertFalse(shouldEnqueueSyncFollowUp(CloudSyncDisposition.RETRY, localDirty = true))
        assertFalse(
            shouldEnqueueSyncFollowUp(CloudSyncDisposition.PERMANENT_FAILURE, localDirty = true)
        )
    }

    @Test
    fun syncFollowUpPicksUpRequestArrivedWhileRunningEvenWithoutDirty() {
        // 実行中に来たプル要求（ノード変更・通知時同期）は dirty でなくても拾う。
        assertTrue(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.SUCCESS,
                localDirty = false,
                configured = true,
                pendingRequest = true,
                followUpDepth = 0
            )
        )
        assertFalse(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.SUCCESS,
                localDirty = false,
                configured = true,
                pendingRequest = false,
                followUpDepth = 0
            )
        )
        // リモートが直った可能性があるため、恒久失敗でも実行中要求は1回だけ試す。
        assertTrue(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.PERMANENT_FAILURE,
                localDirty = false,
                configured = true,
                pendingRequest = true,
                followUpDepth = 0
            )
        )
    }

    @Test
    fun syncFollowUpDoesNotChainWhenUnconfiguredOrDepthCapped() {
        // 未設定SUCCESS＋dirty残存で無限連鎖しない。
        assertFalse(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.SUCCESS,
                localDirty = true,
                configured = false,
                pendingRequest = true,
                followUpDepth = 0
            )
        )
        // 深度上限に達したら積まない（定期同期・次の要求に任せる）。
        assertFalse(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.SUCCESS,
                localDirty = true,
                configured = true,
                pendingRequest = true,
                followUpDepth = MAX_SYNC_FOLLOW_UP_DEPTH
            )
        )
    }

    @Test
    fun syncFollowUpWaitsForWorkRetryUnlessRetryExhausted() {
        // RETRY中はWork自身の再試行が最新状態を読むため積まない。
        assertFalse(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.RETRY,
                localDirty = true,
                configured = true,
                pendingRequest = true,
                followUpDepth = 0,
                retryExhausted = false
            )
        )
        // 再試行を使い切ったら、要求を捨てないよう1回だけ積む。
        assertTrue(
            shouldEnqueueSyncFollowUp(
                disposition = CloudSyncDisposition.RETRY,
                localDirty = false,
                configured = true,
                pendingRequest = true,
                followUpDepth = 0,
                retryExhausted = true
            )
        )
    }

    @Test
    fun incompatibleSyncPayloadIsDroppedSoSnapshotSyncCanContinue() {
        val old = CloudRemoteSnapshot(1L, "d", "{}", org.json.JSONObject().put("syncProtocolVersion", 1), "c")
        assertNull(old.withoutIncompatibleSyncPayload().syncPayload)
        // 直前の旧版(4)も同様に破棄され、スナップショット(payload)同期で読める。
        val previous = CloudRemoteSnapshot(
            1L, "d", "{}",
            org.json.JSONObject().put(
                "syncProtocolVersion",
                jp.linkserver.nittcsc.data.CURRENT_SYNC_PROTOCOL_VERSION - 1
            ),
            "c"
        )
        assertNull(previous.withoutIncompatibleSyncPayload().syncPayload)
        val current = CloudRemoteSnapshot(
            1L, "d", "{}",
            org.json.JSONObject().put("syncProtocolVersion", jp.linkserver.nittcsc.data.CURRENT_SYNC_PROTOCOL_VERSION),
            "c"
        )
        assertTrue(current.withoutIncompatibleSyncPayload().syncPayload != null)
    }

    @Test
    fun sameSyncContentIgnoresKeyOrderAndExportedAt() {
        val local = JSONObject(
            """{"version":20,"exportedAt":"2026-12-17","lessons":[{"id":1,"name":"数学"}]}"""
        )
        val remote = """{"lessons":[{"name":"数学","id":1}],"exportedAt":"2026-12-16","version":20}"""
        assertTrue(isSameSyncContent(local, remote))
    }

    @Test
    fun differentSyncContentIsNotSame() {
        val local = JSONObject("""{"version":20,"lessons":[{"id":1,"name":"数学"}]}""")
        val remote = """{"version":20,"lessons":[{"id":1,"name":"英語"}]}"""
        assertFalse(isSameSyncContent(local, remote))
        assertFalse(isSameSyncContent(local, "not json"))
    }
}
