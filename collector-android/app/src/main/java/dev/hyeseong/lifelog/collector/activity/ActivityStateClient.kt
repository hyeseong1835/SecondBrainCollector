package dev.hyeseong.lifelog.collector.activity

import dev.hyeseong.lifelog.collector.core.Config
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.OffsetDateTime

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
    val startedAt: String? = null,
    val plannedEndAt: String? = null,
)

data class ActivityActionResponse(
    val state: ResolvedActivityState,
    val openHub: String?,
    val openThreadId: Long?,
    val undoable: Boolean,
)

data class ShareBoardSignalPayload(
    val signalId: Long,
    val boardSlug: String,
    val boardName: String,
    val buttonKey: String,
    val focusGuardAction: String,
    val title: String,
    val body: String,
)

data class ShareBoardReplyAction(
    val label: String,
    val replyText: String,
    val pauseFocusGuard: Boolean,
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

    fun parseShareBoardSignal(
        data: Map<String, String>,
        fallbackTitle: String? = null,
        fallbackBody: String? = null,
    ): ShareBoardSignalPayload? {
        val kind = data["kind"]?.trim()?.lowercase().orEmpty()
        if (kind != "share_board_signal") return null
        val signalId = data["signalId"]?.trim()?.toLongOrNull() ?: return null
        if (signalId <= 0L) return null
        val title = data["title"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: "HS Share Board"
        val body = data["body"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackBody?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        return ShareBoardSignalPayload(
            signalId = signalId,
            boardSlug = data["boardSlug"]?.trim().orEmpty(),
            boardName = data["boardName"]?.trim().orEmpty(),
            buttonKey = data["buttonKey"]?.trim().orEmpty(),
            focusGuardAction = data["focusGuardAction"]?.trim().orEmpty(),
            title = title,
            body = body,
        )
    }

    fun buildShareBoardReplyActions(focusGuardAction: String): List<ShareBoardReplyAction> {
        val first = if (focusGuardAction.trim().equals("meal_pause", ignoreCase = true)) {
            ShareBoardReplyAction(
                label = "🍽️ 식사 중지·지금 감",
                replyText = "지금 나가요! (식사 일시정지)",
                pauseFocusGuard = true,
            )
        } else {
            ShareBoardReplyAction(
                label = "✅ 지금 확인·감",
                replyText = "지금 확인했어요! 바로 갈게요.",
                pauseFocusGuard = false,
            )
        }
        return listOf(
            first,
            ShareBoardReplyAction(
                label = "⏰ 5분만요!",
                replyText = "5분만요!",
                pauseFocusGuard = false,
            ),
            ShareBoardReplyAction(
                label = "💬 잠깐만요",
                replyText = "잠깐만요, 마무리 중!",
                pauseFocusGuard = false,
            ),
        )
    }

    fun buildShareBoardReplyJson(replyText: String, pauseFocusGuard: Boolean): String =
        JSONObject()
            .put("replyText", replyText)
            .put("pauseFocusGuard", pauseFocusGuard)
            .toString()

    fun replyShareBoardSignal(cfg: Config, signalId: Long, replyText: String, pauseFocusGuard: Boolean): Boolean {
        if (!cfg.usesApi || cfg.apiKey.isBlank() || signalId <= 0L) return false
        val body = buildShareBoardReplyJson(replyText, pauseFocusGuard)
        return request(cfg, "POST", "/api/share-boards/signals/$signalId/reply", body) != null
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
            startedAt = if (o.isNull("startedAt")) null else o.optString("startedAt").ifBlank { null },
            plannedEndAt = if (o.isNull("plannedEndAt")) null else o.optString("plannedEndAt").ifBlank { null },
        )
    }

    fun toJson(state: ResolvedActivityState): String {
        val btns = JSONArray()
        for (b in state.buttons) {
            btns.put(
                JSONObject()
                    .put("id", b.id)
                    .put("label", b.label)
                    .put("style", b.style)
                    .put("requireUnlock", b.requireUnlock)
            )
        }
        return JSONObject()
            .put("logId", state.logId)
            .put("stateId", state.stateId)
            .put("name", state.name)
            .put("icon", state.icon)
            .put("accent", state.accent)
            .put("title", state.title)
            .put("subtitle", state.subtitle)
            .put("showProgress", state.showProgress)
            .put("progressPct", state.progressPct)
            .put("remainingMinutes", state.remainingMinutes)
            .put("overdue", state.overdue)
            .put("guardMode", state.guardMode)
            .put("delayCount", state.delayCount)
            .put("delayedMinutes", state.delayedMinutes)
            .put("buttons", btns)
            .put("undoableUntil", state.undoableUntil)
            .put("startedAt", state.startedAt)
            .put("plannedEndAt", state.plannedEndAt)
            .toString()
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
            state.overdue && rem != null -> "+${kotlin.math.abs(rem)}분"
            rem != null && rem >= 60 -> {
                val h = rem / 60
                val m = rem % 60
                if (m > 0) "${h}h${m}" else "${h}시간"
            }
            rem != null -> "${rem}분"
            else -> state.name
        }
        return if (chip.length > 7) chip.take(7) else chip
    }

    fun parseInstantMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(iso).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    fun isUndoable(undoableUntil: String?, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        val ms = parseInstantMs(undoableUntil) ?: return false
        return ms > nowEpochMs
    }

    private val DIRECT_OPEN_BUTTON_IDS = setOf(
        "wake_up",
        "skip_sleep",
        "cancel_sleep",
        "adjust_plan",
        "resume_from_meal",
        "resume_focus",
        "return_home",
    )

    /** 앱 화면(다음 행동 허브·AI 비서)을 열어야 하는 버튼: Android 12+ 트램폴린 차단을 피하기 위해 Activity PendingIntent로 실행한다 */
    fun isDirectOpenAction(buttonId: String): Boolean {
        val clean = buttonId.trim().lowercase()
        return clean in DIRECT_OPEN_BUTTON_IDS || clean.startsWith("open_")
    }

    fun directOpenFallbackPage(buttonId: String): String? = when (val clean = buttonId.trim().lowercase()) {
        "open_assistant", "skip_sleep", "cancel_sleep", "adjust_plan" -> "assistant"
        "open_resume", "open_hub", "wake_up", "resume_from_meal", "resume_focus", "return_home" -> "resume"
        "open_memo", "open_quick_memo" -> "memo-lines"
        else -> if (clean.startsWith("open_")) clean.removePrefix("open_").ifBlank { "resume" } else null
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

/**
 * 실수로 상시 알림을 스와이프해 지웠을 때 즉시 복원하되, 반복 삭제 시 백오프로 과도한 루프를 막는다.
 */
object DismissBackoff {
    private const val WINDOW_MS = 30_000L
    private const val NORMAL_DELAY_MS = 1_200L
    private const val BACKOFF_DELAY_MS = 10_000L
    private val timestamps = ArrayDeque<Long>()

    @Synchronized
    fun nextDelayMs(nowMs: Long = System.currentTimeMillis()): Long {
        while (timestamps.isNotEmpty() && nowMs - timestamps.first() > WINDOW_MS) {
            timestamps.removeFirst()
        }
        timestamps.addLast(nowMs)
        return if (timestamps.size >= 3) BACKOFF_DELAY_MS else NORMAL_DELAY_MS
    }

    @Synchronized
    fun reset() {
        timestamps.clear()
    }
}
