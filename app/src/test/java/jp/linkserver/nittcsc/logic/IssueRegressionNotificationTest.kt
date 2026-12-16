package jp.linkserver.nittcsc.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

/**
 * Issue #9「あと0分で開始すると0分前に通知来る」と
 * #6「最新の通知のみ保持する」の前提となる通知タイミング／配信判定の回帰テスト。
 *
 * #9 の理想は「指定した時刻に通知が来る」。0分前指定では開始時刻ちょうどに
 * 通常通知だけが1回分スケジュールされ、Live Updates の前倒しで早まらないこと、
 * 設定値が範囲外でも時刻が暴れないことを固定する。
 * #6 の「同じ通知IDで上書き」は通知ID採番側の実装が前提のため、ここでは
 * 同じ授業の配信記録が二重送信を防ぐ（最新だけが残る土台）ことを固定する。
 */
class IssueRegressionNotificationTest {
    private val start = LocalDateTime.of(2026, 11, 9, 8, 40)

    @Test
    fun zeroMinutesBeforeNotifiesExactlyAtStart() {
        for (liveEnabled in listOf(false, true)) {
            for (liveSupported in listOf(false, true)) {
                val timing = lessonReminderTiming(start, 0, liveEnabled, liveSupported, 5)
                assertEquals(start, timing.standardAt)
                assertNull(timing.liveAt)
                assertNull(timing.liveEndsAt)
                assertEquals(0, timing.liveDurationSeconds)
            }
        }
    }

    @Test
    fun outOfRangeMinutesAreClampedInsteadOfShiftingNotification() {
        // 負値は0分（開始時刻ちょうど）として扱い、開始後に遅れて通知しない。
        assertEquals(start, lessonReminderTiming(start, -5, false, false, 0).standardAt)
        // 上限360分を超えても前倒しし過ぎない。
        assertEquals(
            start.minusMinutes(360),
            lessonReminderTiming(start, 10_000, false, false, 0).standardAt
        )
    }

    @Test
    fun positiveMinutesStillNotifyBeforeStart() {
        assertEquals(
            start.minusMinutes(5),
            lessonReminderTiming(start, 5, false, false, 0).standardAt
        )
    }

    @Test
    fun alreadySentStandardNotificationIsNotSentAgain() {
        val sent = LessonDeliveryRecord("2026-11-09|0", standardSent = true)
        assertEquals(
            LessonStandardDelivery.DONE,
            lessonStandardDelivery(
                record = sent,
                liveSignature = "sig",
                liveAvailable = false,
                liveVisible = false,
                nowElapsed = 100_000L,
                bootCount = 1,
                sinceStandardAtMillis = 0L
            )
        )
    }
}
