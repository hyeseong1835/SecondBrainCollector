package dev.hyeseong.lifelog.collector.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HrvStressCalculatorTest {
    @Test
    fun relaxedHighHrvYieldsLowStress() {
        // 교대로 ±65ms 변동 -> RMSSD 높음(~130ms 수준이 되거나 ~80ms) -> 낮은 스트레스(< 25)
        val ibis = List(24) { idx -> if (idx % 2 == 0) 900 else 980 }
        val res = HrvStressCalculator.computeFromIbi(ibis, 64.0, 1_700_000_000_000L)
        assertNotNull(res)
        assertEquals("ibi_hrv", res!!.mode)
        assertTrue("Expected low stress < 25 but was ${res.stressScore}", res.stressScore < 25.0)
        assertNotNull(res.rmssdMs)
        assertTrue(res.rmssdMs!! > 60.0)
    }

    @Test
    fun rigidLowHrvYieldsHighStress() {
        // 매우 일정한 IBI(변동 ~10ms) -> RMSSD 낮음 -> 높은 스트레스(> 70)
        val ibis = List(24) { idx -> 700 + if (idx % 2 == 0) 5 else -5 }
        val res = HrvStressCalculator.computeFromIbi(ibis, 86.0, 1_700_000_000_000L)
        assertNotNull(res)
        assertTrue("Expected high stress > 70 but was ${res!!.stressScore}", res.stressScore > 70.0)
    }

    @Test
    fun ectopicAndOutOfRangeIbiAreFilteredOut() {
        val base = MutableList(20) { idx -> 850 + (idx % 3) * 15 }
        base.add(150)   // 생리적 범위 밖 (<300)
        base.add(2500)  // 생리적 범위 밖 (>2000)
        base.add(1400)  // 중앙값(865) 대비 +60% 이상 이상치 -> 제거 대상
        val res = HrvStressCalculator.computeFromIbi(base, null, 1_700_000_000_000L)
        assertNotNull(res)
        assertEquals(20, res!!.sampleCount)
        assertNotNull(res.heartRateBpm)
    }

    @Test
    fun insufficientSamplesReturnNull() {
        val ibis = List(10) { 850 }
        assertNull(HrvStressCalculator.computeFromIbi(ibis, 70.0, 1_700_000_000_000L))
    }

    @Test
    fun hrFallbackIsMonotonic() {
        val low = HrvStressCalculator.computeFallbackFromHr(listOf(58, 60, 62), 1_700_000_000_000L)
        val high = HrvStressCalculator.computeFallbackFromHr(listOf(98, 100, 102), 1_700_000_000_000L)
        assertNotNull(low)
        assertNotNull(high)
        assertEquals("hr_fallback", low!!.mode)
        assertNull(low.rmssdMs)
        assertTrue("Expected 100bpm stress > 60bpm stress", high!!.stressScore > low.stressScore)
    }
}
