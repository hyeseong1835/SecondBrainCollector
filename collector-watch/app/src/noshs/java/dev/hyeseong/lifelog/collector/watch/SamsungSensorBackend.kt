package dev.hyeseong.lifelog.collector.watch

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.roundToInt

/**
 * app/libs/samsung-health-sensor-api*.aar가 없을 때 사용하는 Wear OS 표준 심박 센서 폴백 구현.
 * IBI가 노출되지 않으므로 심박(HR) 기반 추정 스트레스 지수를 계산한다.
 */
class SamsungSensorBackend : SensorBackend, SensorEventListener {
    override val modeLabel: String = "표준 심박 폴백 (SDK .aar 없음)"
    override val usesSamsungIbi: Boolean = false

    private var sm: SensorManager? = null
    private var hrCallback: ((Int) -> Unit)? = null
    private var logFn: ((String) -> Unit)? = null

    override fun start(
        context: Context,
        onIbi: (ibiList: List<Int>, hrBpm: Int?) -> Unit,
        onHrOnly: (hrBpm: Int) -> Unit,
        onLog: (String) -> Unit,
    ) {
        logFn = onLog
        hrCallback = onHrOnly
        val mgr = context.getSystemService(SensorManager::class.java)
        val sensor = mgr?.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (sensor == null) {
            onLog("TYPE_HEART_RATE 센서를 찾지 못했습니다.")
            return
        }
        sm = mgr
        val ok = mgr.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        onLog(if (ok) "표준 심박 센서 리스너 시작" else "심박 센서 등록 실패")
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_HEART_RATE || event.values.isEmpty()) return
        val bpm = event.values[0].roundToInt()
        if (bpm in 35..220) {
            hrCallback?.invoke(bpm)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun stop() {
        try { sm?.unregisterListener(this) } catch (_: Exception) {}
        sm = null
        hrCallback = null
        logFn?.invoke("표준 심박 센서 중지")
    }
}
