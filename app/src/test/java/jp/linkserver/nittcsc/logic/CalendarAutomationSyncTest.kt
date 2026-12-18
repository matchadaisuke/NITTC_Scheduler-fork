package jp.linkserver.nittcsc.logic

import jp.linkserver.nittcsc.data.DayType
import jp.linkserver.nittcsc.data.DayTypeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CalendarAutomationSyncTest {
    private val now = 1_800_000_000_000L
    private val saturday = LocalDate.of(2026, 12, 19)

    private fun remotePayload(
        generatedAt: Long = now - 60_000L,
        source: String = "other-device",
    ) = CalendarAutomationPayload(
        sourceDeviceId = source,
        generatedAtMillis = generatedAt,
        dayReadable = true,
        daySignals = mapOf(saturday to CalendarDaySignal.SCHOOL),
        dayRangeStart = LocalDate.of(2026, 4, 1),
        dayRangeEnd = LocalDate.of(2027, 3, 31),
        scheduleDate = LocalDate.of(2026, 12, 18),
        scheduleKind = CalendarScheduleDecisionKind.MATCHED,
        schedulePresetId = "preset-4h",
    )

    @Test
    fun remoteSignalsApplyWhenLocalCannotRead() {
        val local = CalendarDayOverrideState() // 無効・未読
        val effective = CalendarAutomationSync.effectiveDayState(local, remotePayload(), now)
        assertTrue(effective.active)
        assertTrue(effective.fromRemote)
        val resolved = CalendarDayOverride.resolveDayTypeEntity(
            stored = DayTypeEntity(date = saturday, dayType = DayType.HOLIDAY),
            date = saturday,
            state = effective,
            enableSaturdayClasses = false,
            isLongBreak = false,
        )
        assertEquals(DayType.A, resolved.dayType)
    }

    @Test
    fun localReadableWinsOverRemote() {
        val local = CalendarDayOverrideState(
            config = CalendarDayOverrideConfig(enabled = true),
            signals = emptyMap(),
            readable = true,
        )
        val effective = CalendarAutomationSync.effectiveDayState(local, remotePayload(), now)
        assertFalse(effective.fromRemote)
        assertTrue(effective.signals.isEmpty())
    }

    @Test
    fun expiredRemoteIsIgnored() {
        val stale = remotePayload(generatedAt = now - CalendarAutomationSync.FRESHNESS_TTL_MILLIS - 1)
        val effective = CalendarAutomationSync.effectiveDayState(
            CalendarDayOverrideState(), stale, now
        )
        assertFalse(effective.active)
    }

    @Test
    fun manualDayTypeIsProtectedFromRemoteSignals() {
        val effective = CalendarAutomationSync.effectiveDayState(
            CalendarDayOverrideState(), remotePayload(), now
        )
        val resolved = CalendarDayOverride.resolveDayTypeEntity(
            stored = DayTypeEntity(date = saturday, dayType = DayType.B),
            date = saturday,
            state = effective,
            enableSaturdayClasses = true,
            isLongBreak = false,
        )
        assertEquals(DayType.B, resolved.dayType)
    }

    @Test
    fun outsideRemoteRangeSaturdayRuleDoesNotApply() {
        val effective = CalendarAutomationSync.effectiveDayState(
            CalendarDayOverrideState(), remotePayload(), now
        )
        val outside = LocalDate.of(2027, 4, 3) // 土曜、範囲外
        val resolved = CalendarDayOverride.resolveDayTypeEntity(
            stored = DayTypeEntity(date = outside, dayType = DayType.A),
            date = outside,
            state = effective,
            enableSaturdayClasses = true,
            isLongBreak = false,
        )
        assertEquals(DayType.A, resolved.dayType)
    }

    @Test
    fun acceptRemoteRejectsOwnStaleAndEmpty() {
        assertTrue(
            CalendarAutomationSync.shouldAcceptRemote(remotePayload(), null, "my-device", now)
        )
        assertFalse(
            CalendarAutomationSync.shouldAcceptRemote(
                remotePayload(source = "my-device"), null, "my-device", now
            )
        )
        assertFalse(
            CalendarAutomationSync.shouldAcceptRemote(
                remotePayload(generatedAt = now - 120_000L),
                remotePayload(generatedAt = now - 60_000L),
                "my-device",
                now,
            )
        )
        assertFalse(
            CalendarAutomationSync.shouldAcceptRemote(
                CalendarAutomationPayload(), null, "my-device", now
            )
        )
    }

    @Test
    fun dayTombstoneIsAcceptedAndClearsRemoteSignals() {
        val tombstone = remotePayload(generatedAt = now - 30_000L).copy(
            dayReadable = false,
            daySignals = emptyMap(),
            dayRangeStart = null,
            dayRangeEnd = null,
            dayDecisionIssued = true,
            scheduleDate = null,
            scheduleKind = null,
            schedulePresetId = null,
            scheduleDecisionIssued = false,
        )
        assertTrue(tombstone.hasContent)
        assertTrue(
            CalendarAutomationSync.shouldAcceptRemote(
                tombstone, remotePayload(), "my-device", now
            )
        )
        val effective = CalendarAutomationSync.effectiveDayState(
            CalendarDayOverrideState(), tombstone, now
        )
        assertFalse(effective.active)
    }

    @Test
    fun scheduleTombstoneIsReturnedForRestore() {
        val tombstone = remotePayload().copy(
            scheduleDate = null,
            scheduleKind = null,
            schedulePresetId = null,
            scheduleDecisionIssued = true,
        )
        assertTrue(tombstone.hasContent)
        assertEquals(
            tombstone,
            CalendarAutomationSync.remoteScheduleDecisionFor(
                tombstone,
                LocalDate.of(2026, 12, 18),
                localScheduleReadable = false,
                nowMillis = now,
            )
        )
    }

    @Test
    fun remoteScheduleDecisionOnlyForTodayAndWhenLocalUnreadable() {
        val today = LocalDate.of(2026, 12, 18)
        assertEquals(
            "preset-4h",
            CalendarAutomationSync.remoteScheduleDecisionFor(
                remotePayload(), today, localScheduleReadable = false, nowMillis = now
            )?.schedulePresetId
        )
        assertNull(
            CalendarAutomationSync.remoteScheduleDecisionFor(
                remotePayload(), today, localScheduleReadable = true, nowMillis = now
            )
        )
        assertNull(
            CalendarAutomationSync.remoteScheduleDecisionFor(
                remotePayload(), today.plusDays(1), localScheduleReadable = false, nowMillis = now
            )
        )
    }
}
