package jp.linkserver.nittcsc.update

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkUpdateProfileTest {

    @Test
    fun apkUpdatesComeFromForkRepository() {
        assertEquals("matchadaisuke", ApkUpdateProfile.repository.owner)
        assertEquals("NITTC_Scheduler-fork", ApkUpdateProfile.repository.name)
    }
}
