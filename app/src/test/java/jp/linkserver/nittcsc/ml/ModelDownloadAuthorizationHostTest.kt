package jp.linkserver.nittcsc.ml

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadAuthorizationHostTest {

    @Test
    fun huggingFaceHostsAreAllowed() {
        assertTrue(isModelDownloadAuthorizationHostAllowed("huggingface.co", null))
        assertTrue(isModelDownloadAuthorizationHostAllowed("cdn-lfs.huggingface.co", "huggingface.co"))
        assertTrue(isModelDownloadAuthorizationHostAllowed("hf.co", null))
        assertTrue(isModelDownloadAuthorizationHostAllowed("cas-bridge.xethub.hf.co", "huggingface.co"))
    }

    @Test
    fun sameInitialHostIsAllowedCaseInsensitively() {
        assertTrue(isModelDownloadAuthorizationHostAllowed("Models.Example.com", "models.example.com"))
    }

    @Test
    fun unrelatedAndLookalikeHostsAreRejected() {
        assertFalse(isModelDownloadAuthorizationHostAllowed("example.com", "huggingface.co"))
        assertFalse(isModelDownloadAuthorizationHostAllowed("evilhuggingface.co", "huggingface.co"))
        assertFalse(isModelDownloadAuthorizationHostAllowed("huggingface.co.evil.example", "huggingface.co"))
        assertFalse(isModelDownloadAuthorizationHostAllowed("evil-hf.co", "huggingface.co"))
        assertFalse(isModelDownloadAuthorizationHostAllowed("hf.co.evil.example", null))
    }
}
