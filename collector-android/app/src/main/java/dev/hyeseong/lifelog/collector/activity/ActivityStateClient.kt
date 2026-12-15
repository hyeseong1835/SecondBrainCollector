package dev.hyeseong.lifelog.collector.activity

import dev.hyeseong.lifelog.collector.core.Config
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

data class ActivityButton(
    val id: String,
    val label: String,
    val style: String,
    val requireUnlock: Boolean,
)

data class ResolvedActivityState(
    val logId: Long?,
    val stateId: String,
    val name: String,
    val icon: String,
    val accent: String,
    val title: String,
    val subtitle: String,
    val showProgress: Boolean,
    val progressPct: Double?,
    val remainingMinutes: Int?,
    val overdue: Boolean,
    val guardMode: String,
    val delayCount: Int,
    val delayedMinutes: Int,
    val buttons: List<ActivityButton>,
    val undoableUntil: String?,
)

data class ActivityActionResponse(
    val state: ResolvedActivityState,
    val openHub: String?,
    val openThreadId: Long?,
    val undoable: Boolean,
)

/**
 * SecondBrainApi 독립 활동 상태 계층 클라이언트 및 순수 포맷터.
 */
object ActivityStateClient {
    fun fetchCurrent(cfg: Config): ResolvedActivityState? {
        if (!cfg.usesApi || cfg.apiKey.isBlank()) return null
        val resp = request(cfg, "GET", "/api/activity-states/current", null) ?: return null
        return parseResolvedState(resp)
    }

    fun executeButton(cfg: Config, buttonId: String): ActivityActionResponse? {
        if (!cfg.usesApi || cfg.apiKey.isBlank()) return null
        val body = JSONObject().put("buttonId", buttonId).toString()
        val resp = request(cfg, "POST", "/api/activity-states/actions", body) ?: return null
        return parseActionResponse(resp)
    }

    fun undo(cfg: Config): ResolvedActivityState? {
        if (!cfg.usesApi || cfg.apiKey.isBlank()) return null
        val resp = request(cfg, "POST", "/api/activity-states/undo", "{}") ?: return null
        return parseResolvedState(resp)
    }

    fun parseResolvedState(json: String): ResolvedActivityState {
        val o = JSONObject(json)
        val btnsArr = o.optJSONArray("buttons")
        val buttons = ArrayList<ActivityButton>()
        if (btnsArr != null) {
            for (i in 0 until btnsArr.length()) {
                val b = btnsArr.getJSONObject(i)
                buttons.add(
                    ActivityButton(
                        id = b.optString("id"),
                        label = b.optString("label"),
                        style = b.optString("style", "secondary"),
                        requireUnlock = b.optBoolean("requireUnlock", false),
                    )
                )
            }
        }
        return ResolvedActivityState(
            logId = if (o.isNull("logId")) null else o.optLong("logId"),
            stateId = o.optString("stateId", "free"),
            name = o.optString("name", "자유"),
            icon = o.optString("icon", "🌿"),
            accent = o.optString("accent", "primary"),
            title = o.optString("title", o.optString("name", "자유")),
            subtitle = o.optString("subtitle", ""),
            showProgress = o.optBoolean("showProgress", false),
            progressPct = if (o.isNull("progressPct") || !o.has("progressPct")) null else o.optDouble("progressPct"),
            remainingMinutes = if (o.isNull("remainingMinutes") || !o.has("remainingMinutes")) null else o.optInt("remainingMinutes"),
            overdue = o.optBoolean("overdue", false),
            guardMode = o.optString("guardMode", "normal"),
            delayCount = o.optInt("delayCount", 0),
            delayedMinutes = o.optInt("delayedMinutes", 0),
            buttons = buttons,
            undoableUntil = if (o.isNull("undoableUntil")) null else o.optString("undoableUntil").ifBlank { null },
        )
    }

    fun parseActionResponse(json: String): ActivityActionResponse {
        val o = JSONObject(json)
        val stateObj = o.getJSONObject("state")
        return ActivityActionResponse(
            state = parseResolvedState(stateObj.toString()),
            openHub = if (o.isNull("openHub")) null else o.optString("openHub").ifBlank { null },
            openThreadId = if (o.isNull("openThreadId") || !o.has("openThreadId")) null else o.optLong("openThreadId"),
            undoable = o.optBoolean("undoable", false),
        )
    }

    /**
     * Samsung Now Bar 알약 및 Android 16 상태바 칩(짧은 텍스트)용 요약 문자열.
     */
    fun formatShortChip(state: ResolvedActivityState): String {
        val rem = state.remainingMinutes
        val chip = when {
            state.overdue && rem != null -> "⚠️ +${kotlin.math.abs(rem)}분"
            rem != null && rem >= 60 -> {
                val h = rem / 60
                val m = rem % 60
                if (m > 0) "${state.icon} ${h}h${m}" else "${state.icon} ${h}시간"
            }
            rem != null -> "${state.icon} ${rem}분"
            else -> "${state.icon} ${state.name}"
        }
        return if (chip.length > 12) chip.take(12) else chip
    }

    fun isUndoable(undoableUntil: String?, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (undoableUntil.isNullOrBlank()) return false
        return try {
            Instant.parse(undoableUntil).toEpochMilli() > nowEpochMs
        } catch (_: Exception) {
            false
        }
    }

    private fun request(cfg: Config, method: String, path: String, jsonBody: String?): String? {
        val base = cfg.apiUrl.trimEnd('/')
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }
}
