package dev.hyeseong.lifelog.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hyeseong.lifelog.collector.core.Config

/** 수집 중지 경고 알림의 [수집 시작] 액션 수신기. */
class CollectorActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_START_COLLECTOR = "dev.hyeseong.secondbrain.collector.ACTION_START_COLLECTOR"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_START_COLLECTOR) return
        val appCtx = context.applicationContext
        val cfg = Config(appCtx)
        cfg.autostart = true
        CollectorNotifier.cancelStoppedAlert(appCtx)
        runCatching {
            appCtx.startForegroundService(Intent(appCtx, CollectorService::class.java))
            CollectorService.log(appCtx, "중지 알림에서 수집 시작 실행")
        }.onFailure { e ->
            CollectorService.log(appCtx, "중지 알림에서 수집 시작 실패: ${e.message}")
        }
    }
}
