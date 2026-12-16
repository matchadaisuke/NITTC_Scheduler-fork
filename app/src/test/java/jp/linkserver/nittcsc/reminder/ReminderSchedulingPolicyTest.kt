package jp.linkserver.nittcsc.reminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class ReminderSchedulingPolicyTest {
    @Test
    fun fallbackDoesNotWaitAFullMinute() {
        val at = LocalDateTime.of(2026, 11, 9, 8, 39)
        // 1分前設定でAlarm経路が失敗しても、開始時刻(8:40)ちょうどまで待たない。
        assertEquals(at.plusSeconds(15), ReminderSchedulingPolicy.fallbackAt(at, true))
        assertEquals(at, ReminderSchedulingPolicy.fallbackAt(at, false))
    }

    @Test
    fun rebuildGraceKeepsJustPassedNotificationsForSixtySeconds() {
        val now = LocalDateTime.of(2026, 11, 9, 8, 40)
        // 未来・ちょうど・猶予内（60秒まで）は登録を残し、猶予外は残さない。
        assertTrue(ReminderSchedulingPolicy.shouldScheduleAfterRebuild(now, now.plusMinutes(5)))
        assertTrue(ReminderSchedulingPolicy.shouldScheduleAfterRebuild(now, now))
        assertTrue(ReminderSchedulingPolicy.shouldScheduleAfterRebuild(now, now.minusSeconds(60)))
        assertFalse(ReminderSchedulingPolicy.shouldScheduleAfterRebuild(now, now.minusSeconds(61)))
    }

    @Test
    fun pastPlanReminderDeliversWithinGraceAndOtherwiseOnlyCancelsReservation() {
        val now = LocalDateTime.of(2026, 11, 9, 8, 40)
        assertEquals(
            ReminderSchedulingPolicy.PastReminderAction.DELIVER_NOW,
            ReminderSchedulingPolicy.pastReminderAction(now, now.minusSeconds(30))
        )
        // 猶予外は予約だけ解除し、表示中の通知は消さない側に倒す。
        assertEquals(
            ReminderSchedulingPolicy.PastReminderAction.CANCEL_RESERVATION_ONLY,
            ReminderSchedulingPolicy.pastReminderAction(now, now.minusMinutes(5))
        )
    }

    @Test
    fun lessonAlarmWindowLeavesCapacityForTaskAndPlanReminders() {
        assertTrue(ReminderSchedulingPolicy.WORST_CASE_LESSON_ALARM_COUNT <= 200)
    }
}
