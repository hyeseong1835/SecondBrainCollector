package dev.hyeseong.lifelog.collector

import android.app.Application
import dev.hyeseong.lifelog.collector.core.CollectorFcm

/** 수집기 앱 시작: FCM 푸시 깨우기를 위해 화면/서비스 실행 전 FirebaseApp을 초기화한다. */
class CollectorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CollectorFcm.init(this)
    }
}
