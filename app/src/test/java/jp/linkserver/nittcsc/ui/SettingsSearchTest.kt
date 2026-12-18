package jp.linkserver.nittcsc.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchTest {
    @Test
    fun matchesTitleDescriptionAndCategory() {
        assertTrue(settingsSearchMatches("土曜", "土曜授業", "オンにすると土曜日の時間割を表示", "時間割"))
        assertTrue(settingsSearchMatches("MEGA", "MEGA同期", "端末間同期", "同期"))
        assertTrue(settingsSearchMatches("通知", "授業開始", "", "通知"))
    }

    @Test
    fun spaceSeparatedTermsAreAnd() {
        assertTrue(settingsSearchMatches("カレンダー 自動", "登校日・休日の自動判定", "カレンダーを読む", "カレンダー自動化"))
        assertFalse(settingsSearchMatches("カレンダー 通知", "登校日・休日の自動判定", "カレンダーを読む", "カレンダー自動化"))
    }

    @Test
    fun blankQueryMatchesNothing() {
        assertFalse(settingsSearchMatches("", "土曜授業"))
        assertFalse(settingsSearchMatches("  ", "土曜授業"))
    }

    @Test
    fun entriesCoverAllCategories() {
        val destinations = settingsSearchEntries.mapNotNull { it.destination }.toSet()
        assertTrue(SettingsDestination.TIMETABLE in destinations)
        assertTrue(SettingsDestination.NOTIFICATIONS in destinations)
        assertTrue(SettingsDestination.CALENDAR_AUTOMATION in destinations)
        assertTrue(SettingsDestination.SYNC in destinations)
        assertTrue(SettingsDestination.DISPLAY in destinations)
        assertTrue(SettingsDestination.DATA in destinations)
        assertTrue(SettingsDestination.EXPERIMENTAL in destinations)
    }
}
