package dev.hyeseong.lifelog.collector.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseLogicTest {
    private val sha = "a".repeat(64)
    private val json = """[{"app":"collector","versionCode":7,"versionName":"0.6.0","blobSha256":"$sha","bytes":10,"fileName":"c.apk","notes":null},
        {"app":"mobile","versionCode":25,"versionName":"0.15.3","blobSha256":"${sha.uppercase()}","bytes":99,"fileName":"","notes":"변경"}]"""

    @Test
    fun parse_picks_app_and_normalizes() {
        val r = ReleaseLogic.parse(json, "mobile")!!
        assertEquals(25, r.versionCode)
        assertEquals(sha, r.sha256)
        assertEquals("mobile-0.15.3.apk", r.fileName)
        assertEquals("변경", r.notes)
        assertNull(ReleaseLogic.parse(json, "collector")!!.notes)
    }

    @Test
    fun parse_rejects_missing_or_bad_sha() {
        assertNull(ReleaseLogic.parse("[]", "mobile"))
        assertNull(ReleaseLogic.parse("""[{"app":"mobile","versionCode":1,"versionName":"x","blobSha256":"abc"}]""", "mobile"))
    }

    @Test
    fun newer_and_interval() {
        assertTrue(ReleaseLogic.isNewer(24, 25))
        assertFalse(ReleaseLogic.isNewer(25, 25))
        assertFalse(ReleaseLogic.isNewer(26, 25))
        val h = 3_600_000L
        assertTrue(ReleaseLogic.shouldAutoCheck(100 * h, 0))
        assertFalse(ReleaseLogic.shouldAutoCheck(100 * h, 96 * h))
        assertTrue(ReleaseLogic.shouldAutoCheck(100 * h, 94 * h))
        assertTrue(ReleaseLogic.shouldAutoCheck(10 * h, 20 * h)) // 시계가 거꾸로 가면 확인
    }

    @Test
    fun sha_compare_ignores_case() {
        assertTrue(ReleaseLogic.sha256Matches(sha.uppercase(), sha))
        assertFalse(ReleaseLogic.sha256Matches("b".repeat(64), sha))
    }
}
