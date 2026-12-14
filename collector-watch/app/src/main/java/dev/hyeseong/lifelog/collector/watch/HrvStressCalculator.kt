package dev.hyeseong.lifelog.collector.watch

import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class StressSample(
    val timestampMs: Long,
    val stressScore: Double,
    val rmssdMs: Double?,
    val sdnnMs: Double?,
    val heartRateBpm: Double?,
    val sampleCount: Int,
    val mode: String,
)

/**
 * 갤럭시 워치5 IBI(Inter-Beat Interval, ms)로부터 RMSSD·SDNN(HRV)과 0~100 스트레스 지수를 계산한다.
 * - 생리적 범위(300~2000ms) 및 중앙값 대비 ±20% 초과 아티팩트를 제거한다.
 * - 최소 15개 이상의 유효 IBI가 있어야 계산한다.
 * - SDK .aar 없이 표준 심박 센서만 사용할 때는 HR 기반 폴백 추정치를 계산한다.
 */
object HrvStressCalculator {
    private const val MIN_IBI_MS = 300
    private const val MAX_IBI_MS = 2000
    private const val MIN_VALID_IBI_COUNT = 15
    private const val MIN_HR_BPM = 35
    private const val MAX_HR_BPM = 220
    private const val MIN_VALID_HR_COUNT = 3

    fun computeFromIbi(ibiMs: List<Int>, hrBpm: Double?, timestampMs: Long): StressSample? {
        val phys = ibiMs.filter { it in MIN_IBI_MS..MAX_IBI_MS }
        if (phys.size < MIN_VALID_IBI_COUNT) return null

        val sorted = phys.sorted()
        val median = sorted[sorted.size / 2].toDouble()
        val low = median * 0.8
        val high = median * 1.2
        val clean = phys.filter { it.toDouble() in low..high }
        if (clean.size < MIN_VALID_IBI_COUNT) return null

        var sumSqDiff = 0.0
        var diffCount = 0
        for (i in 1 until clean.size) {
            val d = (clean[i] - clean[i - 1]).toDouble()
            sumSqDiff += d * d
            diffCount++
        }
        if (diffCount == 0) return null

        val rmssd = sqrt(sumSqDiff / diffCount)
        val meanIbi = clean.average()
        val variance = clean.sumOf { val x = it - meanIbi; x * x } / clean.size
        val sdnn = sqrt(variance)

        // ln(RMSSD)는 대체로 1.79(6ms, 극심한 스트레스) ~ 4.79(120ms, 매우 편안) 분포
        val lnMin = ln(6.0)
        val lnMax = ln(120.0)
        val lnVal = ln(rmssd.coerceIn(6.0, 130.0))
        val norm = ((lnMax - lnVal) / (lnMax - lnMin)).coerceIn(0.0, 1.0)
        val stress = round1(norm * 100.0)
        val derivedHr = hrBpm ?: round1(60_000.0 / meanIbi)

        return StressSample(
            timestampMs = timestampMs,
            stressScore = stress,
            rmssdMs = round1(rmssd),
            sdnnMs = round1(sdnn),
            heartRateBpm = round1(derivedHr),
            sampleCount = clean.size,
            mode = "ibi_hrv",
        )
    }

    fun computeFallbackFromHr(hrReadings: List<Int>, timestampMs: Long): StressSample? {
        val valid = hrReadings.filter { it in MIN_HR_BPM..MAX_HR_BPM }
        if (valid.size < MIN_VALID_HR_COUNT) return null

        val meanHr = valid.average()
        val norm = ((meanHr - 55.0) / (115.0 - 55.0)).coerceIn(0.0, 1.0)
        val stress = round1(10.0 + norm * 85.0).coerceIn(0.0, 100.0)

        return StressSample(
            timestampMs = timestampMs,
            stressScore = stress,
            rmssdMs = null,
            sdnnMs = null,
            heartRateBpm = round1(meanHr),
            sampleCount = valid.size,
            mode = "hr_fallback",
        )
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
}
