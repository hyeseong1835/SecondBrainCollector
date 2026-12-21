package dev.hyeseong.lifelog.collector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import dev.hyeseong.lifelog.collector.activity.ActivityStateClient
import dev.hyeseong.lifelog.collector.activity.ActivityStateNotifier
import dev.hyeseong.lifelog.collector.core.*
import dev.hyeseong.lifelog.collector.js.JsPlugin
import dev.hyeseong.lifelog.collector.sources.*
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
import java.time.Instant
import java.util.UUID

/**
 * 수집기 호스트 = 포그라운드 서비스. 플러그인 등록·로드, 소스 켜기, 주기 작업(열린 구간 upsert 1분, last_seen 5분), 업로더.
 * 모든 JS는 디스패처(HandlerThread)에서만 돈다. 소스는 거기로 post한다.
 */
class CollectorService : Service() {
    companion object {
        const val CHANNEL = "lifelog"
        const val ACTION_WAKE_SYNC = "dev.hyeseong.secondbrain.collector.ACTION_WAKE_SYNC"
        const val ACTION_REFRESH_ACTIVITY_STATE = "dev.hyeseong.secondbrain.collector.ACTION_REFRESH_ACTIVITY_STATE"
        const val ACTION_SYNC_CALENDAR = "dev.hyeseong.secondbrain.collector.ACTION_SYNC_CALENDAR"
        @Volatile var running = false; private set
        @Volatile var status = "꺼짐"; private set
        @Volatile var micDegraded = false; private set
        @Volatile var startedAtIso: String? = null; private set
        @Volatile var activeSources: List<String> = emptyList(); private set
        @Volatile var pluginsCount = 0; private set
        @Volatile var lastError: String? = null; private set
        @Volatile private var queueCountProvider: (() -> Long)? = null

        fun snapshotMeta(ctx: android.content.Context): JSONObject {
            val ver = try {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            } catch (_: Exception) { "" }
            val qCount = try { queueCountProvider?.invoke() ?: 0L } catch (_: Exception) { 0L }
            val col = JSONObject().apply {
                put("running", running)
                put("status", status)
                put("micDegraded", micDegraded)
                put("appVersion", ver)
                if (startedAtIso != null) put("startedAt", startedAtIso)
                put("plugins", pluginsCount)
                put("sources", JSONArray(activeSources))
                put("queuePending", qCount)
                if (!lastError.isNullOrBlank()) put("lastError", lastError)
            }
            return JSONObject().put("collector", col)
        }

        fun log(ctx: android.content.Context, msg: String) {
            val line = "${java.time.LocalDateTime.now().withNano(0)} $msg\n"
            android.util.Log.i("LifeLog", msg)
            dev.hyeseong.lifelog.collector.core.NodeReportState.addLog(msg, if (msg.contains("실패") || msg.contains("오류")) "warn" else "info")
            try { Config.logFile(ctx).appendText(line) } catch (_: Exception) {}
        }
    }

    private lateinit var cfg: Config
    private lateinit var db: Db
    private lateinit var queue: Queue
    private lateinit var spans: SpanManager
    private val thread = HandlerThread("lifelog-dispatcher").apply { start() }
    private val handler by lazy { Handler(thread.looper) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val plugins = ArrayList<JsPlugin>()
    private val installs = HashMap<String, Db.Install>()
    private val tables = HashMap<String, TableMeta>()
    private val eventSources = HashMap<String, EventSource>()
    private val readSources = HashMap<String, ReadSource>()
    private var uploadJob: Job? = null
    private var nodeSyncJob: Job? = null
    private var nodeSync: NodeSync? = null
    private var calendarSync: CalendarSyncSource? = null
    private var activityStateJob: Job? = null
    private val activityWakeCh = Channel<Unit>(Channel.CONFLATED)
    private val tickers = ArrayList<Runnable>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WAKE_SYNC && running) {
            log(this, "원격 명령 동기화 즉시 실행")
            nodeSync?.triggerNow()
            return START_STICKY
        }
        if (intent?.action == ACTION_REFRESH_ACTIVITY_STATE && running) {
            log(this, "활동 상태 상시 알림 즉시 갱신")
            activityWakeCh.trySend(Unit)
            return START_STICKY
        }
        if (intent?.action == ACTION_SYNC_CALENDAR && running) {
            log(this, "캘린더 동기화 즉시 실행")
            calendarSync?.triggerNow("설정 변경")
            return START_STICKY
        }
        if (running) { log(this, "이미 실행 중, 시작 요청 무시"); return START_STICKY }
        // 포그라운드 종류는 실제로 허용된 런타임 권한에 맞춘다(없는 권한의 종류를 쓰면 SecurityException)
        fun granted(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        var type = 0
        if (granted(android.Manifest.permission.ACCESS_FINE_LOCATION) || granted(android.Manifest.permission.ACCESS_COARSE_LOCATION)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (granted(android.Manifest.permission.ACTIVITY_RECOGNITION)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        if (granted(android.Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE   // 녹음(audio 소스)
        if (granted(android.Manifest.permission.BLUETOOTH_CONNECT)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE   // 노트북 BLE 링크(laptop_link)
        if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        micDegraded = false
        try {
            ActivityStateNotifier.cancelStoppedAlert(this)
            ActivityStateNotifier.cancelMicDegradedAlert(this)
            startForeground(ActivityStateNotifier.NOTIFICATION_ID, ActivityStateNotifier.buildInitialNotification(this), type)
        }
        catch (e: Exception) {
            // 백그라운드(부팅)에서 location/health/microphone 종류가 거부되면 specialUse로 한 번 더
            micDegraded = granted(android.Manifest.permission.RECORD_AUDIO)
            log(this, "포그라운드 종류 $type 거부, specialUse로 재시도(micDegraded=$micDegraded): ${e.message}")
            startForeground(ActivityStateNotifier.NOTIFICATION_ID, ActivityStateNotifier.buildInitialNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            if (micDegraded) ActivityStateNotifier.showMicDegradedAlert(this)
        }
        running = true
        startedAtIso = Instant.now().toString()
        lastError = null
        scope.launch {
            try { boot() }
            catch (e: Exception) {
                log(this@CollectorService, "시작 실패: $e")
                lastError = e.message
                status = "시작 실패: ${e.message}"
                ActivityStateNotifier.showStoppedAlert(this@CollectorService, "수집 시작 실패: ${e.message}")
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun boot() {
        cfg = Config(this)
        if (!cfg.isComplete) throw IllegalStateException("설정이 없습니다")
        db = Db(cfg)
        val ver = db.schemaVersion()
        if (ver > Db.KNOWN_SCHEMA_VERSION) throw IllegalStateException("DB 코어 스키마($ver)가 이 앱(${Db.KNOWN_SCHEMA_VERSION})보다 높습니다. 앱을 갱신하세요")
        if (ver < Db.MIN_SCHEMA_VERSION) throw IllegalStateException("DB 코어 스키마가 $ver 입니다. 마이그레이션을 먼저 적용하세요")
        if (!cfg.done("steps_hourly_v1")) {   // 2026-11-03: 겹쳐 쌓인 시간별 걸음 행 정리(health 플러그인이 30일을 다시 읽는다)
            try { log(this, "시간별 걸음 정리: ${db.deleteMisalignedHourlySteps(cfg.device)}행 지움"); cfg.markDone("steps_hourly_v1") }
            catch (e: Exception) { log(this, "시간별 걸음 정리 실패: ${e.message}") }
        }
        db.syncClock()
        db.touchLastSeen(cfg.device)
        queue = Queue(Config.queuePath(this))
        queueCountProvider = { queue.count() }
        spans = SpanManager(queue, cfg.device)
        log(this, "DB 연결. 시계 보정 ${db.clockOffsetMs}ms, 큐 대기 ${queue.count()}건")

        readSources["usage"] = UsageSource(this)
        readSources["health"] = HealthSource(this)
        readSources["shealth"] = SamsungHealthSource(this)
        handler.post {
            loadAndStart()
            // 업로더는 플러그인 등록으로 테이블 메타가 채워진 뒤에 돌린다(큐에 남은 행의 메타를 못 찾는 일이 없게)
            uploadJob = scope.launch { Uploader(queue, db, { tables[it] }) { log(this@CollectorService, it) }.run() }
            val sync = NodeSync(
                context = this@CollectorService,
                cfg = cfg,
                onRestart = { restartCollection("원격 재시작 명령") },
                log = { log(this@CollectorService, it) },
            )
            nodeSync = sync
            nodeSyncJob = scope.launch { sync.run() }
            if (cfg.usesApi) {
                activityStateJob = scope.launch { runActivityStateLoop() }
                calendarSync = CalendarSyncSource(
                    context = this@CollectorService,
                    cfg = cfg,
                    scope = scope,
                    log = { log(this@CollectorService, it) },
                ).also { it.start() }
            }
        }
    }

    private suspend fun runActivityStateLoop() {
        delay(2_000L)
        while (running) {
            try {
                val cur = ActivityStateClient.fetchCurrent(cfg)
                if (cur != null) ActivityStateNotifier.show(this@CollectorService, cur)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                log(this@CollectorService, "활동 상태 알림 갱신 실패: ${e.message}")
            }
            withTimeoutOrNull(60_000L) { activityWakeCh.receive() }
        }
    }

    /** 실행 중인 포그라운드 서비스를 유지한 채 플러그인·소스를 안전하게 정지 후 재시작한다. */
    private fun restartCollection(reason: String) {
        log(this, "수집기 재시작 시작($reason)")
        status = "재시작 중…"
        handler.post {
            try {
                for (r in tickers) handler.removeCallbacks(r)
                tickers.clear()
                for (s in eventSources.values) try { s.close() } catch (_: Exception) {}
                eventSources.clear()
                for (p in plugins) try { p.stop() } catch (_: Exception) {}
                if (::spans.isInitialized) try { spans.closeAll(db.now()) } catch (_: Exception) {}
                for (p in plugins) try { p.close() } catch (_: Exception) {}
                plugins.clear()
                installs.clear()
                startedAtIso = Instant.now().toString()
                lastError = null
                loadAndStart()
                log(this, "수집기 재시작 완료: 플러그인 ${plugins.size}개, 소스 ${eventSources.keys}")
                nodeSync?.triggerNow()
            } catch (e: Exception) {
                lastError = e.message
                status = "재시작 실패: ${e.message}"
                log(this, "수집기 재시작 실패: $e")
            }
        }
    }

    /** 플러그인 로드·시작·소스 켜기. QuickJs 인스턴스는 만든 스레드(디스패처)에서만 쓴다. */
    private fun loadAndStart() {
        val dir = Config.pluginsDir(this)
        File(dir, "phone-wifi").let { if (it.isDirectory) { it.deleteRecursively(); log(this, "phone-wifi 폴더 지움(phone-network로 바뀜)") } }
        if (dir.isDirectory) for (pdir in dir.listFiles()!!.filter { File(it, "manifest.json").exists() }) {
            try {
                val m = Manifest.load(pdir)
                if (m.type != "collector") continue
                val r = db.registerPlugin(m, cfg.device)
                val created = r.optJSONArray("created_tables")
                if (created != null && created.length() > 0) log(this, "[${m.id}] 테이블 생성: $created")
                // 옛 schema_version 테이블도: 버전을 올리기 전에 큐에 쌓인 행(stop에서 닫은 구간 등)이 남아 있을 수 있다
                for (t in db.collectorTables(m.id)) tables[t.table] = t
                for (o in m.outputs) tables[m.tableName(o)] = TableMeta(m.tableName(o), o.isSpan, o.columns)
                var inst = db.getInstall(m.id, cfg.device) ?: continue
                // 2026-11-15: 앱에 묶인 플러그인이 등록된 설치보다 새 버전이면 설치 버전을 올린다(값·켬·권한 그대로).
                // 새 설정 키(예: phone-notification latest_only_packages)는 설치된 버전의 매니페스트에 있어야 서버가 받는다
                if (inst.installedVersion != m.version) try {
                    db.setInstall(m.id, cfg.device, m.version, inst.enabled, inst.settings.toString(), JSONArray(inst.granted.toList()).toString())
                    log(this, "[${m.id}] 설치 버전 ${inst.installedVersion} → ${m.version}")
                    inst = db.getInstall(m.id, cfg.device) ?: inst
                } catch (e: Exception) { log(this, "[${m.id}] 설치 버전 올리기 실패: ${e.message}") }
                installs[m.id] = inst
                if (!inst.enabled) { log(this, "[${m.id}] 꺼져 있음"); continue }
                // 필수 소스가 이 호스트에 없으면 못 돌린다. 선택 소스(예: read:shealth)는 has()로 플러그인이 확인한다
                val missing = m.capabilities.filter { it.second }.map { it.first }.filter { it.startsWith("event:") || it.startsWith("read:") }
                    .map { it.substringAfter(':') }.filter { it !in setOf("screen", "location", "media", "notification", "network", "bluetooth", "laptop_link", "audio", "usage", "health", "shealth") }
                if (missing.isNotEmpty()) { log(this, "[${m.id}] 이 호스트에 없는 필수 소스: $missing"); continue }
                val p = JsPlugin(m, pdir, HostImpl(m))
                p.load()
                plugins.add(p)
            } catch (e: Exception) { log(this, "플러그인 로드 실패 ${pdir.name}: $e") }
        }
        if (plugins.isEmpty()) log(this, "켜진 플러그인이 없습니다")
        if (!cfg.done("wifi_to_network_v1")) {   // 2026-11-03: phone-wifi 행을 phone-network/wifi로(phone-network가 등록돼 테이블이 생긴 뒤에)
            try {
                val n = db.migrateWifiToNetwork(cfg.device)
                if (n >= 0) log(this, "phone-wifi → phone-network/wifi: ${n}행 옮김, phone-wifi 행 지움")
                if (n >= 0 || "phone-network" in installs) cfg.markDone("wifi_to_network_v1")
            } catch (e: Exception) { log(this, "phone-wifi 옮기기 실패: ${e.message}") }
        }

        for (p in plugins) try { p.start(); log(this, "[${p.manifest.id}] 시작") } catch (e: Exception) { log(this, "[${p.manifest.id}] start 실패: $e") }
        for (src in plugins.flatMap { it.subscribed }.distinct()) {
            val s: EventSource = when (src) {
                "screen" -> ScreenSource(this)
                "location" -> LocationSource(this) { installs["phone-location"]?.settings ?: JSONObject() }
                "media" -> MediaSource(this)
                "notification" -> NotificationSource(this)
                "network" -> NetworkSource(this)
                "bluetooth" -> BluetoothSource(this)
                "laptop_link" -> LaptopLinkSource(this)
                "audio" -> AudioSource(this) { nodeSync?.triggerNow() }
                else -> continue
            }
            try {
                s.start { ev ->
                    handler.post {
                        if (src == "network") (eventSources["location"] as? LocationSource)?.notifyNetworkHint(ev)
                        for (p in plugins) p.deliver(src, ev.toString())
                    }
                }
                eventSources[src] = s
                log(this, "소스 켬: $src")
            } catch (e: Exception) { log(this, "소스 $src 실패: ${e.message}") }
        }
        tick(60_000L) { spans.tick(db.now()) }
        tick(300_000L) { scope.launch { try { db.touchLastSeen(cfg.device) } catch (_: Exception) {} } }
        // 설정 다시 읽기(2026-11-15): 웹에서 바꾼 설치 설정(예: 알림 줄이기)을 5분 안에 반영. ctx.settings는 매번 installs에서 읽는다
        tick(300_000L) {
            val ids = installs.keys.toList()
            scope.launch {
                for (id in ids) try {
                    val fresh = db.getInstall(id, cfg.device) ?: continue
                    handler.post {
                        val old = installs[id]
                        if (old == null || old.settings.toString() != fresh.settings.toString() || old.enabled != fresh.enabled) {
                            installs[id] = fresh
                            if (old != null && old.settings.toString() != fresh.settings.toString()) log(this@CollectorService, "[$id] 설정 다시 읽음")
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        pluginsCount = plugins.size
        activeSources = eventSources.keys.sorted()
        status = if (micDegraded) "수집 중 · 마이크 대기(앱 열면 재개)" else "수집 중 · 플러그인 ${plugins.size}개"
    }

    private fun tick(period: Long, body: () -> Unit) {
        val r = object : Runnable { override fun run() { try { body() } catch (e: Exception) { log(this@CollectorService, "주기 작업 실패: $e") }; handler.postDelayed(this, period) } }
        tickers.add(r); handler.postDelayed(r, period)
    }

    override fun onDestroy() {
        running = false
        status = "종료 중"
        for (s in eventSources.values) try { s.close() } catch (_: Exception) {}
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            for (r in tickers) handler.removeCallbacks(r)
            for (p in plugins) p.stop()
            if (::spans.isInitialized) spans.closeAll(db.now())
            for (p in plugins) p.close()
            done.countDown()
        }
        done.await(5, java.util.concurrent.TimeUnit.SECONDS)
        // 진행 중인 전송 배치가 끝나길 기다린 뒤 업로더를 멈춘다(DB를 먼저 닫으면 "connection closed"로 실패 로그가 남는다)
        try { Thread.sleep(1000) } catch (_: Exception) {}
        uploadJob?.let { j: Job -> j.cancel(); kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull<Unit>(4000) { j.join() } } }
        nodeSyncJob?.cancel()
        calendarSync?.stop()
        calendarSync = null
        activityStateJob?.cancel()
        if (::queue.isInitialized) { log(this, "종료. 큐 남은 건수 ${queue.count()}"); queue.close() }
        queueCountProvider = null
        activeSources = emptyList()
        pluginsCount = 0
        if (::db.isInitialized) db.close()
        thread.quitSafely()
        status = "꺼짐"
        getSystemService(NotificationManager::class.java).apply {
            cancel(ActivityStateNotifier.NOTIFICATION_ID)
            cancel(ActivityStateNotifier.LEGACY_NOTIFICATION_ID)
        }
        ActivityStateNotifier.cancelMicDegradedAlert(this)
        ActivityStateNotifier.showStoppedAlert(this, "수집기가 중지되었습니다. 탭하거나 [수집 시작]을 누르세요.")
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, "SecondBrain Collector", NotificationManager.IMPORTANCE_LOW))
        val tapIntent = Intent(this, dev.hyeseong.lifelog.collector.ui.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(this, 0, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("SecondBrain Collector")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    // ---- JS → 호스트. 디스패처 스레드에서 불린다 ----
    private inner class HostImpl(private val m: Manifest) : JsPlugin.HostApi {
        private fun plugin() = plugins.first { it.manifest.id == m.id }
        private fun inst() = installs.getValue(m.id)
        private fun requireCap(c: String) { if (c !in inst().granted) throw IllegalStateException("권한이 허용되지 않았습니다: $c") }
        private fun output(name: String) = m.output(name) ?: throw IllegalStateException("없는 출력: $name")
        private fun parseRow(o: Manifest.Output, json: String): Triple<JSONObject, Instant?, Instant?> {
            val all = JSONObject(json)
            var start: Instant? = null; var end: Instant? = null
            if (all.has("start")) { start = Instant.parse(all.getString("start")); all.remove("start") }
            if (all.has("time")) { start = Instant.parse(all.getString("time")); all.remove("time") }
            if (all.has("end") && !all.isNull("end")) { end = Instant.parse(all.getString("end")); all.remove("end") } else all.remove("end")
            val unknown = all.keys().asSequence().filter { it !in o.columns }.toList()
            if (unknown.isNotEmpty()) throw IllegalStateException("${o.name}: 선언되지 않은 열 $unknown")
            return Triple(all, start, end)
        }

        override fun subscribe(source: String) { requireCap("event:$source"); plugin().subscribed.add(source) }
        override fun every(interval: String, timerIndex: Int) {
            requireCap("timer")
            val ms = parseInterval(interval)
            val p = plugin()
            tick(ms) { p.tick(timerIndex) }
        }
        override fun read(source: String, argsJson: String): String {
            requireCap("read:$source")
            val s = readSources[source] ?: throw IllegalStateException("없는 소스: $source")
            // Error(NoClassDefFoundError 등)는 JS 브리지가 잡지 못해 서비스가 죽는다. 플러그인이 catch할 수 있는 예외로 바꾼다
            return try { s.read(JSONObject(argsJson)) } catch (e: Exception) { throw e } catch (e: Throwable) { throw IllegalStateException("$source: ${e.javaClass.simpleName}: ${e.message}", e) }
        }
        override fun spanOpen(output: String, rowJson: String): String {
            val o = output(output); val (cols, start, _) = parseRow(o, rowJson)
            return spans.open(m, o, start ?: throw IllegalStateException("$output: start가 없습니다"), cols).toString()
        }
        override fun spanUpdate(id: String, patchJson: String) = spans.update(UUID.fromString(id), db.now(), JSONObject(patchJson))
        override fun spanClose(id: String, endIso: String) = spans.close(UUID.fromString(id), if (endIso.isEmpty()) db.now() else Instant.parse(endIso))
        override fun spanPut(output: String, rowJson: String, key: String): String {
            val o = output(output); val (cols, start, end) = parseRow(o, rowJson)
            return spans.put(m, o, start ?: throw IllegalStateException("$output: start가 없습니다"), end ?: throw IllegalStateException("$output: end가 없습니다"), cols, key.ifEmpty { null }).toString()
        }
        override fun spanDelete(output: String, id: String) = spans.delete(m, output(output), UUID.fromString(id))
        override fun emit(output: String, rowJson: String, key: String): String {
            val o = output(output); val (cols, time, _) = parseRow(o, rowJson)
            return spans.emit(m, o, time ?: throw IllegalStateException("$output: time이 없습니다"), cols, key.ifEmpty { null }).toString()
        }
        override fun stateGet(key: String): String = db.stateGet(m.id, cfg.device, key) ?: ""
        override fun stateSet(key: String, valueJson: String) { db.stateSet(m.id, cfg.device, key, valueJson) }
        override fun settings(): String = inst().settings.toString()
        override fun has(capability: String) = capability in inst().granted
        override fun now(): String = db.now().toString()
        override fun log(msg: String) = log(this@CollectorService, "[${m.id}] $msg")
    }

    private fun parseInterval(s: String): Long {
        val t = s.trim()
        if (t.endsWith("ms")) return t.dropLast(2).toDouble().toLong()
        val n = t.dropLast(1).toDouble()
        return when (t.last()) { 's' -> n * 1000; 'm' -> n * 60_000; 'h' -> n * 3_600_000; 'd' -> n * 86_400_000; else -> throw IllegalArgumentException("기간 형식이 아닙니다: $s") }.toLong()
    }
}
