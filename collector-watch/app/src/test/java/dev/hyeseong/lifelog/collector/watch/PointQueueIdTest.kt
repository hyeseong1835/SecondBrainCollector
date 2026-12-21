package dev.hyeseong.lifelog.collector.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class PointQueueIdTest {
    private fun referenceUuid5(ns: UUID, name: String): UUID {
        val md = MessageDigest.getInstance("SHA-1")
        val nsBytes = ByteArray(16)
        var msb = ns.mostSignificantBits
        var lsb = ns.leastSignificantBits
        for (i in 7 downTo 0) { nsBytes[i] = (msb and 0xff).toByte(); msb = msb ushr 8 }
        for (i in 15 downTo 8) { nsBytes[i] = (lsb and 0xff).toByte(); lsb = lsb ushr 8 }
        md.update(nsBytes)
        md.update(name.toByteArray(Charsets.UTF_8))
        val h = md.digest()
        h[6] = ((h[6].toInt() and 0x0F) or 0x50).toByte()
        h[8] = ((h[8].toInt() and 0x3F) or 0x80).toByte()
        var outMsb = 0L
        var outLsb = 0L
        for (i in 0 until 8) outMsb = (outMsb shl 8) or (h[i].toLong() and 0xff)
        for (i in 8 until 16) outLsb = (outLsb shl 8) or (h[i].toLong() and 0xff)
        return UUID(outMsb, outLsb)
    }

    @Test
    fun pyIso_formats_zero_and_fractional_ms_like_IdsKt() {
        assertEquals("2026-12-21T12:00:00+00:00", PointQueue.pyIso(Instant.parse("2026-12-21T12:00:00Z")))
        assertEquals("2026-12-21T12:00:00.123000+00:00", PointQueue.pyIso(Instant.parse("2026-12-21T12:00:00.123Z")))
        assertEquals("2026-12-21T12:00:00.005000+00:00", PointQueue.pyIso(Instant.parse("2026-12-21T12:00:00.005Z")))
    }

    @Test
    fun healthPointId_matches_IdsKt_uuid5_convention() {
        val ns = UUID.fromString("7d1b3c2e-5a4f-4e8b-9c6d-2f1e0a9b8c7d")
        val tZero = Instant.parse("2026-12-21T12:00:00Z")
        val tFrac = Instant.parse("2026-12-21T12:00:00.123Z")

        val expectedZero = referenceUuid5(ns, "health\u001fwatch5\u001fpoint\u001f2026-12-21T12:00:00+00:00\u001f[\"stress\"]")
        val actualZero = PointQueue.healthPointId("watch5", tZero, "stress")
        assertEquals(expectedZero, actualZero)
        assertEquals(5, actualZero.version())
        assertEquals(2, actualZero.variant())

        val expectedFrac = referenceUuid5(ns, "health\u001fwatch-pro\u001fpoint\u001f2026-12-21T12:00:00.123000+00:00\u001f[\"hrv_rmssd\"]")
        val actualFrac = PointQueue.healthPointId("watch-pro", tFrac, "hrv_rmssd")
        assertEquals(expectedFrac, actualFrac)

        // Determinism and sensitivity to device/metric/timestamp
        assertEquals(actualZero, PointQueue.healthPointId("watch5", tZero, "stress"))
        assertNotEquals(actualZero, PointQueue.healthPointId("watch6", tZero, "stress"))
        assertNotEquals(actualZero, PointQueue.healthPointId("watch5", tZero, "heart_rate"))
        assertNotEquals(actualZero, PointQueue.healthPointId("watch5", tFrac, "stress"))
    }
}
