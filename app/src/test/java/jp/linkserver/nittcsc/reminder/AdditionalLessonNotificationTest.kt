package jp.linkserver.nittcsc.reminder

import jp.linkserver.nittcsc.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AdditionalLessonNotificationTest {
    @Test
    fun publicVersionTitleMatchesTriggerMoment() {
        // 終了前通知（end1/end2）のロック画面表示が「授業が始まります」にならないこと。
        assertEquals(
            R.string.lesson_start_notification_title,
            additionalLessonPublicTitleRes(AdditionalNotificationMoment.START)
        )
        assertEquals(
            R.string.lesson_end_notification_title,
            additionalLessonPublicTitleRes(AdditionalNotificationMoment.END)
        )
        assertNotEquals(
            additionalLessonPublicTitleRes(AdditionalNotificationMoment.START),
            additionalLessonPublicTitleRes(AdditionalNotificationMoment.END)
        )
    }
}
