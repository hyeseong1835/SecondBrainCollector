package dev.hyeseong.lifelog.collector.sources

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.DetectedActivity
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** 네이티브 소스(Documents/수집기 호스트 API.md 1절). 원시 값만 낸다. emit은 아무 스레드에서나. */
interface EventSource : AutoCloseable {
    val id: String
    fun start(emit: (JSONObject) -> Unit)
}

interface ReadSource {
    val id: String
    fun read(args: JSONObject): String
}

/** 화면 켬·끔·잠금 해제. { time, kind: on | off | unlock } */
class ScreenSource(private val context: Context) : EventSource {
    override val id = "screen"
    private var receiver: BroadcastReceiver? = null
    override fun start(emit: (JSONObject) -> Unit) {
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val kind = when (i.action) { Intent.ACTION_SCREEN_ON -> "on"; Intent.ACTION_SCREEN_OFF -> "off"; Intent.ACTION_USER_PRESENT -> "unlock"; else -> return }
                emit(JSONObject().put("time", Instant.now().toString()).put("kind", kind))
            }
        }
        context.registerReceiver(receiver, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) }, Context.RECEIVER_EXPORTED)
    }
    override fun close() { receiver?.let { context.unregisterReceiver(it) }; receiver = null }
}

/**
 * 위치 갱신 + 가변 GPS 샘플링 + ActivityRecognition.
 * 세부 수치(base_interval_min, moving_interval_min, still_return_min, min_battery_pct, pause_in_power_save,
 * activity_recognition, transit_ssids)는 phone-location 플러그인 설정을 따른다.
 */
class LocationSource(
    private val context: Context,
    private val settingsProvider: () -> JSONObject = { JSONObject() },
) : EventSource {
    override val id = "location"
    private val lm = context.getSystemService(LocationManager::class.java)
    private val bm = context.getSystemService(BatteryManager::class.java)
    private val pm = context.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: LocationListener? = null
    private var emitFn: ((JSONObject) -> Unit)? = null
    private var currentIntervalMin = -1
    private var moving = false
    private var lastActivityName: String? = null
    private var activityReceiver: BroadcastReceiver? = null
    private var activityPendingIntent: PendingIntent? = null
    private var returnToBaseRunnable: Runnable? = null

    private val actAction = "dev.hyeseong.secondbrain.collector.ACTION_ACTIVITY_UPDATE"

    @SuppressLint("MissingPermission")
    override fun start(emit: (JSONObject) -> Unit) {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) throw IllegalStateException("위치 권한이 없습니다")
        emitFn = emit
        listener = LocationListener { loc: Location ->
            val o = JSONObject()
                .put("time", Instant.ofEpochMilli(loc.time).toString())
                .put("lat", loc.latitude)
                .put("lon", loc.longitude)
                .put("accuracy", loc.accuracy.toDouble())
                .put("provider", loc.provider ?: JSONObject.NULL)
            if (loc.hasSpeed()) o.put("speed", loc.speed.toDouble()) else o.put("speed", JSONObject.NULL)
            if (loc.hasBearing()) o.put("bearing", loc.bearing.toDouble()) else o.put("bearing", JSONObject.NULL)
            emit(o)
        }
        applyInterval(baseIntervalMin())
        startActivityRecognition()
    }

    /** network 이벤트 기반 이동 트리거(transit_ssids 접속 또는 Wi-Fi 이탈). */
    fun notifyNetworkHint(ev: JSONObject) {
        if (ev.optString("transport") != "wifi") return
        val s = safeSettings()
        val transitSsids = HashSet<String>()
        val arr = s.optJSONArray("transit_ssids")
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i)?.takeIf { it.isNotBlank() }?.let { transitSsids.add(it) }
        if (transitSsids.isEmpty()) transitSsids.add("RBUS WiFi Secure")
        val kind = ev.optString("kind")
        val ssid = ev.optString("ssid")
        if (kind != "lost" && ssid in transitSsids) setMoving(true, "wifi_transit")
        else if (kind == "lost" && ssid.isNotBlank() && ssid !in transitSsids) setMoving(true, "wifi_lost")
    }

    private fun safeSettings(): JSONObject = try { settingsProvider() } catch (_: Exception) { JSONObject() }
    private fun baseIntervalMin(): Int = safeSettings().optInt("base_interval_min", 10).coerceIn(1, 60)
    private fun movingIntervalMin(): Int = safeSettings().optInt("moving_interval_min", 2).coerceIn(1, 30)
    private fun stillReturnMin(): Int = safeSettings().optInt("still_return_min", 5).coerceIn(1, 60)
    private fun minBatteryPct(): Int = safeSettings().optInt("min_battery_pct", 20).coerceIn(0, 100)
    private fun pauseInPowerSave(): Boolean = safeSettings().optBoolean("pause_in_power_save", true)
    private fun activityEnabled(): Boolean = safeSettings().optBoolean("activity_recognition", true)

    private fun guardAllowsFast(): Boolean {
        val bat = try { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100 } catch (_: Exception) { 100 }
        if (bat in 0..100 && bat < minBatteryPct()) return false
        if (pauseInPowerSave() && (pm?.isPowerSaveMode == true)) return false
        return true
    }

    private fun setMoving(next: Boolean, @Suppress("UNUSED_PARAMETER") reason: String) {
        returnToBaseRunnable?.let { mainHandler.removeCallbacks(it) }; returnToBaseRunnable = null
        if (next) {
            moving = true
            applyInterval(if (guardAllowsFast()) movingIntervalMin() else baseIntervalMin())
        } else {
            if (!moving) return
            val r = Runnable {
                moving = false
                applyInterval(baseIntervalMin())
            }
            returnToBaseRunnable = r
            mainHandler.postDelayed(r, stillReturnMin() * 60_000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun applyInterval(min: Int) {
        val l = listener ?: return
        if (min == currentIntervalMin) return
        try { lm.removeUpdates(l) } catch (_: Exception) {}
        val req = LocationRequest.Builder(min * 60 * 1000L)
            .setQuality(if (min <= 3 && guardAllowsFast()) LocationRequest.QUALITY_HIGH_ACCURACY else LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
            .setMinUpdateDistanceMeters(0f)
            .build()
        val provider = if (lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.NETWORK_PROVIDER
        try {
            lm.requestLocationUpdates(provider, req, context.mainExecutor, l)
            currentIntervalMin = min
        } catch (e: Exception) {
            android.util.Log.w("LifeLog", "location 주기 변경 실패: $e")
        }
    }

    private fun startActivityRecognition() {
        if (!activityEnabled()) return
        if (context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val recv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    try {
                        val res = ActivityRecognitionResult.extractResult(i) ?: return
                        val best = res.mostProbableActivity
                        val name = activityName(best.type)
                        val conf = best.confidence
                        if (name != lastActivityName) {
                            lastActivityName = name
                            emitFn?.invoke(JSONObject()
                                .put("time", Instant.now().toString())
                                .put("kind", "activity")
                                .put("activity", name)
                                .put("confidence", conf))
                        }
                        if (name in setOf("IN_VEHICLE", "ON_BICYCLE", "ON_FOOT", "WALKING", "RUNNING")) setMoving(true, name)
                        else if (name == "STILL") setMoving(false, "STILL")
                    } catch (e: Exception) {
                        android.util.Log.w("LifeLog", "activity 수신 실패: $e")
                    }
                }
            }
            context.registerReceiver(recv, IntentFilter(actAction), Context.RECEIVER_NOT_EXPORTED)
            activityReceiver = recv
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 4102, Intent(actAction).setPackage(context.packageName), flags)
            activityPendingIntent = pi
            ActivityRecognition.getClient(context).requestActivityUpdates(60_000L, pi)
        } catch (e: Exception) {
            android.util.Log.w("LifeLog", "ActivityRecognition 등록 실패: $e")
        }
    }

    private fun activityName(t: Int): String = when (t) {
        DetectedActivity.IN_VEHICLE -> "IN_VEHICLE"
        DetectedActivity.ON_BICYCLE -> "ON_BICYCLE"
        DetectedActivity.ON_FOOT -> "ON_FOOT"
        DetectedActivity.WALKING -> "WALKING"
        DetectedActivity.RUNNING -> "RUNNING"
        DetectedActivity.STILL -> "STILL"
        DetectedActivity.TILTING -> "TILTING"
        else -> "UNKNOWN"
    }

    override fun close() {
        returnToBaseRunnable?.let { mainHandler.removeCallbacks(it) }; returnToBaseRunnable = null
        listener?.let { try { lm.removeUpdates(it) } catch (_: Exception) {} }; listener = null
        activityPendingIntent?.let { pi ->
            try { ActivityRecognition.getClient(context).removeActivityUpdates(pi) } catch (_: Exception) {}
        }
        activityPendingIntent = null
        activityReceiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        activityReceiver = null
        emitFn = null
        currentIntervalMin = -1
    }
}

/** 앱 전환 이벤트. read({from, to}) → [{ time, package, type: resumed | paused | stopped | screen_off | screen_on | keyguard_hidden }] */
class UsageSource(private val context: Context) : ReadSource {
    override val id = "usage"
    override fun read(args: JSONObject): String {
        val from = Instant.parse(args.getString("from")).toEpochMilli()
        val to = Instant.parse(args.getString("to")).toEpochMilli()
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val events = usm.queryEvents(from, to)
        val out = JSONArray()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val type = when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> "resumed"; UsageEvents.Event.ACTIVITY_PAUSED -> "paused"; UsageEvents.Event.ACTIVITY_STOPPED -> "stopped"
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> "screen_off"; UsageEvents.Event.SCREEN_INTERACTIVE -> "screen_on"; UsageEvents.Event.KEYGUARD_HIDDEN -> "keyguard_hidden"
                else -> continue
            }
            out.put(JSONObject().put("time", Instant.ofEpochMilli(e.timeStamp).toString()).put("package", e.packageName ?: "").put("type", type))
        }
        return out.toString()
    }
}
