package jp.linkserver.nittcsc.reminder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestReminderNotificationTest {
    @Test
    fun reminderChannelsArePrunedExceptTheKeptLatest() {
        assertTrue(
            shouldCancelActiveReminder(
                "task_reminders", false, null, 42,
                LatestReminderNotification.TAG, LatestReminderNotification.ID
            )
        )
        assertTrue(
            shouldCancelActiveReminder(
                "lesson_start_notifications", false, "old", 7,
                LatestReminderNotification.TAG, LatestReminderNotification.ID
            )
        )
        assertFalse(
            shouldCancelActiveReminder(
                "plan_reminders", false,
                LatestReminderNotification.TAG, LatestReminderNotification.ID,
                LatestReminderNotification.TAG, LatestReminderNotification.ID
            )
        )
    }

    @Test
    fun ongoingLiveUpdatesAndNonReminderChannelsAreNeverPruned() {
        // Live Updates は授業チャンネルの常駐通知なので消さない。
        assertFalse(
            shouldCancelActiveReminder(
                "lesson_start_notifications", true, null, 1_040_000,
                LatestReminderNotification.TAG, LatestReminderNotification.ID
            )
        )
        // ダウンロード進捗・更新・デバッグ通知は対象外。
        assertFalse(isPrunableReminder("model_download_channel_default", false))
        assertFalse(isPrunableReminder("reminder_debug", false))
        assertFalse(isPrunableReminder(null, false))
    }

    @Test
    fun sameOwnerRepostDoesNotReAlertButDifferentOwnerDoes() {
        // Alarm直接配信＋フォールバックWorkerの同一owner再投稿では再アラートしない。
        assertFalse(shouldClearOnlyAlertOnce("additional:2026-11-09:1:start2", "additional:2026-11-09:1:start2"))
        assertFalse(shouldClearOnlyAlertOnce("plan:7", "plan:7"))
        // 別ownerの最新通知では再アラートする。未保存（初回）も再アラート側。
        assertTrue(shouldClearOnlyAlertOnce("plan:7", "plan:8"))
        assertTrue(shouldClearOnlyAlertOnce("plan:7", "task:7:MANUAL"))
        assertTrue(shouldClearOnlyAlertOnce(null, "plan:7"))
    }

    @Test
    fun ownerMatchingIsExactUnlessPrefixIsRequested() {
        assertTrue(latestOwnerMatches("task:3:MANUAL", "task:3:MANUAL", false))
        assertFalse(latestOwnerMatches("task:3:DAY_BEFORE", "task:3:MANUAL", false))
        assertTrue(latestOwnerMatches("task:3:DAY_BEFORE", "task:3:", true))
        assertFalse(latestOwnerMatches("task:30:MANUAL", "task:3:", true))
        assertFalse(latestOwnerMatches(null, "task:3:", true))
    }
}
