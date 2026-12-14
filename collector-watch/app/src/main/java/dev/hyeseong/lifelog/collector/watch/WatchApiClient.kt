package dev.hyeseong.lifelog.collector.watch

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object WatchApiClient {
    fun uploadHealthPoints(cfg: WatchConfig, rowJsonLines: List<String>) {
        if (rowJsonLines.isEmpty()) return
        val base = cfg.apiUrl.trimEnd('/')
        val arr = JSONArray()
        for (line in rowJsonLines) arr.put(JSONObject(line))
        val body = JSONObject().put("rows", arr).toString()

        val conn = (URL("$base/api/collector/rows?table=health%2Fpoint%401").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "secondbrain-collector-watch/0.1")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                throw IOException("rows 업로드 실패 HTTP $code: ${err.take(200)}")
            }
        } finally {
            conn.disconnect()
        }
    }

    fun sendHeartbeat(cfg: WatchConfig, batteryPct: Float?, charging: Boolean?, meta: JSONObject) {
        val base = cfg.apiUrl.trimEnd('/')
        val body = JSONObject().apply {
            put("id", cfg.device)
            put("name", Build.MODEL ?: "Galaxy Watch5")
            put("platform", "android")
            put("roles", JSONArray(listOf("collector", "watch")))
            put("os", "Wear OS (Android ${Build.VERSION.RELEASE})")
            if (batteryPct != null) put("batteryPct", batteryPct)
            if (charging != null) put("charging", charging)
            put("meta", meta)
        }
        val conn = (URL("$base/api/nodes/heartbeat").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("하트비트 실패 HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }
}
