package dev.hyeseong.lifelog.collector.watch

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 초경량 워치 수집기 상태/제어 화면 (Compose 없이 순수 Android View만 사용해 APK 크기·메모리 최소화).
 */
class MainActivity : Activity() {
    private lateinit var cfg: WatchConfig
    private lateinit var infoView: TextView
    private lateinit var toggleBtn: Button
    private val uiHandler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            renderState()
            uiHandler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = WatchConfig(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#16181A"))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(40, 48, 40, 56)
        }

        val title = TextView(this).apply {
            text = "SB Watch Collector"
            textSize = 15f
            setTextColor(Color.parseColor("#E6EAEE"))
            gravity = Gravity.CENTER
        }
        infoView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#9AA3AA"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 16)
        }
        val permBtn = makeButton("권한 요청") { requestWatchPermissions() }
        toggleBtn = makeButton("시작") {
            if (WatchCollectorService.running) WatchCollectorService.stop(this)
            else WatchCollectorService.start(this)
            renderState()
        }
        val syncBtn = makeButton("지금 전송") {
            WatchCollectorService.syncNow(this)
            renderState()
        }

        col.addView(title)
        col.addView(infoView)
        col.addView(permBtn)
        col.addView(toggleBtn)
        col.addView(syncBtn)
        scroll.addView(col)
        setContentView(scroll)

        if (cfg.isConfigured && cfg.autoStart && !WatchCollectorService.running) {
            runCatching { WatchCollectorService.start(this) }
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(refreshTask)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(refreshTask)
        super.onPause()
    }

    private fun renderState() {
        val sample = WatchCollectorService.lastSample
        val sampleText = if (sample == null) {
            "최근 측정: 없음"
        } else {
            val hrv = sample.rmssdMs?.let { " · HRV ${it.toInt()}ms" } ?: ""
            val hr = sample.heartRateBpm?.let { " · ${it.toInt()}bpm" } ?: ""
            "스트레스 ${sample.stressScore.toInt()}$hrv$hr"
        }
        val wornText = when (WatchCollectorService.lastWorn) {
            true -> "착용 중"
            false -> "미착용"
            null -> "착용 미상"
        }
        val batText = WatchCollectorService.lastBatteryPct?.let {
            "${it.toInt()}%${if (WatchCollectorService.lastCharging == true) " (충전 중)" else ""}"
        } ?: "-"
        val mode = WatchCollectorService.backendLabel.ifBlank { "대기" }
        val apiState = if (cfg.isConfigured) "${cfg.device} → 연결됨" else "ADB 프로비저닝 필요"
        val err = WatchCollectorService.lastError?.let { "\n오류: $it" } ?: ""
        infoView.text = listOf(
            "상태: ${WatchCollectorService.statusText}",
            "워치: $wornText · $batText",
            "방식: $mode",
            sampleText,
            "대기 큐: ${WatchCollectorService.queueCount}건",
            "설정: $apiState",
        ).joinToString("\n") + err
        toggleBtn.text = if (WatchCollectorService.running) "수집 중지" else "수집 시작"
    }

    private fun requestWatchPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 36) {
            if (checkSelfPermission("android.permission.health.READ_HEART_RATE") != PackageManager.PERMISSION_GRANTED) {
                need += "android.permission.health.READ_HEART_RATE"
            }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                need += Manifest.permission.POST_NOTIFICATIONS
            }
            if (need.isNotEmpty()) {
                requestPermissions(need.toTypedArray(), 100)
            } else if (checkSelfPermission("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"), 101)
            }
            return
        }
        if (checkSelfPermission(Manifest.permission.BODY_SENSORS) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.BODY_SENSORS
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), 100)
        } else if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.BODY_SENSORS_BACKGROUND) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BODY_SENSORS_BACKGROUND), 101)
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 12f
        setTextColor(Color.parseColor("#E6EAEE"))
        setBackgroundColor(Color.parseColor("#24282C"))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = 8
        }
        layoutParams = lp
        setOnClickListener { onClick() }
    }
}
