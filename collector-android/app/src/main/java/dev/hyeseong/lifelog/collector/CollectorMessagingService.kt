package dev.hyeseong.lifelog.collector

import android.content.Intent
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.hyeseong.lifelog.collector.core.CollectorFcm

/**
 * 수집기 직접 FCM 수신기 (수집 제어 전용):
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
        if (message.data["kind"] != "node_command") return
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
}
