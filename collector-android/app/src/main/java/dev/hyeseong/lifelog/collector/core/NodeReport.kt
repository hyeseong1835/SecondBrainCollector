package dev.hyeseong.lifelog.collector.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * 기기 역할 보고(하트비트 meta.reports) 공통 빌더. 계약: Documents/기기 역할 보고 계약.md.
 * 안드로이드 API를 쓰지 않는 순수 코드라 단위 시험이 된다. 값 모으기는 [NodeSync], 상태 기억은 [NodeReportState].
 */
object NodeReport {
    val TONES = listOf("ok", "info", "warn", "err", "idle", "off")
    const val MAX_LOG = 20
    /** 폰은 하트비트가 15분 주기 + 서버 오프라인 판정 30분 → 30분 동안 안 오면 보고 끊김 */
    const val MOBILE_STALE_AFTER_SEC = 1800
    /** 업로드 연속 실패가 이 횟수부터 err */
    const val ERR_FAILURES = 3

    data class LogLine(val at: String?, val level: String, val msg: String)

    /** 하나의 보고. [toJson]이 계약 필드로 바꾼다. null 필드는 싣지 않는다. */
    data class Report(
        val state: String,
        val label: String,
        val tone: String,
        val summary: String? = null,
        val detail: Map<String, String> = emptyMap(),
        val lastRunAt: String? = null,
        val lastOkAt: String? = null,
        val error: String? = null,
        val consecutiveFailures: Int? = null,
        val log: List<LogLine> = emptyList(),
        val staleAfterSec: Int = MOBILE_STALE_AFTER_SEC,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("state", state)
            put("label", label)
            put("tone", if (tone in TONES) tone else "idle")
            summary?.let { put("summary", it.take(200)) }
            if (detail.isNotEmpty()) put("detail", JSONObject().also { d -> detail.forEach { (k, v) -> d.put(k, v.take(200)) } })
            lastRunAt?.let { put("lastRunAt", it) }
            lastOkAt?.let { put("lastOkAt", it) }
            error?.let { put("error", it.take(300)) }
            consecutiveFailures?.let { put("consecutiveFailures", it) }
            if (log.isNotEmpty()) put("log", JSONArray().also { a ->
                log.takeLast(MAX_LOG).forEach { l ->
                    a.put(JSONObject().apply { l.at?.let { put("at", it) }; put("level", l.level); put("msg", l.msg.take(200)) })
                }
            })
            put("actions", JSONArray())
            put("staleAfterSec", staleAfterSec)
        }
    }

    /** `mobile` 보고를 만들 재료. 모르는 값은 null. */
    data class MobileInput(
        val appVersion: String,
        val batteryPct: Double? = null,
        val charging: Boolean? = null,
        val collectorRunning: Boolean = true,
        val collectorStatus: String = "",
        val queuePending: Long = 0,
        val uploadFailures: Int = 0,
        val uploadError: String? = null,
        val lastUploadOkAt: String? = null,
        val lastUploadAt: String? = null,
        val lastHealthSyncAt: String? = null,
        val lastHealthRows: Int? = null,
        /** Health Connect: null이면 이 폰에 없음(권한 누락으로 세지 않는다) */
        val healthGranted: Int? = null,
        val healthTotal: Int = 0,
        val notificationOk: Boolean = true,
        val batteryOptimizationIgnored: Boolean = true,
        val log: List<LogLine> = emptyList(),
    )

    fun missingPermissions(i: MobileInput): List<String> = buildList {
        if (i.healthGranted != null && i.healthGranted < i.healthTotal) add("Health Connect")
        if (!i.notificationOk) add("알림")
        if (!i.batteryOptimizationIgnored) add("배터리 최적화")
    }

    fun buildMobile(i: MobileInput): Report {
        val missing = missingPermissions(i)
        val failing = i.uploadFailures > 0
        val (state, label, tone) = when {
            i.uploadFailures >= ERR_FAILURES -> Triple("upload_failing", "업로드 실패", "err")
            !i.collectorRunning -> Triple("stopped", "수집 꺼짐", "warn")
            failing -> Triple("upload_retrying", "업로드 재시도", "warn")
            missing.isNotEmpty() -> Triple("permission_missing", "권한 누락", "warn")
            else -> Triple("ok", "정상", "ok")
        }
        val bat = i.batteryPct?.let { "배터리 ${it.toInt()}%" + if (i.charging == true) " 충전 중" else "" }
        val sync = i.lastHealthSyncAt?.let { "건강 동기화 $it" + (i.lastHealthRows?.let { n -> " ${n}행" } ?: "") }
        val summary = when (state) {
            "upload_failing", "upload_retrying" -> "업로드 연속 실패 ${i.uploadFailures}회" + (i.uploadError?.let { ": $it" } ?: "")
            "stopped" -> "수집기가 꺼져 있음"
            "permission_missing" -> "권한 누락: ${missing.joinToString(", ")}"
            else -> listOfNotNull(bat, sync).joinToString(" · ").ifEmpty { "정상" }
        }
        val detail = linkedMapOf<String, String>()
        detail["앱 버전"] = i.appVersion
        bat?.let { detail["배터리"] = it.removePrefix("배터리 ") }
        detail["수집기"] = if (i.collectorRunning) "실행 중" + (if (i.collectorStatus.isNotBlank()) " (${i.collectorStatus})" else "") else "꺼짐"
        detail["큐 대기"] = "${i.queuePending}건"
        detail["마지막 건강 동기화"] = i.lastHealthSyncAt?.let { it + (i.lastHealthRows?.let { n -> " · ${n}행" } ?: "") } ?: "없음"
        detail["Health Connect 권한"] = i.healthGranted?.let { "$it/${i.healthTotal}" } ?: "해당 없음"
        detail["알림 권한"] = if (i.notificationOk) "허용" else "누락"
        detail["배터리 최적화 제외"] = if (i.batteryOptimizationIgnored) "예" else "아니오(누락)"
        return Report(
            state = state, label = label, tone = tone, summary = summary, detail = detail,
            lastRunAt = i.lastUploadAt, lastOkAt = i.lastUploadOkAt,
            error = if (failing) i.uploadError else null,
            consecutiveFailures = i.uploadFailures,
            log = i.log,
        )
    }

    /** meta에 reports.<key>를 덧붙인다. 이미 있는 reports 키는 보존. */
    fun attach(meta: JSONObject, key: String, report: Report): JSONObject {
        val reports = meta.optJSONObject("reports") ?: JSONObject().also { meta.put("reports", it) }
        reports.put(key, report.toJson())
        return meta
    }

    /** meta.versions.<app> 공통 버전 계약(#33)을 덧붙인다. 기존 versions 키는 보존. */
    fun attachVersion(
        meta: JSONObject,
        app: String,
        versionName: String?,
        versionCode: Int? = null,
        commit: String? = null,
    ): JSONObject {
        val item = JSONObject()
        val vn = versionName?.trim().orEmpty()
        if (vn.isNotEmpty()) item.put("versionName", vn)
        if (versionCode != null && versionCode > 0) item.put("versionCode", versionCode)
        val cm = commit?.trim().orEmpty()
        if (cm.isNotEmpty()) item.put("commit", cm)
        if (item.length() == 0) return meta
        val versions = meta.optJSONObject("versions") ?: JSONObject().also { meta.put("versions", it) }
        versions.put(app.trim().lowercase(), item)
        return meta
    }
}

/** 업로드 결과·최근 로그를 기억해 두었다가 하트비트가 가져간다(서비스와 NodeSync가 같은 프로세스). */
object NodeReportState {
    private val lock = Any()
    private val logs = ArrayDeque<NodeReport.LogLine>()
    @Volatile var uploadFailures = 0; private set
    @Volatile var uploadError: String? = null; private set
    @Volatile var lastUploadAt: String? = null; private set
    @Volatile var lastUploadOkAt: String? = null; private set
    @Volatile var lastHealthSyncAt: String? = null; private set
    @Volatile var lastHealthRows: Int? = null; private set

    fun addLog(msg: String, level: String = "info", now: Instant = Instant.now()) = synchronized(lock) {
        logs.addLast(NodeReport.LogLine(now.toString(), level, msg))
        while (logs.size > NodeReport.MAX_LOG) logs.removeFirst()
    }

    fun recentLog(): List<NodeReport.LogLine> = synchronized(lock) { logs.toList() }

    /** 업로드 한 번 성공. [rowsByTable]은 테이블별 전송 행 수. health로 시작하는 테이블은 건강 동기화로 센다. */
    fun uploadOk(rowsByTable: Map<String, Int>, now: Instant = Instant.now()) {
        val t = now.toString()
        lastUploadAt = t; lastUploadOkAt = t; uploadFailures = 0; uploadError = null
        val health = rowsByTable.filterKeys { it == "health" || it.startsWith("health/") }.values.sum()
        if (health > 0) { lastHealthSyncAt = t; lastHealthRows = health }
    }

    fun uploadFailed(error: String?, now: Instant = Instant.now()) {
        lastUploadAt = now.toString(); uploadFailures += 1; uploadError = error
    }

    internal fun resetForTest() = synchronized(lock) {
        logs.clear(); uploadFailures = 0; uploadError = null; lastUploadAt = null
        lastUploadOkAt = null; lastHealthSyncAt = null; lastHealthRows = null
    }
}
