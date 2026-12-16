package dev.hyeseong.lifelog.collector.core

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/**
 * 수집기 설정. 기기 롤 비밀번호는 Keystore 기반 EncryptedSharedPreferences에만 둔다(Documents/인증·권한.md 3절).
 * 풀러(Supabase)는 사용자 이름이 `롤.프로젝트ref` 꼴이어야 한다 → tenant.
 */
class Config(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context, "lifelog-config", MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV, EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    var device: String get() = prefs.getString("device", "") ?: ""; set(v) = prefs.edit().putString("device", v).apply()
    var host: String get() = prefs.getString("host", "") ?: ""; set(v) = prefs.edit().putString("host", v).apply()
    var port: Int get() = prefs.getInt("port", 5432); set(v) = prefs.edit().putInt("port", v).apply()
    var database: String get() = prefs.getString("database", "postgres") ?: "postgres"; set(v) = prefs.edit().putString("database", v).apply()
    var tenant: String get() = prefs.getString("tenant", "") ?: ""; set(v) = prefs.edit().putString("tenant", v).apply()
    var ssl: Boolean get() = prefs.getBoolean("ssl", true); set(v) = prefs.edit().putBoolean("ssl", v).apply()
    /** 사용자가 마지막으로 수집 시작을 눌러 둔 상태. 부팅 뒤 자동 시작 여부 */
    var autostart: Boolean get() = prefs.getBoolean("autostart", false); set(v) = prefs.edit().putBoolean("autostart", v).apply()
    /** 한 번만 하는 데이터 고침 표시(예: "steps_hourly_v1") */
    fun done(key: String) = prefs.getBoolean("done_$key", false)
    fun markDone(key: String) = prefs.edit().putBoolean("done_$key", true).apply()
    var password: String get() = prefs.getString("password", "") ?: ""; set(v) = prefs.edit().putString("password", v).apply()

    /** SecondBrainApi 주소(SecondBrain DB 이전 7단계). 있으면 DB에 직접 붙지 않고 API를 거친다. 키는 종류 collector, 이름 = 기기 id. */
    var apiUrl: String get() = prefs.getString("api_url", "") ?: ""; set(v) = prefs.edit().putString("api_url", v).apply()
    var apiKey: String get() = prefs.getString("api_key", "") ?: ""; set(v) = prefs.edit().putString("api_key", v).apply()
    val usesApi get() = apiUrl.isNotBlank()
    /** 서버 blobs 업로드·검증 완료 뒤 폰 녹음 파일을 자동 삭제하기까지 유예 시간(시간). 기본 48, 0=즉시 삭제, -1=삭제 안 함. */
    var recordingDeleteHours: Int get() = prefs.getInt("recording_delete_hours", 48); set(v) = prefs.edit().putInt("recording_delete_hours", v).apply()
    /** 경량 하트비트·녹음 업로드 동기화 주기(분). 기본 15분. */
    var nodeSyncIntervalMinutes: Int get() = prefs.getInt("node_sync_interval_min", 15); set(v) = prefs.edit().putInt("node_sync_interval_min", v.coerceIn(1, 240)).apply()
    /** 녹음 완료 판정 최소 경과 시간(분). 기본 2분. */
    var recordingMinAgeMinutes: Int get() = prefs.getInt("recording_min_age_min", 2); set(v) = prefs.edit().putInt("recording_min_age_min", v.coerceIn(1, 60)).apply()
    /** 하트비트로 보고할 역할 목록(쉼표 구분). 기본 collector,mobile. */
    var nodeRoles: String get() = prefs.getString("node_roles", "collector,mobile") ?: "collector,mobile"; set(v) = prefs.edit().putString("node_roles", v).apply()
    /** 통화 녹음(/sdcard/Recordings/Call) 서버 자동 업로드 여부. 통화 녹음은 폰에서 자동 삭제하지 않는다. */
    var callRecordingUpload: Boolean get() = prefs.getBoolean("call_recording_upload", true); set(v) = prefs.edit().putBoolean("call_recording_upload", v).apply()

    /** 삼성 공유 가족 캘린더·기기 캘린더 자동 동기화 여부(READ_CALENDAR 권한 허용 시 동작). */
    var calendarSyncEnabled: Boolean get() = prefs.getBoolean("calendar_sync_enabled", true); set(v) = prefs.edit().putBoolean("calendar_sync_enabled", v).apply()
    /** 사용자가 캘린더 선택을 한 번 이상 저장했는지. false면 표시 중인(VISIBLE) 모든 캘린더를 기본 동기화한다. */
    var calendarSelectionConfigured: Boolean get() = prefs.getBoolean("calendar_sel_configured", false); set(v) = prefs.edit().putBoolean("calendar_sel_configured", v).apply()
    var calendarSelectedIds: Set<Long>
        get() = (prefs.getString("calendar_selected_ids", "") ?: "")
            .split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
        set(v) {
            prefs.edit()
                .putBoolean("calendar_sel_configured", true)
                .putString("calendar_selected_ids", v.sorted().joinToString(","))
                .apply()
        }
    fun isCalendarSelected(calendarId: Long, visible: Boolean): Boolean =
        if (!calendarSelectionConfigured) visible else calendarId in calendarSelectedIds

    var calendarLastSyncAt: String get() = prefs.getString("calendar_last_sync_at", "") ?: ""; set(v) = prefs.edit().putString("calendar_last_sync_at", v).apply()
    var calendarLastSyncSummary: String get() = prefs.getString("calendar_last_sync_summary", "") ?: ""; set(v) = prefs.edit().putString("calendar_last_sync_summary", v).apply()

    val user get() = "lifelog_device_$device" + if (tenant.isEmpty()) "" else ".$tenant"
    val isComplete get() = device.isNotEmpty() && (if (usesApi) apiKey.isNotEmpty() else host.isNotEmpty() && password.isNotEmpty())

    fun jdbcUrl() = "jdbc:postgresql://$host:$port/$database?sslmode=${if (ssl) "require" else "prefer"}&ApplicationName=lifelog-collector-android&connectTimeout=15&socketTimeout=60"

    companion object {
        fun pluginsDir(context: Context) = File(context.filesDir, "plugins")
        fun logFile(context: Context) = File(context.filesDir, "collector.log")
        fun queuePath(context: Context) = File(context.filesDir, "queue.db").path
    }
}
