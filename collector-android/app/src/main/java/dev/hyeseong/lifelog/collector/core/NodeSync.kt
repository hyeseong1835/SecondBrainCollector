package dev.hyeseong.lifelog.collector.core

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.StatFs
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.activity.ActivityStateNotifier
import dev.hyeseong.lifelog.collector.activity.DeliveryPushStatus
import dev.hyeseong.lifelog.collector.sources.AudioSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 1) 경량 하트비트(배터리 보호): 15분마다 CPU 측정 없이 배터리·RAM·저장공간만 POST /api/nodes/heartbeat로 보고.
 * 2) 녹음 blobs 업로드 + 이중 무결성 검증(PUT sha256 + HEAD 200) 후 유예 시간(기본 48시간) 경과 시 폰 녹음 파일 자동 삭제.
 */
class NodeSync(
    private val context: Context,
    private val cfg: Config,
    private val onRestart: () -> Unit = {},
    private val log: (String) -> Unit,
) {
    private val stateFile = File(context.filesDir, "blob_uploads.json")
    private val wakeCh = Channel<Unit>(Channel.CONFLATED)
    private val watcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callWatchers = mutableListOf<FileObserver>()
    @Volatile private var watchingCallDirs = false
    @Volatile private var callWakeJob: Job? = null

    fun triggerNow() {
        wakeCh.trySend(Unit)
    }

    suspend fun run() {
        if (!cfg.usesApi) return
        delay(5_000L) // 부팅 직후 부하 피하기
        try {
            while (true) {
                ensureCallRecordingWatchers()
                try {
                    sendLightweightHeartbeat()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("하트비트 건너뜀: ${e.message}") }

                try {
                    syncRecordings()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("녹음 업로드 오류: ${e.message}") }

                val intervalMs = cfg.nodeSyncIntervalMinutes.coerceAtLeast(1) * 60_000L
                withTimeoutOrNull(intervalMs) { wakeCh.receive() }
            }
        } finally {
            stopCallRecordingWatchers()
        }
    }

    private fun ensureCallRecordingWatchers() {
        if (!cfg.callRecordingUpload || !hasAudioReadPermission()) {
            if (watchingCallDirs) stopCallRecordingWatchers()
            return
        }
        if (watchingCallDirs) return
        val callDirs = listOf(
            File(Environment.getExternalStorageDirectory(), "Recordings/Call"),
            File(Environment.getExternalStorageDirectory(), "Call"),
        ).filter { it.isDirectory }
        if (callDirs.isEmpty()) return

        val exts = setOf("m4a", "mp3", "wav", "amr", "3gp", "ogg")
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        for (dir in callDirs) {
            try {
                val obs = object : FileObserver(dir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path.isNullOrBlank()) return
                        val lower = path.lowercase()
                        if (lower.endsWith(".part") || lower.endsWith(".tmp")) return
                        val ext = lower.substringAfterLast('.', "")
                        if (ext !in exts) return
                        scheduleCallRecordingSync(path)
                    }
                }
                obs.startWatching()
                callWatchers.add(obs)
            } catch (e: Exception) {
                log("통화 녹음 감시 등록 실패(${dir.path}): ${e.message}")
            }
        }
        if (callWatchers.isNotEmpty()) {
            watchingCallDirs = true
            log("통화 녹음 실시간 감시 시작: ${callWatchers.size}개 폴더")
        }
    }

    private fun scheduleCallRecordingSync(fileName: String) {
        callWakeJob?.cancel()
        callWakeJob = watcherScope.launch {
            delay(11_000L) // 파일 flush 완료 및 10초 유예 경과 직후 바로 업로드
            log("통화 녹음 생성 감지 → 즉시 업로드 깨움: $fileName")
            triggerNow()
        }
    }

    private fun stopCallRecordingWatchers() {
        callWakeJob?.cancel()
        callWakeJob = null
        callWatchers.forEach { runCatching { it.stopWatching() } }
        callWatchers.clear()
        watchingCallDirs = false
    }

    private suspend fun sendLightweightHeartbeat() {
        val base = cfg.apiUrl.trimEnd('/')
        val (batPct, charging, tempC) = readBattery()
        val memPct = readMemPct()
        val diskPct = readDiskPct()

        val body = JSONObject().apply {
            put("id", cfg.device.ifBlank { "phone" })
            put("name", Build.MODEL ?: "Android")
            put("platform", "android")
            val roles = cfg.nodeRoles.split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("collector", "mobile") }
            put("roles", JSONArray(roles))
            put("os", "Android ${Build.VERSION.RELEASE}")
            if (memPct != null) put("memPct", memPct)
            if (diskPct != null) put("diskPct", diskPct)
            if (batPct != null) put("batteryPct", batPct)
            if (charging != null) put("charging", charging)
            if (tempC != null) put("tempC", tempC)
            val meta = CollectorService.snapshotMeta(context)
            val fcmToken = CollectorFcm.getToken(context)
            if (!fcmToken.isNullOrBlank()) meta.put("fcmToken", fcmToken)
            runCatching { NodeReport.attach(meta, "mobile", NodeReport.buildMobile(collectMobileInput(batPct, charging))) }
                .onFailure { log("mobile 보고 만들기 실패: ${it.message}") }
            put("meta", meta)
        }

        val nodeId = cfg.device.ifBlank { "phone" }
        val conn = (URL("$base/api/nodes/heartbeat").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "application/json")
        }
        var respText: String? = null
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                log("하트비트 응답 $code")
            }
        } finally {
            conn.disconnect()
        }

        if (!respText.isNullOrBlank()) {
            handlePendingCommands(nodeId, respText)
        }
    }

    /** 폰에서 읽을 수 있는 값을 모아 mobile 보고 재료로 만든다. 읽기 실패는 해당 항목을 "해당 없음"으로 둔다. */
    private fun collectMobileInput(batPct: Double?, charging: Boolean?): NodeReport.MobileInput {
        val hcTotal = dev.hyeseong.lifelog.collector.sources.HealthSource.PERMISSIONS.size
        val hcGranted: Int? = try {
            if (dev.hyeseong.lifelog.collector.sources.HealthSource.available(context)) {
                kotlinx.coroutines.runBlocking {
                    androidx.health.connect.client.HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()
                }.count { it in dev.hyeseong.lifelog.collector.sources.HealthSource.PERMISSIONS }
            } else null
        } catch (_: Throwable) { null }
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val batOk = try {
            (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) { true }
        val meta = CollectorService.snapshotMeta(context).optJSONObject("collector")
        return NodeReport.MobileInput(
            appVersion = meta?.optString("appVersion").orEmpty(),
            batteryPct = batPct, charging = charging,
            collectorRunning = CollectorService.running, collectorStatus = CollectorService.status,
            queuePending = meta?.optLong("queuePending") ?: 0L,
            uploadFailures = NodeReportState.uploadFailures, uploadError = NodeReportState.uploadError,
            lastUploadOkAt = NodeReportState.lastUploadOkAt, lastUploadAt = NodeReportState.lastUploadAt,
            lastHealthSyncAt = NodeReportState.lastHealthSyncAt, lastHealthRows = NodeReportState.lastHealthRows,
            healthGranted = hcGranted, healthTotal = hcTotal,
            notificationOk = notifOk, batteryOptimizationIgnored = batOk,
            log = NodeReportState.recentLog(),
        )
    }

    internal fun handlePendingCommands(nodeId: String, ackJson: String) {
        processPendingCommands(
            nodeId = nodeId,
            ackJson = ackJson,
            onAck = ::ackCommand,
            onRestart = onRestart,
            onUpdateApp = { id, targetApp -> AppUpdater.handleUpdateCommand(context, cfg, nodeId, id, targetApp) },
            onAlarmSync = ::dispatchAlarmSync,
            onDeliveryPush = ::dispatchDeliveryPush,
        )
    }

    private fun dispatchAlarmSync(): Boolean = try {
        context.sendBroadcast(buildAlarmSyncIntent())
        log("알람 동기화 브로드캐스트 전송: ${ActivityStateNotifier.MOBILE_PACKAGE} ($ACTION_ALARM_SYNC)")
        true
    } catch (e: Exception) {
        log("알람 동기화 브로드캐스트 실패: ${e.message}")
        false
    }

    private fun dispatchDeliveryPush(commandId: Long, payloadObj: JSONObject?): DeliveryPushResult {
        val parsed = ActivityStateNotifier.parseDeliveryPushPayload(payloadObj)
        return when (ActivityStateNotifier.showDeliveryPush(context, parsed, commandId)) {
            DeliveryPushStatus.SHOWN -> {
                val tag = parsed.kind.ifBlank { parsed.page ?: "delivery" }
                log("배달 푸시 알림 표시 완료: id=$commandId, kind=$tag, page=${parsed.page ?: "-"}")
                DeliveryPushResult(ok = true, result = "배달 알림 표시 완료 ($tag)")
            }
            DeliveryPushStatus.PERMISSION_DENIED -> {
                log("배달 푸시 알림 건너뜀(알림 권한 없음): id=$commandId")
                DeliveryPushResult(ok = false, result = "알림 권한(POST_NOTIFICATIONS) 없음")
            }
            DeliveryPushStatus.FAILED -> {
                log("배달 푸시 알림 표시 실패: id=$commandId")
                DeliveryPushResult(ok = false, result = "배달 알림 표시 실패")
            }
        }
    }

    private fun ackCommand(nodeId: String, commandId: Long, ok: Boolean, result: String) {
        val base = cfg.apiUrl.trimEnd('/')
        val payload = JSONObject().put("ok", ok).put("result", result).toString()
        val conn = (URL("$base/api/nodes/${URLEncoder.encode(nodeId, "UTF-8")}/commands/$commandId/ack").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) {
            log("명령 #$commandId 응답 보고 실패: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }

    private fun syncRecordings() {
        val dir = AudioSource.dir(context)
        val now = System.currentTimeMillis()
        val state = loadState()
        var changed = false

        if (dir.isDirectory) {
            // AudioSource는 .part에 인코딩한 뒤 닫힐 때 .m4a로 원자적 이름 변경하므로 .m4a는 즉시 업로드 가능
            val files = dir.walkTopDown()
                .filter { it.isFile && it.length() > 0L && it.name.endsWith(".m4a", ignoreCase = true) && !it.name.endsWith(".part") }
                .sortedByDescending { it.lastModified() }
                .toList()

            for (f in files) {
                val rel = f.relativeTo(dir).path.replace('\\', '/')
                val entry = state.optJSONObject(rel)
                if (entry == null) {
                    runCatching {
                        val sha = sha256(f)
                        val ok = uploadAndVerify(f, rel, sha)
                        if (ok) {
                            state.put(rel, JSONObject().put("sha256", sha).put("bytes", f.length()).put("verifiedAt", System.currentTimeMillis()))
                            changed = true
                            log("녹음 업로드·검증 완료: $rel (${f.length()}B)")
                        }
                    }.onFailure { e ->
                        log("녹음 업로드 오류($rel): ${e.message}")
                    }
                } else {
                    val hours = cfg.recordingDeleteHours
                    val verifiedAt = entry.optLong("verifiedAt", 0L)
                    if (hours >= 0 && verifiedAt > 0L && (now - verifiedAt) >= hours * 3_600_000L) {
                        val sha = entry.optString("sha256")
                        runCatching {
                            if (sha.length == 64 && headExists(sha)) {
                                if (f.delete()) {
                                    state.remove(rel)
                                    changed = true
                                    log("검증 완료 녹음 정리(${hours}시간 경과): $rel")
                                }
                            }
                        }.onFailure { e ->
                            log("녹음 정리 확인 오류($rel): ${e.message}")
                        }
                    }
                }
            }
        }

        // 통화 녹음(/sdcard/Recordings/Call, /sdcard/Call): 서버 업로드만 수행하고 폰 원본은 절대 자동 삭제하지 않는다.
        if (cfg.callRecordingUpload && hasAudioReadPermission()) {
            val callDirs = listOf(
                File(Environment.getExternalStorageDirectory(), "Recordings/Call"),
                File(Environment.getExternalStorageDirectory(), "Call"),
            ).filter { it.isDirectory }
            val exts = setOf("m4a", "mp3", "wav", "amr", "3gp", "ogg")
            val callFiles = callDirs.flatMap { d ->
                d.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in exts }
            }.filter { now - it.lastModified() >= 10_000L && it.length() > 0L }
                .sortedByDescending { it.lastModified() }

            for (f in callFiles) {
                val rel = callRelPath(f)
                if (state.optJSONObject(rel) != null) continue
                runCatching {
                    val sha = sha256(f)
                    val ok = uploadAndVerify(f, rel, sha)
                    if (ok) {
                        state.put(rel, JSONObject().put("sha256", sha).put("bytes", f.length()).put("verifiedAt", System.currentTimeMillis()).put("keepLocal", true))
                        changed = true
                        log("통화 녹음 업로드·검증 완료: $rel (${f.length()}B)")
                    }
                }.onFailure { e ->
                    log("통화 녹음 업로드 오류($rel): ${e.message}")
                }
            }
        }

        if (changed) saveState(state)
    }

    private fun hasAudioReadPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun callRelPath(file: File): String {
        val m = Regex("""_(\d{2})(\d{2})(\d{2})_\d{6}""").find(file.name)
        val day = if (m != null) {
            "20${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]}"
        } else {
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(file.lastModified()))
        }
        return "call/$day/${file.name}"
    }

    private fun uploadAndVerify(file: File, rel: String, sha: String): Boolean {
        val base = cfg.apiUrl.trimEnd('/')
        val qs = "kind=recording" +
            "&sha256=${enc(sha)}" +
            "&device=${enc(cfg.device.ifBlank { "phone" })}" +
            "&file=${enc(rel)}" +
            "&name=${enc(file.name)}"
        val conn = (URL("$base/api/blobs?$qs").openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = true
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", audioContentType(file))
        }
        try {
            file.inputStream().use { inp ->
                conn.outputStream.use { out -> inp.copyTo(out, 65536) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                log("녹음 업로드 실패($code): $rel")
                return false
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val j = JSONObject(text)
            if (j.optString("sha256") != sha || j.optLong("bytes", -1L) != file.length()) {
                log("녹음 응답 불일치: $rel")
                return false
            }
        } finally {
            conn.disconnect()
        }
        return headExists(sha)
    }

    private fun audioContentType(file: File): String = when (file.extension.lowercase()) {
        "m4a", "mp4" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "amr" -> "audio/amr"
        "3gp" -> "audio/3gpp"
        "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    private fun headExists(sha: String): Boolean {
        val base = cfg.apiUrl.trimEnd('/')
        val conn = (URL("$base/api/blobs/$sha").openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
        }
        return try {
            conn.responseCode == 200
        } finally {
            conn.disconnect()
        }
    }

    private fun readBattery(): Triple<Double?, Boolean?, Double?> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Triple(null, null, null)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val tempRaw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val pct = if (level >= 0 && scale > 0) (100.0 * level / scale) else null
        val chg = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = if (tempRaw in -400..1500) tempRaw / 10.0 else null
        return Triple(pct, chg, tempC)
    }

    private fun readMemPct(): Double? {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return if (mi.totalMem > 0) 100.0 * (mi.totalMem - mi.availMem) / mi.totalMem else null
    }

    private fun readDiskPct(): Double? {
        val st = StatFs(context.filesDir.absolutePath)
        val total = st.totalBytes
        return if (total > 0) 100.0 * (total - st.availableBytes) / total else null
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun loadState(): JSONObject = try {
        if (stateFile.exists()) JSONObject(stateFile.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Exception) { JSONObject() }

    private fun saveState(j: JSONObject) {
        try { stateFile.writeText(j.toString(), Charsets.UTF_8) } catch (_: Exception) {}
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    internal data class DeliveryPushResult(val ok: Boolean, val result: String)

    companion object {
        const val ACTION_ALARM_SYNC = "dev.hyeseong.secondbrain.ACTION_ALARM_SYNC"

        fun buildAlarmSyncIntent(): Intent =
            Intent(ACTION_ALARM_SYNC).apply {
                setPackage(ActivityStateNotifier.MOBILE_PACKAGE)
            }

        internal fun optPayloadObject(cmd: JSONObject): JSONObject? {
            cmd.optJSONObject("payload")?.let { return it }
            if (cmd.isNull("payload")) return null
            val raw = cmd.optString("payload", "").trim()
            if (raw.startsWith("{")) {
                return try { JSONObject(raw) } catch (_: Exception) { null }
            }
            return null
        }

        internal fun processPendingCommands(
            nodeId: String,
            ackJson: String,
            onAck: (nodeId: String, commandId: Long, ok: Boolean, result: String) -> Unit,
            onRestart: () -> Unit = {},
            onUpdateApp: (commandId: Long, targetApp: String) -> Unit = { _, _ -> },
            onAlarmSync: () -> Boolean = { false },
            onDeliveryPush: (commandId: Long, payload: JSONObject?) -> DeliveryPushResult = { _, _ ->
                DeliveryPushResult(ok = false, result = "배달 알림 처리기 없음")
            },
        ) {
            val root = try { JSONObject(ackJson) } catch (_: Exception) { return }
            val cmds = root.optJSONArray("pendingCommands") ?: return
            var needRestart = false
            for (i in 0 until cmds.length()) {
                val c = cmds.optJSONObject(i) ?: continue
                val id = c.optLong("id", 0L)
                val kind = c.optString("kind", "")
                if (id <= 0L || kind.isBlank()) continue
                when (kind) {
                    "restart_collector" -> {
                        onAck(nodeId, id, true, "수집기 재시작 실행")
                        needRestart = true
                    }
                    "sync_now" -> {
                        onAck(nodeId, id, true, "즉시 동기화 실행")
                    }
                    "update_app" -> {
                        val targetApp = optPayloadObject(c)?.optString("app", "collector").orEmpty().ifBlank { "collector" }
                        onUpdateApp(id, targetApp)
                    }
                    "alarm_sync" -> {
                        val sent = try { onAlarmSync() } catch (_: Exception) { false }
                        if (sent) {
                            onAck(nodeId, id, true, "알람 동기화 브로드캐스트 전송")
                        } else {
                            onAck(nodeId, id, false, "알람 동기화 브로드캐스트 실패")
                        }
                    }
                    "delivery_push" -> {
                        val payloadObj = optPayloadObject(c)
                        val res = try {
                            onDeliveryPush(id, payloadObj)
                        } catch (e: Exception) {
                            DeliveryPushResult(ok = false, result = "배달 알림 오류: ${e.message}")
                        }
                        onAck(nodeId, id, res.ok, res.result)
                    }
                    else -> {
                        onAck(nodeId, id, false, "지원하지 않는 명령: $kind")
                    }
                }
            }
            if (needRestart) onRestart()
        }
    }
}
