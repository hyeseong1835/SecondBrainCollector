package dev.hyeseong.lifelog.collector.activity

import android.app.Activity
import android.os.Bundle
import dev.hyeseong.lifelog.collector.CollectorService
import dev.hyeseong.lifelog.collector.core.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 상시 활동 상태 알림에서 앱을 여는 액션 버튼 전용 투명 Activity.
 * Android 12+에서는 BroadcastReceiver(트램폴린) 안에서 startActivity가 차단되므로,
 * 앱 열기 액션은 PendingIntent.getActivity로 이 Activity를 직접 띄운 뒤 버튼 API 실행 → 대상 앱 화면으로 이동한다.
 */
class ActivityStateActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val buttonId = intent?.getStringExtra(ActivityStateActionReceiver.EXTRA_BUTTON_ID)?.trim().orEmpty()
        if (buttonId.isEmpty()) {
            finish()
            return
        }
        val appCtx = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            var targetPage: String? = null
            var targetThreadId: Long? = null
            try {
                val cfg = Config(appCtx)
                val res = ActivityStateClient.executeButton(cfg, buttonId)
                if (res != null) {
                    ActivityStateNotifier.show(appCtx, res.state)
                    when {
                        res.openThreadId != null -> {
                            targetPage = "assistant"
                            targetThreadId = res.openThreadId
                        }
                        !res.openHub.isNullOrBlank() -> {
                            targetPage = "resume"
                        }
                    }
                } else {
                    targetPage = ActivityStateClient.directOpenFallbackPage(buttonId)
                }
            } catch (e: Exception) {
                CollectorService.log(appCtx, "활동 상태 직접 열기 액션 실패($buttonId): ${e.message}")
                targetPage = ActivityStateClient.directOpenFallbackPage(buttonId)
            }

            withContext(Dispatchers.Main) {
                if (!targetPage.isNullOrBlank()) {
                    runCatching {
                        startActivity(ActivityStateNotifier.buildOpenPageIntent(this@ActivityStateActionActivity, targetPage, targetThreadId))
                    }
                }
                finish()
            }
        }
    }
}
