package dev.hyeseong.lifelog.collector.activity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.ui.MainActivity
import java.io.File

/**
 * 네이버 지도 대중교통 알림 스타일의 단일 상시 활동 상태 알림(ID=1, 포그라운드 서비스 겸용).
 * 수집 중일 때는 별도 "수집 중" 알림을 띄우지 않고 이 알림 하나만 표시하며, 수집이 멈춘 경우에만 ID=3 경고 알림을 띄운다.
 */
object ActivityStateNotifier {
    const val CHANNEL_ID = "activity_state"
    const val CHANNEL_ALERT = "collector_alert"
    const val NOTIFICATION_ID = 1
    const val LEGACY_NOTIFICATION_ID = 2
    const val STOPPED_NOTIFICATION_ID = 3
    private const val MOBILE_PACKAGE = "dev.hyeseong.secondbrain"
    private const val CACHE_FILE = "activity_state_cache.json"
    @Volatile private var lastDiagKey: String? = null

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
