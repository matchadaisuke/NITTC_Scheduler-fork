package jp.linkserver.nittcsc.reminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 予定掃除台帳（scheduled_ids）の差分計算の回帰テスト。 */
class PlanReminderLedgerTest {
    @Test
    fun staleIdsAreRecordedIdsMissingFromCurrentPlans() {
        // 同期・インポートで消えた予定（2, 4）だけが掃除対象になる。
        assertEquals(
            setOf(2L, 4L),
            staleScheduledPlanIds(setOf("1", "2", "3", "4"), listOf(1L, 3L)).toSet()
        )
    }

    @Test
    fun nothingIsStaleWhenLedgerMatchesCurrentPlans() {
        assertEquals(emptyList<Long>(), staleScheduledPlanIds(setOf("1", "2"), listOf(2L, 1L)))
        assertEquals(emptyList<Long>(), staleScheduledPlanIds(emptySet(), listOf(1L)))
        assertEquals(emptyList<Long>(), staleScheduledPlanIds(emptySet(), emptyList()))
    }

    @Test
    fun allRecordedIdsAreStaleWhenNoPlansRemain() {
        assertEquals(
            setOf(7L, 8L),
            staleScheduledPlanIds(setOf("7", "8"), emptyList()).toSet()
        )
    }

    @Test
    fun brokenLedgerEntriesAreIgnored() {
        // 数値でない壊れたエントリは掃除対象に含めず、台帳上書きで消える。
        assertEquals(
            listOf(2L),
            staleScheduledPlanIds(setOf("1", "2", "broken", ""), listOf(1L))
        )
    }

    @Test
    fun scheduledPlanIdsWithAddsOnlyNewIds() {
        assertEquals(setOf("1", "2"), scheduledPlanIdsWith(setOf("1"), 2L))
        assertEquals(setOf("5"), scheduledPlanIdsWith(emptySet(), 5L))
        val recorded = setOf("1", "2")
        // 既に載っているIDでは集合を変えず、不要な台帳書き込みを避ける。
        assertSame(recorded, scheduledPlanIdsWith(recorded, 2L))
    }
}
