package dev.hyeseong.lifelog.collector.core

import org.json.JSONArray
import java.security.MessageDigest

/** 서버 `GET /api/releases` 한 항목(앱별 최신 릴리스). */
data class Release(
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
    val bytes: Long,
    val fileName: String,
    val notes: String?,
)

/** 업데이트 판정 순수 로직(안드로이드 의존 없음, 단위시험 대상). */
object ReleaseLogic {
    /** 앱 시작·복귀 때 자동 확인 간격(6시간) */
    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000

    fun parse(json: String, app: String): Release? {
        val arr = JSONArray(json)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.optString("app").equals(app, ignoreCase = true)) continue
            val sha = o.optString("blobSha256").lowercase()
            if (sha.length != 64) return null
            val name = o.optString("versionName")
            return Release(
                versionCode = o.optInt("versionCode"),
                versionName = name,
                sha256 = sha,
                bytes = o.optLong("bytes"),
                fileName = o.optString("fileName").ifBlank { "$app-$name.apk" },
                notes = o.optString("notes").takeIf { it.isNotBlank() && it != "null" },
            )
        }
        return null
    }

    fun isNewer(installedCode: Int, latestCode: Int) = latestCode > installedCode

    fun shouldAutoCheck(nowMs: Long, lastCheckMs: Long) = lastCheckMs <= 0L || nowMs - lastCheckMs >= CHECK_INTERVAL_MS || nowMs < lastCheckMs

    fun sha256Matches(actualHex: String, expectedHex: String) = actualHex.equals(expectedHex, ignoreCase = true)

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

    fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }
}
