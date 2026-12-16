package jp.linkserver.nittcsc.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarDayRulesTest {
    private val normal = SchedulePresetCalendarRule("normal", "通常時程", isDefault = true)
    private val short = SchedulePresetCalendarRule("short", "短縮時程", pattern = "短縮|4時間授業")
    private val rules = listOf(normal, short)

    @Test fun fourPeriodDayMatchesShortPreset() {
        assertEquals(
            SchedulePresetDecision.Matched("short"),
            decideSchedulePreset(rules, listOf(CalendarDayEvent("4時間授業")))
        )
    }

    @Test fun fullWidthAndSpacesAreNormalized() {
        assertEquals(
            SchedulePresetDecision.Matched("short"),
            decideSchedulePreset(rules, listOf(CalendarDayEvent("４ 時間授業（午前のみ）")))
        )
        assertTrue(calendarRuleMatches("短縮", CalendarDayEvent("行事", "短縮時程で実施")))
    }

    @Test fun noMatchFallsBackToDefault() {
        assertEquals(
            SchedulePresetDecision.Default("normal"),
            decideSchedulePreset(rules, listOf(CalendarDayEvent("通常授業")))
        )
        assertEquals(
            SchedulePresetDecision.Default("normal"),
            decideSchedulePreset(rules, emptyList())
        )
    }

    @Test fun noMatchWithoutDefaultKeepsCurrent() {
        assertEquals(
            SchedulePresetDecision.NoMatch,
            decideSchedulePreset(listOf(short), listOf(CalendarDayEvent("通常授業")))
        )
    }

    @Test fun ambiguousMatchKeepsCurrent() {
        val other = SchedulePresetCalendarRule("other", "行事時程", pattern = "短縮")
        assertEquals(
            SchedulePresetDecision.Ambiguous(listOf("short", "other")),
            decideSchedulePreset(listOf(short, other), listOf(CalendarDayEvent("短縮授業")))
        )
    }

    @Test fun presetNameUsedWhenPatternBlank() {
        val named = SchedulePresetCalendarRule("named", "4時間授業")
        assertEquals(
            SchedulePresetDecision.Matched("named"),
            decideSchedulePreset(listOf(normal, named), listOf(CalendarDayEvent("本日は4時間授業です")))
        )
        // 判定文字列も既定も未設定なら、プリセット名だけでは自動切替しない（オプトイン）。
        assertEquals(
            SchedulePresetDecision.NoMatch,
            decideSchedulePreset(listOf(named), listOf(CalendarDayEvent("本日は4時間授業です")))
        )
    }

    @Test fun invalidRegexFallsBackToLiteral() {
        assertTrue(calendarRuleMatches("短縮[", CalendarDayEvent("短縮[授業")))
        assertFalse(calendarRuleMatches("短縮[", CalendarDayEvent("短縮授業")))
        assertFalse(calendarRuleMatches("", CalendarDayEvent("短縮授業")))
        // \S が正規化で \s に化けないこと
        assertTrue(calendarRuleMatches("\\S+授業", CalendarDayEvent("短縮授業")))
        assertFalse(calendarRuleMatches("\\s授業", CalendarDayEvent("短縮授業")))
    }

    @Test fun emptyMatchingPatternsAreRejectedAndNeverMatch() {
        for (pattern in listOf("短縮|", "()", ".*", "^", "(短縮)?")) {
            assertEquals("matches_empty", validateCalendarRulePattern(pattern))
            assertFalse(calendarRuleMatches(pattern, CalendarDayEvent("通常授業")))
            assertFalse(calendarRuleMatches(pattern, CalendarDayEvent("短縮授業")))
        }
        assertEquals("invalid_regex", validateCalendarRulePattern("短縮["))
        assertEquals("too_long", validateCalendarRulePattern("あ".repeat(201)))
        assertNull(validateCalendarRulePattern(""))
        assertNull(validateCalendarRulePattern("短縮|4時間授業"))
        assertNull(validateCalendarRulePattern("^短縮"))
    }

    @Test fun optInRequiresPatternOrDefault() {
        assertFalse(isSchedulePresetAutoSwitchOptedIn(emptyList()))
        assertFalse(
            isSchedulePresetAutoSwitchOptedIn(
                listOf(SchedulePresetCalendarRule("a", "通常時程"))
            )
        )
        assertTrue(isSchedulePresetAutoSwitchOptedIn(rules))
        assertTrue(isSchedulePresetAutoSwitchOptedIn(listOf(short)))
    }
}
