package dev.hyeseong.lifelog.collector.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 원격 업데이트 명령(`update_app`) 수신 시 수집기 APK를 다운로드하고
 * SHA-256 무결성 검증 후 1탭 설치 알림을 띄운다(collector 전용).
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val CHANNEL_ID = "app_updates"
    private const val AUTHORITY = "dev.hyeseong.secondbrain.collector.updates"

    fun handleUpdateCommand(context: Context, cfg: Config, nodeId: String, commandId: Long, rawApp: String) {
        val targetApp = rawApp.trim().lowercase().ifBlank { "collector" }
        if (targetApp != "collector") {
            ack(cfg, nodeId, commandId, false, "수집기 앱만 원격 업데이트 가능: $targetApp")
            return
        }
        if (!cfg.usesApi || cfg.apiKey.isBlank()) {
            ack(cfg, nodeId, commandId, false, "수집기 API 설정이 없습니다.")
            return
        }
        val base = cfg.apiUrl.trimEnd('/')
        val key = cfg.apiKey
        val appLabel = "수집기 앱"
        try {
            val relListRaw = httpGetText("$base/api/releases", key)
            val arr = JSONArray(relListRaw)
            var rel: JSONObject? = null
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("app").equals(targetApp, ignoreCase = true)) {
                    rel = item
                    break
                }
            }
            if (rel == null) {
                ack(cfg, nodeId, commandId, false, "$appLabel 릴리스가 서버에 등록되지 않았습니다.")
                return
            }

            val versionName = rel.optString("versionName", "latest")
            val sha = rel.optString("blobSha256", "").lowercase()
            val fileName = rel.optString("fileName", "$targetApp-$versionName.apk")
            if (sha.length != 64) {
                ack(cfg, nodeId, commandId, false, "릴리스 SHA-256 정보가 올바르지 않습니다.")
                return
            }

            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.filter { it.name.startsWith("$targetApp-") }?.forEach { it.delete() }
            val outFile = File(dir, fileName)

            val actualSha = downloadAndHash("$base/api/blobs/$sha", key, outFile)
            if (!actualSha.equals(sha, ignoreCase = true)) {
                outFile.delete()
                ack(cfg, nodeId, commandId, false, "APK 무결성 검증 실패(SHA-256 불일치)")
                return
            }

            showInstallNotification(context, targetApp, appLabel, versionName, outFile)
            ack(cfg, nodeId, commandId, true, "v$versionName 다운로드·검증 완료 (알림 탭해 설치)")
            Log.i(TAG, "업데이트 준비 완료: $targetApp v$versionName (${outFile.length()}B)")
        } catch (e: Exception) {
            Log.e(TAG, "업데이트 준비 실패($targetApp): ${e.message}", e)
            ack(cfg, nodeId, commandId, false, "다운로드 실패: ${e.message}")
        }
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun showInstallNotification(context: Context, targetApp: String, appLabel: String, versionName: String, apkFile: File) {
        if (!canNotify(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "앱 업데이트", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "SecondBrain 수집기 APK 업데이트 준비 알림"
                }
            )
        }
        val uri = FileProvider.getUriForFile(context, AUTHORITY, apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val reqCode = 7000 + targetApp.hashCode()
        val pi = PendingIntent.getActivity(
            context, reqCode, installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("SecondBrain $appLabel v$versionName 준비됨")
            .setContentText("검증 완료 · 탭해서 바로 업데이트 설치")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify("app-update-$targetApp", 7001, notif)
    }

    private fun httpGetText(url: String, apiKey: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAndHash(url: String, apiKey: String, dest: File): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("APK 다운로드 HTTP $code")
            val md = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { inp ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun ack(cfg: Config, nodeId: String, commandId: Long, ok: Boolean, result: String) {
        if (!cfg.usesApi || cfg.apiKey.isBlank() || nodeId.isBlank() || commandId <= 0L) return
        val base = cfg.apiUrl.trimEnd('/')
        val body = JSONObject().put("ok", ok).put("result", result).toString()
        val conn = (URL("$base/api/nodes/${URLEncoder.encode(nodeId, "UTF-8")}/commands/$commandId/ack").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) {
            Log.w(TAG, "명령 #$commandId ack 실패: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }
}
