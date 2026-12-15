package dev.hyeseong.lifelog.collector.core

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import dev.hyeseong.lifelog.collector.BuildConfig
import dev.hyeseong.lifelog.collector.CollectorService
import kotlinx.coroutines.tasks.await

/**
 * 원격 명령 즉시 깨우기(FCM) 초기화 및 토큰 관리.
 * google-services.json 값은 빌드 시 BuildConfig.FCM_*에 들어가며, 토큰은 NodeSync 하트비트 meta.fcmToken으로만 보고한다.
 */
object CollectorFcm {
    val configured: Boolean
        get() = BuildConfig.FCM_APIKEY.isNotBlank() && BuildConfig.FCM_APPID.isNotBlank()

    @Volatile
    private var cachedToken: String? = null

    fun init(context: Context) {
        if (!configured || FirebaseApp.getApps(context).isNotEmpty()) return
        FirebaseApp.initializeApp(
            context,
            FirebaseOptions.Builder()
                .setProjectId(BuildConfig.FCM_PROJECTID)
                .setApplicationId(BuildConfig.FCM_APPID)
                .setApiKey(BuildConfig.FCM_APIKEY)
                .setGcmSenderId(BuildConfig.FCM_SENDERID)
                .build(),
        )
    }

    fun cacheToken(token: String?) {
        if (!token.isNullOrBlank()) cachedToken = token
    }

    fun peekCachedToken(): String? = cachedToken

    suspend fun getToken(context: Context): String? {
        if (!configured) return null
        cachedToken?.takeIf { it.isNotBlank() }?.let { return it }
        init(context)
        return try {
            FirebaseMessaging.getInstance().token.await()
                .takeIf { it.isNotBlank() }
                ?.also { cachedToken = it }
        } catch (e: Exception) {
            CollectorService.log(context, "FCM 토큰 조회 실패: ${e.message}")
            null
        }
    }
}
