package dev.hyeseong.lifelog.collector.activity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.ui.MainActivity
import org.json.JSONObject
import java.io.File

data class DeliveryPushPayload(
    val title: String,
    val body: String,
    val deepLink: String?,
    val page: String?,
    val vibrate: Boolean,
    val kind: String,
)

enum class DeliveryPushStatus {
    SHOWN,
    PERMISSION_DENIED,
    FAILED,
}

/**
 * 네이버 지도 대중교통 알림 스타일의 단일 상시 활동 상태 알림(ID=1, 포그라운드 서비스 겸용).
 * 수집 중일 때는 별도 "수집 중" 알림을 띄우지 않고 이 알림 하나만 표시하며, 수집이 멈춘 경우에만 ID=3 경고 알림을 띄운다.
 */
object ActivityStateNotifier {
    const val CHANNEL_ID = "activity_state"
    const val CHANNEL_ALERT = "collector_alert"
    const val CHANNEL_FOCUS_GUARD_WATCH_HAPTIC = "focus_guard_watch_haptic"
    const val CHANNEL_SHARE_BOARD = "share_board_signals"
    const val CHANNEL_DELIVERY_PUSH = "delivery_push"
    const val CHANNEL_DELIVERY_PUSH_QUIET = "delivery_push_quiet"
    const val NOTIFICATION_ID = 1
    const val LEGACY_NOTIFICATION_ID = 2
    const val STOPPED_NOTIFICATION_ID = 3
    const val MIC_DEGRADED_NOTIFICATION_ID = 4
    const val FOCUS_NUDGE_NOTIFICATION_ID = 4001
    const val SHARE_BOARD_TAG = "share-board-signal"
    const val DELIVERY_PUSH_TAG = "delivery-push"
    private const val SHARE_BOARD_NOTIFICATION_BASE_ID = 5000
    private const val DELIVERY_PUSH_NOTIFICATION_BASE_ID = 6000
    val WATCH_HAPTIC_VIBRATION_PATTERN = longArrayOf(0L, 120L)
    private const val FOCUS_NUDGE_TAG = "focus-guard-nudge"
    const val MOBILE_PACKAGE = "dev.hyeseong.secondbrain"
    const val OPEN_PAGE_ACTIVITY = "dev.hyeseong.secondbrain.widget.OpenPageActivity"
    private const val CACHE_FILE = "activity_state_cache.json"
    @Volatile private var lastDiagKey: String? = null

    private val FOCUS_NUDGE_KINDS = setOf(
        "focus_drift_stage1",
        "focus_drift_soft",
        "focus_guard_haptic",
        "focus_guard_watch_haptic",
        "focus_drift",
        "focus_drift_warn",
        "focus_nudge",
    )

    private val SOFT_WATCH_HAPTIC_KINDS = setOf(
        "focus_drift_stage1",
        "focus_drift_soft",
        "focus_guard_haptic",
        "focus_guard_watch_haptic",
    )

    fun isFocusNudgeMessage(data: Map<String, String>): Boolean {
        val kind = data["kind"]?.trim()?.lowercase().orEmpty()
        val channel = data["channel"]?.trim()?.lowercase().orEmpty()
        val channelId = data["channelId"]?.trim()?.lowercase().orEmpty()
        return kind in FOCUS_NUDGE_KINDS ||
            channel == CHANNEL_FOCUS_GUARD_WATCH_HAPTIC ||
            channelId == CHANNEL_FOCUS_GUARD_WATCH_HAPTIC
    }

    /**
     * 1단계 소프트 집중 이탈 넛지는 무음+짧은 단일 진동 채널(focus_guard_watch_haptic)로 보내
     * 폰 알람 소음 없이 Galaxy Watch5로만 조용한 진동이 미러링되도록 한다.
     */
    fun selectFocusNudgeChannel(data: Map<String, String>): String {
        val kind = data["kind"]?.trim()?.lowercase().orEmpty()
        val stage = data["stage"]?.trim().orEmpty()
        val mode = data["mode"]?.trim()?.lowercase().orEmpty()
        val soft = data["soft"]?.trim()?.lowercase().orEmpty()
        val channel = data["channel"]?.trim()?.lowercase().orEmpty()
        val channelId = data["channelId"]?.trim()?.lowercase().orEmpty()

        val isExplicitQuietChannel =
            channel == CHANNEL_FOCUS_GUARD_WATCH_HAPTIC ||
                channelId == CHANNEL_FOCUS_GUARD_WATCH_HAPTIC
        val isStage1SoftNudge =
            kind in SOFT_WATCH_HAPTIC_KINDS ||
                ((kind == "focus_drift" || kind == "focus_nudge") &&
                    (stage == "1" || mode == "soft" || soft == "true"))

        return if (isExplicitQuietChannel || isStage1SoftNudge) {
            CHANNEL_FOCUS_GUARD_WATCH_HAPTIC
        } else {
            CHANNEL_ALERT
        }
    }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "활동 상태 (Live Update)",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "현재 활동 상태, 진행률, 빠른 제어 버튼 상시 표시"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_ALERT) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ALERT,
                    "수집 중지 알림",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "수집 서비스가 꺼져 있을 때만 표시"
                    setShowBadge(true)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_FOCUS_GUARD_WATCH_HAPTIC) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
                    "집중 가드 (조용한 워치 진동)",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "1단계 집중 이탈 시 소리 없이 워치에만 짧은 진동 전달"
                    setSound(null, null)
                    enableVibration(true)
                    vibrationPattern = WATCH_HAPTIC_VIBRATION_PATTERN
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_SHARE_BOARD) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SHARE_BOARD,
                    "HS Share Board 호출",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "외부 공유 보드에서 보낸 호출과 빠른 답장 알림"
                    enableVibration(true)
                    setShowBadge(true)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_DELIVERY_PUSH) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DELIVERY_PUSH,
                    "SecondBrain 리포트·배달 알림",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "리뷰 리포트, 브리핑 등 원격 배달 알림"
                    enableVibration(true)
                    setShowBadge(true)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_DELIVERY_PUSH_QUIET) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DELIVERY_PUSH_QUIET,
                    "SecondBrain 조용한 알림",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "진동·소리 없이 조용히 표시되는 원격 배달 알림"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(true)
                }
            )
        }
    }

    fun buildInitialNotification(context: Context): Notification {
        ensureChannel(context)
        val cached = loadCached(context)
        return build(
            context,
            cached ?: ResolvedActivityState(
                logId = null,
                stateId = "free",
                name = "자유",
                icon = "🟢",
                accent = "neutral",
                title = "자유 활동",
                subtitle = "활동 상태 동기화 중…",
                showProgress = false,
                progressPct = null,
                remainingMinutes = null,
                overdue = false,
                guardMode = "off",
                delayCount = 0,
                delayedMinutes = 0,
                buttons = emptyList(),
                undoableUntil = null,
            )
        )
    }

    fun show(context: Context, state: ResolvedActivityState) {
        saveCached(context, state)
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val notif = build(context, state)
        if (Build.VERSION.SDK_INT >= 36) {
            val diagKey = "${state.stateId}:${notif.hasPromotableCharacteristics()}:${nm.canPostPromotedNotifications()}"
            if (diagKey != lastDiagKey) {
                lastDiagKey = diagKey
                CollectorService.log(
                    context,
                    "활동 상태 알림 진단: state=${state.stateId}, promotable=${notif.hasPromotableCharacteristics()}, canPostPromoted=${nm.canPostPromotedNotifications()}"
                )
            }
        }
        nm.cancel(LEGACY_NOTIFICATION_ID)
        nm.cancel(STOPPED_NOTIFICATION_ID)
        nm.notify(NOTIFICATION_ID, notif)
    }

    fun repostCachedOrFallback(context: Context) {
        val cached = loadCached(context)
        if (cached != null) {
            show(context, cached)
        } else {
            ensureChannel(context)
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildInitialNotification(context))
        }
    }

    fun showStoppedAlert(context: Context, reason: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val openPi = PendingIntent.getActivity(
            context,
            400,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val startPi = PendingIntent.getBroadcast(
            context,
            401,
            Intent(context, ActivityStateActionReceiver::class.java).apply {
                action = ActivityStateActionReceiver.ACTION_START_COLLECTOR
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("⚠️ SecondBrain 수집이 꺼져 있습니다")
            .setContentText(reason)
            .setStyle(Notification.BigTextStyle().bigText(reason))
            .setContentIntent(openPi)
            .setOngoing(false)
            .setAutoCancel(false)
            .addAction(Notification.Action.Builder(null as Icon?, "수집 시작", startPi).build())
            .build()
        nm.notify(STOPPED_NOTIFICATION_ID, notif)
    }

    fun cancelStoppedAlert(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(STOPPED_NOTIFICATION_ID)
        nm.cancel(LEGACY_NOTIFICATION_ID)
    }

    fun showMicDegradedAlert(context: Context) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val openPi = PendingIntent.getActivity(
            context,
            403,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val msg = "백그라운드 재시작으로 마이크가 제한되었습니다. 탭해서 앱을 열면 즉시 녹음이 재개됩니다."
        val notif = Notification.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("🎙️ 마이크 녹음이 대기 중입니다")
            .setContentText(msg)
            .setStyle(Notification.BigTextStyle().bigText(msg))
            .setContentIntent(openPi)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        nm.notify(MIC_DEGRADED_NOTIFICATION_ID, notif)
    }

    fun cancelMicDegradedAlert(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(MIC_DEGRADED_NOTIFICATION_ID)
    }

    fun showFocusNudge(
        context: Context,
        data: Map<String, String>,
        fallbackTitle: String? = null,
        fallbackBody: String? = null,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val channelId = selectFocusNudgeChannel(data)
        val title = data["title"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: "🎯 집중 복귀 알림"
        val body = data["body"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackBody?.trim()?.takeIf { it.isNotEmpty() }
            ?: "현재 활동으로 돌아와 볼까요?"

        val openPi = PendingIntent.getActivity(
            context,
            402,
            buildOpenPageIntent(context, "resume", null),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nm = context.getSystemService(NotificationManager::class.java)
        val notif = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .build()
        nm.notify(FOCUS_NUDGE_TAG, FOCUS_NUDGE_NOTIFICATION_ID, notif)
    }

    fun showShareBoardSignal(
        context: Context,
        data: Map<String, String>,
        fallbackTitle: String? = null,
        fallbackBody: String? = null,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val payload = ActivityStateClient.parseShareBoardSignal(data, fallbackTitle, fallbackBody) ?: return
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val notifId = SHARE_BOARD_NOTIFICATION_BASE_ID + (payload.signalId % 1000L).toInt()
        val openPi = PendingIntent.getActivity(
            context,
            10_000 + notifId,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, CHANNEL_SHARE_BOARD)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(payload.title)
            .setContentText(payload.body)
            .setStyle(Notification.BigTextStyle().bigText(payload.body))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)

        val actions = ActivityStateClient.buildShareBoardReplyActions(payload.focusGuardAction)
        val baseReqCode = 20_000 + ((payload.signalId % 100_000L).toInt() * 10)
        actions.forEachIndexed { idx, act ->
            val intent = Intent(context, ActivityStateActionReceiver::class.java).apply {
                action = ActivityStateActionReceiver.ACTION_SHARE_BOARD_REPLY
                putExtra(ActivityStateActionReceiver.EXTRA_SIGNAL_ID, payload.signalId)
                putExtra(ActivityStateActionReceiver.EXTRA_REPLY_TEXT, act.replyText)
                putExtra(ActivityStateActionReceiver.EXTRA_PAUSE_FOCUS_GUARD, act.pauseFocusGuard)
                putExtra(ActivityStateActionReceiver.EXTRA_NOTIF_ID, notifId)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                baseReqCode + idx,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null as Icon?, act.label, pi).build())
        }

        nm.notify(SHARE_BOARD_TAG, notifId, builder.build())
    }

    fun build(context: Context, state: ResolvedActivityState): Notification {
        val subParts = ArrayList<String>()
        if (state.subtitle.isNotBlank()) subParts.add(state.subtitle)
        val rem = state.remainingMinutes
        if (rem != null) {
            subParts.add(if (state.overdue || rem < 0) "${kotlin.math.abs(rem)}분 초과" else "${rem}분 남음")
        }
        if (state.delayCount > 0) {
            subParts.add("미룸 ${state.delayCount}회(+${state.delayedMinutes}분)")
        }
        val bodyText = if (subParts.isEmpty()) state.name else subParts.joinToString(" · ")

        val contentPi = PendingIntent.getActivity(
            context,
            200,
            buildOpenPageIntent(context, "resume", null),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val deletePi = PendingIntent.getBroadcast(
            context,
            201,
            Intent(context, ActivityStateActionReceiver::class.java).apply {
                action = ActivityStateActionReceiver.ACTION_DISMISSED
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("${state.icon} ${state.title}")
            .setContentText(bodyText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)

        val plannedEndMs = ActivityStateClient.parseInstantMs(state.plannedEndAt)
        if (plannedEndMs != null) {
            builder.setWhen(plannedEndMs)
            builder.setShowWhen(true)
            builder.setUsesChronometer(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setChronometerCountDown(true)
            }
        }

        val pct = state.progressPct?.toInt()?.coerceIn(0, 100)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
            builder.setShortCriticalText(ActivityStateClient.formatShortChip(state))
            if (state.showProgress && pct != null) {
                builder.setStyle(
                    Notification.ProgressStyle()
                        .setProgress(pct)
                        .setStyledByProgress(true)
                )
            } else {
                builder.setStyle(Notification.BigTextStyle().bigText(bodyText))
            }
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(bodyText))
            if (state.showProgress && pct != null) {
                builder.setProgress(100, pct, false)
            }
        }

        val canUndo = ActivityStateClient.isUndoable(state.undoableUntil)
        val maxStateButtons = if (canUndo) 2 else 3
        val actionButtons = state.buttons.take(maxStateButtons)
        var reqCode = 300
        for (btn in actionButtons) {
            val pi = if (ActivityStateClient.isDirectOpenAction(btn.id)) {
                val actIntent = Intent(context, ActivityStateActionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(ActivityStateActionReceiver.EXTRA_BUTTON_ID, btn.id)
                }
                PendingIntent.getActivity(
                    context,
                    reqCode++,
                    actIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                val intent = Intent(context, ActivityStateActionReceiver::class.java).apply {
                    action = ActivityStateActionReceiver.ACTION_EXEC_BUTTON
                    putExtra(ActivityStateActionReceiver.EXTRA_BUTTON_ID, btn.id)
                }
                PendingIntent.getBroadcast(
                    context,
                    reqCode++,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val actionBuilder = Notification.Action.Builder(
                null as Icon?,
                btn.label,
                pi,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                actionBuilder.setAuthenticationRequired(btn.requireUnlock)
            }
            builder.addAction(actionBuilder.build())
        }

        if (canUndo) {
            val undoIntent = Intent(context, ActivityStateActionReceiver::class.java).apply {
                action = ActivityStateActionReceiver.ACTION_UNDO
            }
            val undoPi = PendingIntent.getBroadcast(
                context,
                reqCode,
                undoIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    null as Icon?,
                    "되돌리기",
                    undoPi,
                ).build()
            )
        }

        return builder.build()
    }

    fun loadCached(context: Context): ResolvedActivityState? = try {
        val f = File(context.filesDir, CACHE_FILE)
        if (f.isFile) ActivityStateClient.parseResolvedState(f.readText()) else null
    } catch (_: Exception) {
        null
    }

    private fun saveCached(context: Context, state: ResolvedActivityState) {
        try {
            File(context.filesDir, CACHE_FILE).writeText(ActivityStateClient.toJson(state))
        } catch (_: Exception) {}
    }

    fun parseDeepLinkPage(deepLink: String?): String? {
        val trimmed = deepLink?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val withoutQueryOrFragment = trimmed.substringBefore('?').substringBefore('#').trim()
        if (withoutQueryOrFragment.isEmpty()) return null
        val pathPart = if (withoutQueryOrFragment.contains("://")) {
            val afterScheme = withoutQueryOrFragment.substringAfter("://")
            if (afterScheme.startsWith("/")) {
                afterScheme
            } else {
                val slashIdx = afterScheme.indexOf('/')
                if (slashIdx < 0) {
                    afterScheme
                } else {
                    val host = afterScheme.substring(0, slashIdx)
                    val rest = afterScheme.substring(slashIdx + 1).trim('/')
                    if (rest.isEmpty()) host
                    else if (host.equals("open", ignoreCase = true) || host.contains('.')) rest
                    else "$host/$rest"
                }
            }
        } else {
            withoutQueryOrFragment
        }
        return pathPart.trim('/').ifEmpty { null }
    }

    private fun optCleanString(obj: JSONObject?, key: String): String {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
        return obj.optString(key, "").trim()
    }

    private fun optBooleanFlex(obj: JSONObject?, key: String, default: Boolean): Boolean {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return default
        return when (val v = obj.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.trim().lowercase() !in setOf("false", "0", "no", "off", "")
            else -> default
        }
    }

    fun parseDeliveryPushPayload(payload: JSONObject?): DeliveryPushPayload {
        val title = optCleanString(payload, "title").ifBlank { "SecondBrain" }
        val body = optCleanString(payload, "body")
        val deepLink = optCleanString(payload, "deepLink").ifBlank { null }
        val page = parseDeepLinkPage(deepLink)
        val vibrate = optBooleanFlex(payload, "vibrate", default = true)
        val kind = optCleanString(payload, "kind")
        return DeliveryPushPayload(
            title = title,
            body = body,
            deepLink = deepLink,
            page = page,
            vibrate = vibrate,
            kind = kind,
        )
    }

    fun selectDeliveryPushChannel(vibrate: Boolean): String =
        if (vibrate) CHANNEL_DELIVERY_PUSH else CHANNEL_DELIVERY_PUSH_QUIET

    fun buildDeliveryPushIntent(context: Context, page: String?, deepLink: String? = null): Intent {
        val openPageIntent = Intent().apply {
            component = ComponentName(MOBILE_PACKAGE, OPEN_PAGE_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (!page.isNullOrBlank()) putExtra("page", page)
            if (!deepLink.isNullOrBlank()) putExtra("deepLink", deepLink)
        }
        val pm = runCatching { context.packageManager }.getOrNull()
        val canOpenTarget = pm != null && runCatching { pm.resolveActivity(openPageIntent, 0) != null }.getOrDefault(false)
        if (canOpenTarget) return openPageIntent

        val launch = pm?.let { runCatching { it.getLaunchIntentForPackage(MOBILE_PACKAGE) }.getOrNull() }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (!page.isNullOrBlank()) launch.putExtra("page", page)
            if (!deepLink.isNullOrBlank()) launch.putExtra("deepLink", deepLink)
            return launch
        }

        return Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    fun showDeliveryPush(
        context: Context,
        payload: DeliveryPushPayload,
        commandId: Long = 0L,
    ): DeliveryPushStatus {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return DeliveryPushStatus.PERMISSION_DENIED
        }
        return try {
            ensureChannel(context)
            val nm = context.getSystemService(NotificationManager::class.java)
                ?: return DeliveryPushStatus.FAILED
            val slot = ((if (commandId > 0L) commandId else System.currentTimeMillis()) % 1000L).toInt()
            val notifId = DELIVERY_PUSH_NOTIFICATION_BASE_ID + slot
            val reqCode = 30_000 + notifId
            val openPi = PendingIntent.getActivity(
                context,
                reqCode,
                buildDeliveryPushIntent(context, payload.page, payload.deepLink),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val channelId = selectDeliveryPushChannel(payload.vibrate)
            val builder = Notification.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(payload.title)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
            if (payload.body.isNotBlank()) {
                builder.setContentText(payload.body)
                builder.setStyle(Notification.BigTextStyle().bigText(payload.body))
            }
            nm.notify(DELIVERY_PUSH_TAG, notifId, builder.build())
            DeliveryPushStatus.SHOWN
        } catch (_: SecurityException) {
            DeliveryPushStatus.PERMISSION_DENIED
        } catch (e: Exception) {
            CollectorService.log(context, "배달 푸시 알림 표시 실패: ${e.message}")
            DeliveryPushStatus.FAILED
        }
    }

    fun buildOpenPageIntent(context: Context, page: String, threadId: Long?): Intent {
        val launch = context.packageManager.getLaunchIntentForPackage(MOBILE_PACKAGE)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            launch.putExtra("page", page)
            if (threadId != null) launch.putExtra("threadId", threadId)
            return launch
        }
        return Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }
}
