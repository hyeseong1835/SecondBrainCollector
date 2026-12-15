package dev.hyeseong.lifelog.collector.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.core.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 상시 활동 상태 알림(Live Update / Now Bar)의 액션 버튼 · Undo · 실수 스와이프 삭제 복원 · 수집 재시작 수신기.
 */
class ActivityStateActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_EXEC_BUTTON = "dev.hyeseong.secondbrain.collector.ACTION_EXEC_ACTIVITY_BUTTON"
        const val ACTION_UNDO = "dev.hyeseong.secondbrain.collector.ACTION_UNDO_ACTIVITY_STATE"
        const val ACTION_DISMISSED = "dev.hyeseong.secondbrain.collector.ACTION_ACTIVITY_NOTIF_DISMISSED"
        const val ACTION_START_COLLECTOR = "dev.hyeseong.secondbrain.collector.ACTION_START_COLLECTOR"
        const val EXTRA_BUTTON_ID = "buttonId"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        val action = intent.action
        val buttonId = intent.getStringExtra(EXTRA_BUTTON_ID)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val cfg = Config(appCtx)
                when (action) {
                    ACTION_EXEC_BUTTON -> if (!buttonId.isNullOrBlank()) {
                        val res = ActivityStateClient.executeButton(cfg, buttonId)
                        if (res != null) {
                            ActivityStateNotifier.show(appCtx, res.state)
                            if (res.openThreadId != null) {
                                appCtx.startActivity(ActivityStateNotifier.buildOpenPageIntent(appCtx, "assistant", res.openThreadId))
                            } else if (!res.openHub.isNullOrBlank()) {
                                appCtx.startActivity(ActivityStateNotifier.buildOpenPageIntent(appCtx, "resume", null))
                            }
                        }
                    }
                    ACTION_UNDO -> {
                        val state = ActivityStateClient.undo(cfg)
                        if (state != null) ActivityStateNotifier.show(appCtx, state)
                    }
                    ACTION_DISMISSED -> {
                        if (!CollectorService.running) return@launch
                        val waitMs = DismissBackoff.nextDelayMs()
                        CollectorService.log(appCtx, "활동 상태 상시 알림이 닫힘 → ${waitMs}ms 후 자동 복원")
                        delay(waitMs)
                        if (!CollectorService.running) return@launch
                        ActivityStateNotifier.repostCachedOrFallback(appCtx)
                        val fresh = ActivityStateClient.fetchCurrent(cfg)
                        if (fresh != null) ActivityStateNotifier.show(appCtx, fresh)
                    }
                    ACTION_START_COLLECTOR -> {
                        cfg.autostart = true
                        ActivityStateNotifier.cancelStoppedAlert(appCtx)
                        appCtx.startForegroundService(Intent(appCtx, CollectorService::class.java))
                        CollectorService.log(appCtx, "중지 알림에서 수집 시작 실행")
                    }
                }
            } catch (e: Exception) {
                CollectorService.log(appCtx, "활동 상태 알림 처리 실패($action): ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
