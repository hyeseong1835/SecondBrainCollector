package dev.hyeseong.lifelog.collector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import dev.hyeseong.lifelog.collector.ui.MainActivity

/**
 * collector-android 최소 알림 전담:
 * - 상시 무음 FGS 알림(IMPORTANCE_LOW, 배지·소리·진동 없음)
 * - 수집 중지 경고 알림
 * - 마이크 녹음 저하 경고 알림
 * 사용자 접점 알림(활동 상태, Share Board, 집중 가드, 배달 푸시 등)은 모두 SecondBrainMobile로 이관되었다.
 */
object CollectorNotifier {
    const val CHANNEL_FGS = "collector_running"
    const val CHANNEL_ALERT = "collector_alert"
    const val NOTIFICATION_ID = 1
    const val LEGACY_NOTIFICATION_ID = 2
    const val STOPPED_NOTIFICATION_ID = 3
    const val MIC_DEGRADED_NOTIFICATION_ID = 4
    private const val LEGACY_FOCUS_NUDGE_ID = 4001

    private val LEGACY_CHANNELS = listOf(
        "activity_state",
        "focus_guard_watch_haptic",
        "share_board_signals",
        "delivery_push",
        "delivery_push_quiet",
        "lifelog",
    )

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        for (legacy in LEGACY_CHANNELS) {
            runCatching { nm.deleteNotificationChannel(legacy) }
        }
        nm.cancel(LEGACY_NOTIFICATION_ID)
        nm.cancel("focus-guard-nudge", LEGACY_FOCUS_NUDGE_ID)

        if (nm.getNotificationChannel(CHANNEL_FGS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_FGS,
                    "수집 서비스",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "백그라운드 데이터 수집 및 업로드 유지"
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
                    "수집 오류 경고",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "수집 중지 또는 마이크 제한 시 표시"
                    setShowBadge(true)
                }
            )
        }
    }

    private fun canNotify(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun buildRunningNotification(context: Context): Notification {
        ensureChannels(context)
        val openPi = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CHANNEL_FGS)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("수집 실행 중")
            .setContentText("백그라운드 데이터 수집 및 업로드 유지")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .build()
    }

    fun showStoppedAlert(context: Context, reason: String) {
        if (!canNotify(context)) return
        ensureChannels(context)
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
            Intent(context, CollectorActionReceiver::class.java).apply {
                action = CollectorActionReceiver.ACTION_START_COLLECTOR
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("수집 중지됨")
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
        if (!canNotify(context)) return
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val openPi = PendingIntent.getActivity(
            context,
            403,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val msg = "백그라운드 재시작으로 제한됨 · 탭하여 재개"
        val notif = Notification.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("마이크 녹음 대기 중")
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
}
