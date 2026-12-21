package dev.hyeseong.lifelog.collector.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

class WatchCollectorService : Service() {
    companion object {
        const val CHANNEL_ID = "sb_watch_collector"
        const val ACTION_SYNC_NOW = "dev.hyeseong.secondbrain.collector.watch.SYNC_NOW"
        private const val TAG = "SBWatchCollector"

        @Volatile var running = false; private set
        @Volatile var statusText = "꺼짐"; private set
        @Volatile var backendLabel = ""; private set
        @Volatile var lastSample: StressSample? = null; private set
        @Volatile var lastWorn: Boolean? = null; private set
        @Volatile var lastBatteryPct: Float? = null; private set
        @Volatile var lastCharging: Boolean? = null; private set
        @Volatile var queueCount = 0; private set
        @Volatile var lastUploadIso: String? = null; private set
        @Volatile var lastError: String? = null; private set
        @Volatile var startedAtIso: String? = null; private set

        fun start(context: Context) {
            val intent = Intent(context, WatchCollectorService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WatchCollectorService::class.java))
        }

        fun syncNow(context: Context) {
            val intent = Intent(context, WatchCollectorService::class.java).apply { action = ACTION_SYNC_NOW }
            context.startForegroundService(intent)
        }
    }

    private lateinit var cfg: WatchConfig
    private lateinit var queue: PointQueue
    private val backend: SensorBackend = SamsungSensorBackend()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakeUpload = Channel<Unit>(Channel.CONFLATED)

    private val bufLock = Any()
    private val ibiBuf = ArrayList<Int>(512)
    private val hrBuf = ArrayList<Int>(128)

    private var windowJob: Job? = null
    private var uploadJob: Job? = null
    private var sensorManager: SensorManager? = null
    private var offbodyListener: SensorEventListener? = null
    private var batteryReceiver: BroadcastReceiver? = null
    @Volatile private var lastReportedCharging: Boolean? = null
    @Volatile private var lastReportedBatPct: Float? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SYNC_NOW && running) {
            flushSampleWindow()
            wakeUpload.trySend(Unit)
            return START_STICKY
        }
        if (running) return START_STICKY

        cfg = WatchConfig(this)
        queue = PointQueue(this, cfg.device)
        queueCount = queue.count()
        backendLabel = if (cfg.enableHealthSensors) backend.modeLabel else "헬스 센서 비활성"

        val hasBodySensors = if (!cfg.enableHealthSensors) {
            false
        } else if (Build.VERSION.SDK_INT >= 36) {
            checkSelfPermission("android.permission.health.READ_HEART_RATE") == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(android.Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED
        }
        val fgType = if (hasBodySensors) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        val initialNotif = if (!cfg.enableHealthSensors) "배터리·상태 대기 중 (헬스 센서 비활성)" else "수집 중 (${backend.modeLabel})"
        try {
            startForeground(1, buildNotification(initialNotif), fgType)
        } catch (e: Exception) {
            Log.w(TAG, "포그라운드 시작 실패, specialUse로 재시도: ${e.message}")
            startForeground(1, buildNotification("수집 대기"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }

        running = true
        startedAtIso = Instant.now().toString()
        lastError = null
        statusText = if (!cfg.enableHealthSensors) {
            "배터리·상태 대기 중 (헬스 센서 비활성)"
        } else {
            "수집 중 · ${backend.modeLabel}"
        }

        if (!cfg.enableHealthSensors) {
            Log.i(TAG, "삼성 헬스/심박 센서 수집이 비활성화되어 있습니다.")
        } else if (hasBodySensors) {
            backend.start(
                context = this,
                onIbi = { ibis, hr ->
                    synchronized(bufLock) {
                        ibiBuf.addAll(ibis)
                        if (hr != null && hr in 35..220) hrBuf.add(hr)
                    }
                },
                onHrOnly = { hr ->
                    synchronized(bufLock) {
                        hrBuf.add(hr)
                    }
                },
                onLog = { msg ->
                    Log.i(TAG, msg)
                    statusText = msg
                },
            )
            windowJob = scope.launch {
                val windowMs = cfg.windowMinutes * 60_000L
                while (isActive) {
                    delay(windowMs)
                    flushSampleWindow()
                }
            }
        } else {
            val missingPerm = if (Build.VERSION.SDK_INT >= 36) "READ_HEART_RATE" else "BODY_SENSORS"
            lastError = "$missingPerm 권한 필요"
            statusText = "권한 대기 ($missingPerm)"
        }

        registerWearAndBatteryMonitors()

        uploadJob = scope.launch {
            delay(10_000L)
            while (isActive) {
                uploadAndHeartbeat()
                val intervalMs = cfg.uploadIntervalMinutes * 60_000L
                withTimeoutOrNull(intervalMs) { wakeUpload.receive() }
            }
        }

        return START_STICKY
    }

    private fun flushSampleWindow() {
        val (ibis, hrs) = synchronized(bufLock) {
            val i = ibiBuf.toList()
            val h = hrBuf.toList()
            ibiBuf.clear()
            hrBuf.clear()
            i to h
        }
        val nowMs = System.currentTimeMillis()
        val meanHr = if (hrs.isNotEmpty()) hrs.average() else null
        val sample = HrvStressCalculator.computeFromIbi(ibis, meanHr, nowMs)
            ?: HrvStressCalculator.computeFallbackFromHr(hrs, nowMs)
            ?: return

        lastSample = sample
        queue.enqueue(sample)
        queueCount = queue.count()
        val msg = "스트레스 ${sample.stressScore.toInt()} (${sample.mode})"
        statusText = msg
        updateNotification(msg)
    }

    private fun uploadAndHeartbeat() {
        if (!cfg.isConfigured) {
            lastError = "API 키 미설정"
            return
        }
        try {
            while (true) {
                val batch = queue.peekBatch(200)
                if (batch.isEmpty()) break
                WatchApiClient.uploadHealthPoints(cfg, batch)
                queue.dropFirst(batch.size)
                queueCount = queue.count()
            }
            lastUploadIso = Instant.now().toString()
            lastError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = e.message ?: "업로드 오류"
            Log.w(TAG, "전송 실패: ${e.message}")
        }

        try {
            val (batPct, charging) = readBattery()
            lastBatteryPct = batPct
            lastCharging = charging
            lastReportedCharging = charging
            lastReportedBatPct = batPct
            val wornNow = lastWorn
            val appVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0" }.getOrDefault("0.1.0")
            val collectorMeta = JSONObject().apply {
                put("running", running)
                put("status", statusText)
                put("appVersion", appVer)
                if (startedAtIso != null) put("startedAt", startedAtIso)
                put("sources", JSONArray(
                    if (cfg.enableHealthSensors) listOf(if (backend.usesSamsungIbi) "samsung_ibi" else "hr_fallback", "battery", "offbody")
                    else listOf("battery", "offbody")
                ))
                put("queuePending", queueCount)
                if (wornNow != null) put("worn", wornNow)
                lastSample?.let {
                    put("lastStress", it.stressScore)
                    if (it.rmssdMs != null) put("lastRmssdMs", it.rmssdMs)
                }
                if (!lastError.isNullOrBlank()) put("lastError", lastError)
            }
            val metaRoot = JSONObject().put("collector", collectorMeta)
            if (wornNow != null) metaRoot.put("worn", wornNow)
            WatchApiClient.sendHeartbeat(cfg, batPct, charging, metaRoot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (lastError.isNullOrBlank()) lastError = e.message ?: "하트비트 오류"
            Log.w(TAG, "하트비트 실패: ${e.message}")
        }
    }

    private fun readBattery(): Pair<Float?, Boolean?> {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null to null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100f / scale) else null
        val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = if (st >= 0) (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL) else null
        return pct to charging
    }

    private fun registerWearAndBatteryMonitors() {
        val sm = getSystemService(SensorManager::class.java)
        sensorManager = sm
        val offbody = sm?.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        if (offbody != null) {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values.firstOrNull() ?: return
                    val worn = v != 0f
                    if (lastWorn != worn) {
                        lastWorn = worn
                        Log.i(TAG, "워치 착용 상태 변경: worn=$worn")
                        wakeUpload.trySend(Unit)
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            offbodyListener = listener
            sm.registerListener(listener, offbody, SensorManager.SENSOR_DELAY_NORMAL)
        }

        val br = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val (pct, charging) = readBattery()
                lastBatteryPct = pct
                lastCharging = charging
                val prevChg = lastReportedCharging
                val prevPct = lastReportedBatPct
                val chgFlipped = charging != null && charging != prevChg
                val reachedFull = charging == true && pct != null && pct >= 100f && (prevPct == null || prevPct < 100f || prevChg != true)
                val stepDelta = charging == true && pct != null && prevPct != null && kotlin.math.abs(pct - prevPct) >= 5f
                if (chgFlipped || reachedFull || stepDelta) {
                    Log.i(TAG, "배터리/충전 변화 감지: pct=$pct charging=$charging -> 즉시 전송")
                    wakeUpload.trySend(Unit)
                }
            }
        }
        batteryReceiver = br
        registerReceiver(br, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        })
    }

    override fun onDestroy() {
        running = false
        windowJob?.cancel()
        uploadJob?.cancel()
        offbodyListener?.let { l -> runCatching { sensorManager?.unregisterListener(l) } }
        offbodyListener = null
        batteryReceiver?.let { r -> runCatching { unregisterReceiver(r) } }
        batteryReceiver = null
        if (::queue.isInitialized) {
            runCatching { flushSampleWindow() }
        }
        statusText = "꺼짐"
        backend.stop()
        wakeUpload.close()
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Watch Collector", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_watch_collector)
            .setContentTitle("SB Watch Collector")
            .setContentText(text)
            .setContentIntent(tap)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(1, buildNotification(text))
        } catch (_: Exception) {}
    }
}
