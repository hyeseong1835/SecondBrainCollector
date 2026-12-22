package dev.hyeseong.lifelog.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
            CollectorNotifier.showStoppedAlert(context, "설정 읽기 실패로 수집 시작 불가")
            return
        }
        if (!cfg.autostart || !cfg.isComplete) {
            CollectorService.log(context, "자동 시작 꺼짐(action=$action, autostart=${cfg.autostart}, 설정=${cfg.isComplete})")
            CollectorNotifier.showStoppedAlert(context, "수집 중지 상태 · 탭하여 시작")
            return
        }
        try {
            context.startForegroundService(Intent(context, CollectorService::class.java))
            CollectorService.log(context, "자동 시작($action)")
        } catch (e: Exception) {
            CollectorService.log(context, "자동 시작 실패($action): $e")
            CollectorNotifier.showStoppedAlert(context, "백그라운드 자동 시작 제한됨 · 탭하여 시작")
        }
    }
}
