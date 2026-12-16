package jp.linkserver.nittcsc.logic

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class LessonReminderTimingTest {
    private val start = LocalDateTime.of(2026, 11, 9, 8, 40)

    @Test fun standardTimeIsIndependentOfLiveAvailability() {
        for (supported in listOf(false, true)) for (enabled in listOf(false, true)) {
            val timing = lessonReminderTiming(start, 10, enabled, supported, 5)
            assertEquals(start.minusMinutes(10), timing.standardAt)
            assertEquals(if (supported && enabled) start.minusMinutes(15) else null, timing.liveAt)
            assertEquals(if (supported && enabled) start.minusMinutes(5) else null, timing.liveEndsAt)
            assertEquals(if (supported && enabled) 600 else 0, timing.liveDurationSeconds)
        }
    }

    @Test fun zeroMinutesOnlySchedulesStandardAtStart() {
        assertEquals(LessonReminderTiming(start, null), lessonReminderTiming(start, 0, true, true, 5))
    }

    @Test fun threeMinutesEarlyMovesEndAndKeepsTenMinuteDuration() {
        val timing = lessonReminderTiming(start, 10, true, true, 3)
        assertEquals(start.withHour(8).withMinute(27), timing.liveAt)
        assertEquals(start.withHour(8).withMinute(37), timing.liveEndsAt)
        assertEquals(600, timing.liveDurationSeconds)
        assertEquals(start.minusMinutes(10), timing.standardAt)
    }

    @Test fun pastNotificationIsNotRescheduledForCatchUp() {
        val notificationAt = start.minusMinutes(10)
        assertTrue(shouldScheduleLessonNotification(notificationAt.minusSeconds(1), notificationAt))
        assertTrue(shouldScheduleLessonNotification(notificationAt, notificationAt))
        // 指定時刻直後の再登録では発火済み配信を取り消さない。
        assertTrue(shouldScheduleLessonNotification(notificationAt.plusSeconds(60), notificationAt))
        assertFalse(shouldScheduleLessonNotification(notificationAt.plusSeconds(61), notificationAt))
        // 授業開始時刻に再登録しても「あと0分」の追い付き通知は登録しない。
        assertFalse(shouldScheduleLessonNotification(start, notificationAt))
    }

    @Test fun deliveryStopsAtTargetUnlessZeroMinutes() {
        val notificationAt = start.minusMinutes(1)
        assertFalse(shouldDeliverLessonNotification(notificationAt.minusSeconds(1), notificationAt, start))
        assertTrue(shouldDeliverLessonNotification(notificationAt, notificationAt, start))
        assertTrue(shouldDeliverLessonNotification(start.minusSeconds(1), notificationAt, start))
        assertFalse(shouldDeliverLessonNotification(start, notificationAt, start))
        assertFalse(shouldDeliverLessonNotification(start.plusSeconds(30), notificationAt, start))
        // 0分前設定は開始時刻ちょうど〜60秒の遅延まで許容する。
        assertTrue(shouldDeliverLessonNotification(start, start, start))
        assertTrue(shouldDeliverLessonNotification(start.plusSeconds(60), start, start))
        assertFalse(shouldDeliverLessonNotification(start.plusSeconds(61), start, start))
    }

    @Test fun zeroEarlyUsesActualStartAsEnd() {
        val timing = lessonReminderTiming(start, 10, true, true, 0)
        assertEquals(start.withMinute(30), timing.liveAt)
        assertEquals(start, timing.liveEndsAt)
        assertEquals(600, timing.liveDurationSeconds)
    }
}
