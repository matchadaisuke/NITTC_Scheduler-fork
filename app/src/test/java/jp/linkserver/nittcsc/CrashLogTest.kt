package jp.linkserver.nittcsc

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashLogTest {

    private val separator = "\n----- crash -----\n"

    @Test
    fun appendsToEmptyLog() {
        assertEquals("entry1", trimCrashLogEntries("", "entry1", 20, separator))
    }

    @Test
    fun keepsOnlyLatestEntriesUpToLimit() {
        var log = ""
        repeat(25) { index ->
            log = trimCrashLogEntries(log, "entry$index", 20, separator)
        }
        val entries = log.split(separator)
        assertEquals(20, entries.size)
        assertEquals("entry5", entries.first())
        assertEquals("entry24", entries.last())
    }

    @Test
    fun limitOfOneKeepsOnlyNewest() {
        assertEquals("new", trimCrashLogEntries("old", "new", 1, separator))
    }
}
