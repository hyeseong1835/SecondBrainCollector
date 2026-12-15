package dev.hyeseong.lifelog.collector.watch

import android.content.Context

class WatchConfig(context: Context) {
    private val prefs = context.getSharedPreferences("watch_collector_cfg", Context.MODE_PRIVATE)

    var apiUrl: String
        get() = prefs.getString("api_url", DEFAULT_URL)?.ifBlank { DEFAULT_URL } ?: DEFAULT_URL
        set(v) = prefs.edit().putString("api_url", v.trim().trimEnd('/')).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    var device: String
        get() = prefs.getString("device", DEFAULT_DEVICE)?.ifBlank { DEFAULT_DEVICE } ?: DEFAULT_DEVICE
        set(v) = prefs.edit().putString("device", v.trim()).apply()

    var uploadIntervalMinutes: Int
        get() = prefs.getInt("upload_interval_min", 15).coerceIn(1, 180)
        set(v) = prefs.edit().putInt("upload_interval_min", v.coerceIn(1, 180)).apply()

    var windowMinutes: Int
        get() = prefs.getInt("window_min", 5).coerceIn(1, 30)
        set(v) = prefs.edit().putInt("window_min", v.coerceIn(1, 30)).apply()

    var autoStart: Boolean
        get() = prefs.getBoolean("auto_start", true)
        set(v) = prefs.edit().putBoolean("auto_start", v).apply()

    // 삼성 헬스 센서는 배터리 소모가 커서 기본 비활성화(추후 제거 예정)
    var enableHealthSensors: Boolean
        get() = prefs.getBoolean("enable_health_sensors", false)
        set(v) = prefs.edit().putBoolean("enable_health_sensors", v).apply()

    val isConfigured: Boolean
        get() = apiUrl.isNotBlank() && apiKey.isNotBlank()

    companion object {
        const val DEFAULT_URL = "https://sb.hsdev.kr"
        const val DEFAULT_DEVICE = "watch5"
    }
}
