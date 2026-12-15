package dev.hyeseong.lifelog.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hyeseong.lifelog.collector.activity.ActivityStateNotifier
import dev.hyeseong.lifelog.collector.core.Config

/** 부팅 및 앱 업데이트 후 자동 시작. 켜지지 않을 때는 수집 중지 알림만 띄운다. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val cfg = try {
            Config(context)
        } catch (e: Exception) {
            CollectorService.log(context, "자동 시작: 설정을 못 읽음 $e")
            ActivityStateNotifier.showStoppedAlert(context, "설정을 읽을 수 없어 수집을 시작하지 못했습니다.")
            return
        }
        if (!cfg.autostart || !cfg.isComplete) {
            CollectorService.log(context, "자동 시작 꺼짐(action=$action, autostart=${cfg.autostart}, 설정=${cfg.isComplete})")
            ActivityStateNotifier.showStoppedAlert(context, "수집이 꺼져 있습니다. [수집 시작]을 눌러 켜세요.")
            return
        }
        try {
            context.startForegroundService(Intent(context, CollectorService::class.java))
            CollectorService.log(context, "자동 시작($action)")
        } catch (e: Exception) {
            CollectorService.log(context, "자동 시작 실패($action): $e")
            ActivityStateNotifier.showStoppedAlert(context, "백그라운드 자동 시작이 제한되었습니다. 눌러서 수집을 켜세요.")
        }
    }
}
