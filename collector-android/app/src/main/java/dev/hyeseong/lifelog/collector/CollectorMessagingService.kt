package dev.hyeseong.lifelog.collector

import android.content.Intent
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.hyeseong.lifelog.collector.activity.ActivityStateNotifier
import dev.hyeseong.lifelog.collector.core.CollectorFcm

/**
 * 수집기 직접 FCM 수신기:
 * - node_command 수신 시 CollectorService의 NodeSync를 즉시 깨워 명령을 처리한다.
 * - 새 FCM 토큰 발급 시 캐시를 갱신하고 서비스 실행 중이면 즉시 하트비트로 보고한다.
 */
class CollectorMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        CollectorFcm.cacheToken(token)
        CollectorService.log(applicationContext, "FCM 토큰 갱신")
        if (CollectorService.running) {
            val svc = Intent(applicationContext, CollectorService::class.java).apply {
                action = CollectorService.ACTION_WAKE_SYNC
            }
            try {
                startForegroundService(svc)
            } catch (e: Exception) {
                CollectorService.log(applicationContext, "FCM 토큰 갱신 보고 깨우기 실패: ${e.message}")
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        when (message.data["kind"]) {
            "node_command" -> {
                val cmdKind = message.data["commandKind"] ?: ""
                CollectorService.log(applicationContext, "원격 명령 깨우기 수신(FCM): $cmdKind")
                val svc = Intent(applicationContext, CollectorService::class.java).apply {
                    action = CollectorService.ACTION_WAKE_SYNC
                    putExtra("commandKind", cmdKind)
                }
                try {
                    startForegroundService(svc)
                } catch (e: Exception) {
                    CollectorService.log(applicationContext, "원격 명령 서비스 깨우기 실패: ${e.message}")
                }
            }
            "activity_state_changed" -> {
                val stateId = message.data["stateId"] ?: ""
                CollectorService.log(applicationContext, "활동 상태 변경 푸시 수신(FCM): $stateId")
                val svc = Intent(applicationContext, CollectorService::class.java).apply {
                    action = CollectorService.ACTION_REFRESH_ACTIVITY_STATE
                }
                try {
                    startForegroundService(svc)
                } catch (e: Exception) {
                    CollectorService.log(applicationContext, "활동 상태 알림 깨우기 실패: ${e.message}")
                }
            }
            "share_board_signal" -> {
                val signalId = message.data["signalId"] ?: ""
                val boardSlug = message.data["boardSlug"] ?: ""
                CollectorService.log(applicationContext, "Share Board 시그널 수신(FCM): board=$boardSlug, signalId=$signalId")
                ActivityStateNotifier.showShareBoardSignal(
                    applicationContext,
                    message.data,
                    message.notification?.title,
                    message.notification?.body,
                )
            }
            else -> {
                if (ActivityStateNotifier.isFocusNudgeMessage(message.data)) {
                    val channel = ActivityStateNotifier.selectFocusNudgeChannel(message.data)
                    CollectorService.log(
                        applicationContext,
                        "집중 가드 넛지 수신(FCM): kind=${message.data["kind"]}, channel=$channel",
                    )
                    ActivityStateNotifier.showFocusNudge(
                        applicationContext,
                        message.data,
                        message.notification?.title,
                        message.notification?.body,
                    )
                }
            }
        }
    }
}
