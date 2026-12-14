package dev.hyeseong.lifelog.collector.watch

import android.content.Context
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.ValueKey

/**
 * Samsung Health Sensor SDK(.aar) 존재 시 활성화되는 실제 IBI 연속 수집 백엔드.
 */
class SamsungSensorBackend : SensorBackend {
    override val modeLabel: String = "Samsung Sensor SDK (IBI)"
    override val usesSamsungIbi: Boolean = true

    private var service: HealthTrackingService? = null
    private var tracker: HealthTracker? = null

    override fun start(
        context: Context,
        onIbi: (ibiList: List<Int>, hrBpm: Int?) -> Unit,
        onHrOnly: (hrBpm: Int) -> Unit,
        onLog: (String) -> Unit,
    ) {
        val listener = object : ConnectionListener {
            override fun onConnectionSuccess() {
                try {
                    val svc = service ?: return
                    val avail = svc.trackingCapability.supportHealthTrackerTypes
                    val trackerType = when {
                        HealthTrackerType.HEART_RATE_CONTINUOUS in avail -> HealthTrackerType.HEART_RATE_CONTINUOUS
                        HealthTrackerType.HEART_RATE in avail -> HealthTrackerType.HEART_RATE
                        else -> {
                            onLog("이 워치에서 HEART_RATE 트래커가 지원되지 않습니다.")
                            return
                        }
                    }
                    val t = svc.getHealthTracker(trackerType)
                    tracker = t
                    t.setEventListener(object : HealthTracker.TrackerEventListener {
                        override fun onDataReceived(list: MutableList<DataPoint>) {
                            for (dp in list) {
                                val hr = runCatching { dp.getValue(ValueKey.HeartRateSet.HEART_RATE) }.getOrNull()
                                val ibis = runCatching { dp.getValue(ValueKey.HeartRateSet.IBI_LIST) }.getOrNull() ?: emptyList()
                                val statuses = runCatching { dp.getValue(ValueKey.HeartRateSet.IBI_STATUS_LIST) }.getOrNull() ?: emptyList()
                                val validIbis = ArrayList<Int>()
                                for (i in ibis.indices) {
                                    val st = statuses.getOrNull(i) ?: 0
                                    if (st == 0 && ibis[i] > 0) validIbis.add(ibis[i])
                                }
                                if (validIbis.isNotEmpty()) {
                                    onIbi(validIbis, hr)
                                } else if (hr != null && hr in 35..220) {
                                    onHrOnly(hr)
                                }
                            }
                        }

                        override fun onFlushCompleted() {}

                        override fun onError(err: HealthTracker.TrackerError) {
                            onLog("Sensor SDK 트래커 오류: ${err.name}")
                        }
                    })
                    onLog("Samsung Health Sensor SDK IBI 수집 시작")
                } catch (e: Exception) {
                    onLog("Sensor SDK 트래커 연결 오류: ${e.message}")
                }
            }

            override fun onConnectionEnded() {
                onLog("Samsung Health Sensor 연결 종료")
            }

            override fun onConnectionFailed(e: HealthTrackerException) {
                onLog("Samsung Health Sensor 연결 실패: ${e.errorCode} ${e.message}")
            }
        }
        val svc = HealthTrackingService(listener, context)
        service = svc
        svc.connectService()
    }

    override fun stop() {
        try { tracker?.unsetEventListener() } catch (_: Exception) {}
        try { service?.disconnectService() } catch (_: Exception) {}
        tracker = null
        service = null
    }
}
