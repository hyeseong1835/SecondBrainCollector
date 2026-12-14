package dev.hyeseong.lifelog.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * SecondBrainMobile 앱이 FCM(node_command)을 받으면 이 리시버로 브로드캐스트를 보내
 * 수집기 서비스의 NodeSync를 즉시 깨워 원격 재시작 등의 명령을 바로 처리하게 한다.
 */
class NodeCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_NODE_COMMAND) return
        val cmdKind = intent.getStringExtra("commandKind") ?: ""
        CollectorService.log(context, "원격 명령 깨우기 수신(FCM): $cmdKind")
        val svc = Intent(context, CollectorService::class.java).apply {
            action = CollectorService.ACTION_WAKE_SYNC
            putExtra("commandKind", cmdKind)
        }
        try {
            context.startForegroundService(svc)
        } catch (e: Exception) {
            CollectorService.log(context, "원격 명령 서비스 깨우기 실패: ${e.message}")
        }
    }

    companion object {
        const val ACTION_NODE_COMMAND = "dev.hyeseong.secondbrain.collector.ACTION_NODE_COMMAND"
    }
}
