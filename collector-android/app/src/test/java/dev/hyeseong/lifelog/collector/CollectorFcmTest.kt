package dev.hyeseong.lifelog.collector

import dev.hyeseong.lifelog.collector.core.CollectorFcm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectorFcmTest {
    @Test
    fun configured_and_token_cache_work() {
        assertTrue(CollectorFcm.configured)
        assertEquals("secondbrain-edfce", BuildConfig.FCM_PROJECTID)

        CollectorFcm.cacheToken("tok-abc")
        assertEquals("tok-abc", CollectorFcm.peekCachedToken())
        CollectorFcm.cacheToken(null)
        CollectorFcm.cacheToken("   ")
        assertEquals("tok-abc", CollectorFcm.peekCachedToken())
    }
}
