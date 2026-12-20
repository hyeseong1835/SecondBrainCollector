package dev.hyeseong.lifelog.collector.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import dev.hyeseong.lifelog.collector.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

enum class UpdatePhase { Idle, Checking, Downloading, NeedPermission, Installing, Error, BadHash }

/**
 * 수집기 앱 자체의 앱 안 업데이트(알림과 무관). 상태 탭의 '앱 업데이트' 구역과 새 버전 점 표시가 쓴다.
 * 원격 명령 경로([AppUpdater])는 그대로 두고, 같은 캐시 폴더·FileProvider를 쓴다.
 */
object UpdateModel {
    private const val APP = "collector"
    private const val AUTHORITY = "dev.hyeseong.secondbrain.collector.updates"

    var phase by mutableStateOf(UpdatePhase.Idle)
    var latest by mutableStateOf<Release?>(null)
    var progress by mutableFloatStateOf(0f)
    var error by mutableStateOf("")
    var lastCheckAt by mutableLongStateOf(0L)

    private var apk: File? = null

    val installedCode get() = BuildConfig.VERSION_CODE
    val installedName get() = BuildConfig.VERSION_NAME
    val hasNew get() = latest?.let { ReleaseLogic.isNewer(installedCode, it.versionCode) } == true
    val busy get() = phase == UpdatePhase.Checking || phase == UpdatePhase.Downloading

    private fun prefs(c: Context) = c.getSharedPreferences("update", Context.MODE_PRIVATE)

    /** 앱 시작·복귀: 마지막 확인이 6시간 안이면 건너뛴다. 실패는 조용히 둔다. */
    fun autoCheck(context: Context) {
        val app = context.applicationContext
        if (lastCheckAt == 0L) lastCheckAt = prefs(app).getLong("lastCheck", 0L)
        resumeInstallIfPermitted(app)
        if (busy || !ReleaseLogic.shouldAutoCheck(System.currentTimeMillis(), lastCheckAt)) return
        check(app, quiet = true)
    }

    fun check(context: Context, quiet: Boolean = false) {
        val app = context.applicationContext
        val cfg = Config(app)
        if (!cfg.usesApi || cfg.apiKey.isBlank()) { if (!quiet) fail("API 설정이 없습니다."); return }
        if (busy) return
        phase = UpdatePhase.Checking
        error = ""
        try {
            val body = httpGetText("${cfg.apiUrl.trimEnd('/')}/api/releases", cfg.apiKey)
            latest = ReleaseLogic.parse(body, APP)
            lastCheckAt = System.currentTimeMillis()
            prefs(app).edit().putLong("lastCheck", lastCheckAt).apply()
            phase = UpdatePhase.Idle
            if (latest == null && !quiet) fail("서버에 릴리스가 없습니다.")
        } catch (e: Exception) {
            phase = UpdatePhase.Idle
            if (!quiet) fail("확인 실패: ${e.message}")
        }
    }

    /** 설치: 받아 둔 파일이 있으면 바로 설치, 없으면 받고 SHA-256 검증 뒤 설치. 네트워크 작업이라 IO 스레드에서 부른다. */
    fun install(context: Context) {
        val app = context.applicationContext
        val rel = latest ?: return
        if (busy) return
        apk?.takeIf { it.exists() && it.name == rel.fileName }?.let { launchInstall(app, it); return }
        val cfg = Config(app)
        phase = UpdatePhase.Downloading
        progress = 0f
        error = ""
        try {
            val dir = File(app.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.filter { it.name.startsWith("$APP-") }?.forEach { it.delete() }
            val out = File(dir, rel.fileName)
            val actual = download("${cfg.apiUrl.trimEnd('/')}/api/blobs/${rel.sha256}", cfg.apiKey, out, rel.bytes)
            if (!ReleaseLogic.sha256Matches(actual, rel.sha256)) {
                out.delete()
                phase = UpdatePhase.BadHash
                return
            }
            apk = out
            launchInstall(app, out)
        } catch (e: Exception) {
            phase = UpdatePhase.Idle
            fail("다운로드 실패: ${e.message}")
        }
    }

    private fun fail(msg: String) { error = msg; phase = UpdatePhase.Error }

    private fun launchInstall(app: Context, file: File) {
        if (!app.packageManager.canRequestPackageInstalls()) {
            phase = UpdatePhase.NeedPermission
            return
        }
        val uri = FileProvider.getUriForFile(app, AUTHORITY, file)
        app.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        )
        phase = UpdatePhase.Installing
    }

    fun openInstallPermission(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun resumeInstallIfPermitted(app: Context) {
        val f = apk
        if (phase == UpdatePhase.NeedPermission && f != null && f.exists() && app.packageManager.canRequestPackageInstalls()) launchInstall(app, f)
    }

    private fun httpGetText(url: String, key: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", "Bearer $key")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun download(url: String, key: String, dest: File, total: Long): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("Authorization", "Bearer $key")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val len = if (total > 0) total else conn.contentLengthLong
            val md = ReleaseLogic.newDigest()
            var done = 0L
            conn.inputStream.use { inp ->
                dest.outputStream().use { o ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        o.write(buf, 0, n)
                        done += n
                        if (len > 0) progress = (done.toFloat() / len).coerceIn(0f, 1f)
                    }
                }
            }
            return ReleaseLogic.hex(md.digest())
        } finally {
            conn.disconnect()
        }
    }
}
