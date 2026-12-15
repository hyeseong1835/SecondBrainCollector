package dev.hyeseong.lifelog.collector.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.core.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 상시 활동 상태 알림(Live Update / Now Bar)의 액션 버튼 및 Undo 브로드캐스트 수신기.
 */
class ActivityStateActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_EXEC_BUTTON = "dev.hyeseong.secondbrain.collector.ACTION_EXEC_ACTIVITY_BUTTON"
        const val ACTION_UNDO = "dev.hyeseong.secondbrain.collector.ACTION_UNDO_ACTIVITY_STATE"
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
                }
            } catch (e: Exception) {
                CollectorService.log(appCtx, "활동 상태 알림 버튼 처리 실패: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
