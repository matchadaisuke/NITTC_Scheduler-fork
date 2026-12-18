package jp.linkserver.nittcsc.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncProtocolVersionTest {
    @Test
    fun currentProtocolVersionContractIsVersionSix() {
        assertEquals("syncProtocolVersion", SYNC_PROTOCOL_VERSION_KEY)
        // calendarAutomation追加とメタ時刻の扱い変更で 5 -> 6。
        assertEquals(6, CURRENT_SYNC_PROTOCOL_VERSION)
        assertTrue(CURRENT_SYNC_PROTOCOL_VERSION > LEGACY_SYNC_PROTOCOL_VERSION)
    }

    @Test
    fun payloadWithoutVersionUsesLegacyVersionZero() {
        assertEquals(0, LEGACY_SYNC_PROTOCOL_VERSION)
    }

    @Test
    fun mismatchedProtocolVersionsAreRejectedBeforeMerge() {
        // 旧版(4含む)はローカル/Nearby同期では明示的に拒否される。
        // MEGA経路では旧版syncPayloadを破棄しスナップショット同期で読める
        // （CloudSyncExecutionTest.incompatibleSyncPayloadIsDropped... 参照）。
        listOf(0, 1, 2, 3, 4, 5).forEach { olderVersion ->
            assertThrows(IllegalArgumentException::class.java) {
                requireCompatibleSyncProtocolVersions(
                    localVersion = CURRENT_SYNC_PROTOCOL_VERSION,
                    remoteVersion = olderVersion
                )
            }
        }
    }
}
