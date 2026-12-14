package dev.hyeseong.lifelog.collector.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 워치의 작은 화면에서 URL/API 키를 직접 타이핑하지 않도록 ADB 1줄로 프로비저닝한다.
 * 예: adb shell am broadcast -a dev.hyeseong.secondbrain.collector.watch.PROVISION -n dev.hyeseong.secondbrain.collector.watch/dev.hyeseong.lifelog.collector.watch.ProvisionReceiver --es url https://sb.hsdev.kr --es key <KEY> --es device watch5
 */
class ProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cfg = WatchConfig(context)
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { cfg.apiUrl = it }
        intent.getStringExtra("key")?.takeIf { it.isNotBlank() }?.let { cfg.apiKey = it }
        intent.getStringExtra("device")?.takeIf { it.isNotBlank() }?.let { cfg.device = it }
        if (cfg.isConfigured) {
            runCatching { WatchCollectorService.start(context) }
        }
    }
}
