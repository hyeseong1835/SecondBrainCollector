package dev.hyeseong.lifelog.collector.sources

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import dev.hyeseong.lifelog.collector.core.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class DeviceCalendar(
    val id: Long,
    val displayName: String,
    val accountName: String,
    val accountType: String,
    val ownerAccount: String,
    val colorHex: String,
    val visible: Boolean,
    val isHoliday: Boolean,
    val isFamily: Boolean,
)

data class ExternalCalendarEvent(
    val calendarId: String,
    val eventKey: String,
    val calendarName: String,
    val accountName: String,
    val accountType: String,
    val colorHex: String,
    val title: String,
    val description: String,
    val location: String,
    val startsAt: String,
    val endsAt: String,
    val allDay: Boolean,
    val isHoliday: Boolean,
    val isFamily: Boolean,
)

data class CalendarSyncResult(
    val calendarCount: Int,
    val eventCount: Int,
    val rangeStart: String,
    val rangeEnd: String,
)

/**
 * 안드로이드 기기 캘린더(삼성 공유 가족 캘린더·대한민국 공휴일 등)를 CalendarContract로 읽어
 * SecondBrainApi `POST /api/calendar/external/sync` (`ExternalCalendarSyncInput`) 스키마로 동기화한다.
 * - ContentObserver로 캘린더 변경 감지(5초 디바운스)
 * - 서비스 시작 시 1회 + 30분 주기 동기화
 */
class CalendarSyncSource(
    private val context: Context,
    private val cfg: Config,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) {
    private val syncMutex = Mutex()
    private var observer: ContentObserver? = null
    private var debounceJob: Job? = null
    private var periodicJob: Job? = null
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        registerObserver()
        periodicJob = scope.launch(Dispatchers.IO) {
            delay(3_000L)
            while (started) {
                runSyncSafely("주기/시작")
                delay(PERIODIC_INTERVAL_MS)
            }
        }
    }

    fun triggerNow(reason: String = "수동") {
        if (!started) return
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            runSyncSafely(reason)
        }
    }

    fun stop() {
        started = false
        debounceJob?.cancel()
        debounceJob = null
        periodicJob?.cancel()
        periodicJob = null
        observer?.let { obs ->
            runCatching { context.contentResolver.unregisterContentObserver(obs) }
        }
        observer = null
    }

    private fun registerObserver() {
        if (!hasPermission(context)) return
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (!started || !cfg.calendarSyncEnabled || !hasPermission(context)) return
                debounceJob?.cancel()
                debounceJob = scope.launch(Dispatchers.IO) {
                    delay(DEBOUNCE_MS)
                    runSyncSafely("변경 감지")
                }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, obs)
            observer = obs
        }.onFailure { e ->
            log("캘린더 ContentObserver 등록 실패: ${e.message}")
        }
    }

    private suspend fun runSyncSafely(reason: String) {
        if (!cfg.usesApi || !cfg.calendarSyncEnabled) return
        if (!hasPermission(context)) return
        if (observer == null && started) registerObserver()
        syncMutex.withLock {
            try {
                val res = syncOnce(context, cfg)
                log("캘린더 동기화 완료($reason): 캘린더 ${res.calendarCount}개, 일정 ${res.eventCount}건 (${res.rangeStart}~${res.rangeEnd})")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("캘린더 동기화 실패($reason): ${e.message}")
            }
        }
    }

    companion object {
        const val LOOKBACK_DAYS = 7L
        const val LOOKAHEAD_DAYS = 90L
        private const val DEBOUNCE_MS = 5_000L
        private const val PERIODIC_INTERVAL_MS = 30 * 60_000L
        internal val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val HOLIDAY_RE = Regex("공휴일|휴일|국경일|holiday", RegexOption.IGNORE_CASE)
        private val FAMILY_RE = Regex("공유|가족|패밀리|shared|family", RegexOption.IGNORE_CASE)
        private val SAMSUNG_SHARED_RE = Regex("공유|가족|패밀리|shared|family|group", RegexOption.IGNORE_CASE)

        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

        internal fun detectHoliday(displayName: String, accountName: String): Boolean =
            HOLIDAY_RE.containsMatchIn(displayName) || HOLIDAY_RE.containsMatchIn(accountName)

        internal fun detectFamily(
            displayName: String,
            accountName: String,
            accountType: String,
            ownerAccount: String = "",
        ): Boolean {
            if (FAMILY_RE.containsMatchIn(displayName) || FAMILY_RE.containsMatchIn(accountName) || FAMILY_RE.containsMatchIn(ownerAccount)) {
                return true
            }
            if (accountType.equals("com.osp.app.signin", ignoreCase = true) &&
                (SAMSUNG_SHARED_RE.containsMatchIn(displayName) || SAMSUNG_SHARED_RE.containsMatchIn(ownerAccount))
            ) {
                return true
            }
            return false
        }

        internal fun formatColorHex(colorInt: Int, isHoliday: Boolean = false, isFamily: Boolean = false): String {
            val rgb = colorInt and 0xFFFFFF
            if (colorInt == 0 || rgb == 0) {
                return when {
                    isHoliday -> "#E05A6D"
                    isFamily -> "#10B981"
                    else -> "#6B8BD6"
                }
            }
            return String.format("#%06X", rgb)
        }

        /**
         * Android CalendarContract.Instances의 (beginMs, endMs, allDay) → SecondBrainApi `ExternalCalendarEventInput` ISO UTC instants.
         * - 종일 일정(allDay=true): CalendarProvider가 UTC 00:00으로 저장하므로 UTC 기준 날짜를 뽑은 뒤
         *   KST 00:00 ~ (endDate+1일) KST 00:00(exclusive)로 정규화해 서버 MapExternal이 KST 자정 기준 정확한 날짜로 복원하도록 한다.
         * - 시간 지정 일정(allDay=false): 실제 epoch Instant를 ISO-8601 UTC 문자열로 보낸다.
         */
        internal fun resolveEventInstants(
            beginMs: Long,
            endMs: Long,
            allDay: Boolean,
            zone: ZoneId = KST,
        ): Pair<String, String> {
            if (allDay) {
                val startDate = Instant.ofEpochMilli(beginMs).atZone(ZoneOffset.UTC).toLocalDate()
                val safeEndMs = if (endMs > beginMs) endMs - 1L else beginMs
                val endDate = maxOf(startDate, Instant.ofEpochMilli(safeEndMs).atZone(ZoneOffset.UTC).toLocalDate())
                val sUtc = startDate.atStartOfDay(zone).toInstant()
                val eUtc = endDate.plusDays(1).atStartOfDay(zone).toInstant()
                return sUtc.toString() to eUtc.toString()
            }
            val s = Instant.ofEpochMilli(beginMs)
            val e = Instant.ofEpochMilli(if (endMs >= beginMs) endMs else beginMs)
            return s.toString() to e.toString()
        }

        fun listCalendars(context: Context): List<DeviceCalendar> {
            if (!hasPermission(context)) return emptyList()
            val proj = arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.ACCOUNT_TYPE,
                CalendarContract.Calendars.OWNER_ACCOUNT,
                CalendarContract.Calendars.CALENDAR_COLOR,
                CalendarContract.Calendars.VISIBLE,
            )
            val out = mutableListOf<DeviceCalendar>()
            context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, proj, null, null, null)?.use { c ->
                val iId = c.getColumnIndex(CalendarContract.Calendars._ID)
                val iName = c.getColumnIndex(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
                val iAcc = c.getColumnIndex(CalendarContract.Calendars.ACCOUNT_NAME)
                val iType = c.getColumnIndex(CalendarContract.Calendars.ACCOUNT_TYPE)
                val iOwner = c.getColumnIndex(CalendarContract.Calendars.OWNER_ACCOUNT)
                val iColor = c.getColumnIndex(CalendarContract.Calendars.CALENDAR_COLOR)
                val iVis = c.getColumnIndex(CalendarContract.Calendars.VISIBLE)
                while (c.moveToNext()) {
                    val id = if (iId >= 0) c.getLong(iId) else continue
                    val name = (if (iName >= 0) c.getString(iName) else null).orEmpty().ifBlank { "캘린더 #$id" }
                    val acc = (if (iAcc >= 0) c.getString(iAcc) else null).orEmpty()
                    val type = (if (iType >= 0) c.getString(iType) else null).orEmpty()
                    val owner = (if (iOwner >= 0) c.getString(iOwner) else null).orEmpty()
                    val colorInt = if (iColor >= 0) c.getInt(iColor) else 0
                    val visible = if (iVis >= 0) c.getInt(iVis) != 0 else true
                    val holiday = detectHoliday(name, acc)
                    val family = detectFamily(name, acc, type, owner)
                    out.add(
                        DeviceCalendar(
                            id = id,
                            displayName = name,
                            accountName = acc,
                            accountType = type,
                            ownerAccount = owner,
                            colorHex = formatColorHex(colorInt, holiday, family),
                            visible = visible,
                            isHoliday = holiday,
                            isFamily = family,
                        )
                    )
                }
            }
            return out.sortedWith(
                compareByDescending<DeviceCalendar> { it.isFamily }
                    .thenByDescending { it.isHoliday }
                    .thenByDescending { it.visible }
                    .thenBy { it.displayName }
            )
        }

        fun queryInstances(
            context: Context,
            selectedCalendars: Map<Long, DeviceCalendar>,
            now: Instant = Instant.now(),
        ): Triple<Instant, Instant, List<ExternalCalendarEvent>> {
            val today = now.atZone(KST).toLocalDate()
            val rangeStart = today.minusDays(LOOKBACK_DAYS)
            val rangeEnd = today.plusDays(LOOKAHEAD_DAYS)
            val windowStart = rangeStart.atStartOfDay(KST).toInstant()
            val windowEnd = rangeEnd.plusDays(1).atStartOfDay(KST).toInstant()
            if (!hasPermission(context) || selectedCalendars.isEmpty()) {
                return Triple(windowStart, windowEnd, emptyList())
            }
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(builder, windowStart.toEpochMilli())
            ContentUris.appendId(builder, windowEnd.toEpochMilli())
            val proj = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.DISPLAY_COLOR,
            )
            val events = mutableListOf<ExternalCalendarEvent>()
            val seen = HashSet<String>()
            context.contentResolver.query(builder.build(), proj, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                val iEventId = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                val iCalId = c.getColumnIndex(CalendarContract.Instances.CALENDAR_ID)
                val iTitle = c.getColumnIndex(CalendarContract.Instances.TITLE)
                val iDesc = c.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
                val iLoc = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                val iBegin = c.getColumnIndex(CalendarContract.Instances.BEGIN)
                val iEnd = c.getColumnIndex(CalendarContract.Instances.END)
                val iAllDay = c.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val iColor = c.getColumnIndex(CalendarContract.Instances.DISPLAY_COLOR)
                while (c.moveToNext()) {
                    val calId = if (iCalId >= 0) c.getLong(iCalId) else continue
                    val cal = selectedCalendars[calId] ?: continue
                    val eventId = if (iEventId >= 0) c.getLong(iEventId) else 0L
                    val title = (if (iTitle >= 0) c.getString(iTitle) else null).orEmpty().trim()
                    if (title.isEmpty()) continue
                    val begin = if (iBegin >= 0) c.getLong(iBegin) else continue
                    val end = if (iEnd >= 0) c.getLong(iEnd) else begin
                    val allDay = if (iAllDay >= 0) c.getInt(iAllDay) != 0 else false
                    val desc = (if (iDesc >= 0) c.getString(iDesc) else null).orEmpty().trim()
                    val loc = (if (iLoc >= 0) c.getString(iLoc) else null).orEmpty().trim()
                    val dispColor = if (iColor >= 0) c.getInt(iColor) else 0
                    val colorHex = if (dispColor != 0) formatColorHex(dispColor, cal.isHoliday, cal.isFamily) else cal.colorHex
                    val (startsAt, endsAt) = resolveEventInstants(begin, end, allDay)
                    val eventKey = "$eventId:$begin"
                    val dedupKey = "$calId:$eventKey"
                    if (!seen.add(dedupKey)) continue
                    events.add(
                        ExternalCalendarEvent(
                            calendarId = calId.toString(),
                            eventKey = eventKey,
                            calendarName = cal.displayName,
                            accountName = cal.accountName,
                            accountType = cal.accountType,
                            colorHex = colorHex,
                            title = title,
                            description = desc,
                            location = loc,
                            startsAt = startsAt,
                            endsAt = endsAt,
                            allDay = allDay,
                            isHoliday = cal.isHoliday,
                            isFamily = cal.isFamily,
                        )
                    )
                }
            }
            return Triple(windowStart, windowEnd, events)
        }

        internal fun buildSyncPayload(
            sourceDevice: String,
            windowStart: Instant,
            windowEnd: Instant,
            syncedCalendarIds: List<String>,
            events: List<ExternalCalendarEvent>,
        ): JSONObject {
            val evArr = JSONArray()
            for (ev in events) {
                evArr.put(
                    JSONObject()
                        .put("calendarId", ev.calendarId)
                        .put("eventKey", ev.eventKey)
                        .put("calendarName", ev.calendarName)
                        .put("accountName", ev.accountName)
                        .put("accountType", ev.accountType)
                        .put("colorHex", ev.colorHex)
                        .put("title", ev.title)
                        .put("description", ev.description)
                        .put("location", ev.location)
                        .put("startsAt", ev.startsAt)
                        .put("endsAt", ev.endsAt)
                        .put("allDay", ev.allDay)
                        .put("isHoliday", ev.isHoliday)
                        .put("isFamily", ev.isFamily)
                )
            }
            return JSONObject()
                .put("sourceDevice", sourceDevice.ifBlank { "phone" })
                .put("windowStart", windowStart.toString())
                .put("windowEnd", windowEnd.toString())
                .put("syncedCalendarIds", JSONArray(syncedCalendarIds))
                .put("events", evArr)
        }

        internal fun filterManagedCalendars(
            calendars: List<DeviceCalendar>,
            managedGoogleIds: Set<String>,
        ): List<DeviceCalendar> =
            if (managedGoogleIds.isEmpty()) calendars
            else calendars.filterNot { it.id.toString() in managedGoogleIds }

        private fun fetchManagedGoogleCalendarIds(cfg: Config): Set<String> {
            return runCatching {
                val base = cfg.apiUrl.trimEnd('/')
                val conn = (URL("$base/api/calendar/external/managed").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
                }
                try {
                    if (conn.responseCode !in 200..299) return emptySet()
                    val text = conn.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    val root = JSONObject(text)
                    if (!root.optBoolean("oauthConfigured", false)) return emptySet()
                    val arr = root.optJSONArray("calendarIds") ?: return emptySet()
                    buildSet {
                        for (i in 0 until arr.length()) {
                            val id = arr.optString(i).trim()
                            if (id.isNotEmpty()) add(id)
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(emptySet())
        }

        suspend fun syncOnce(context: Context, cfg: Config): CalendarSyncResult = withContext(Dispatchers.IO) {
            if (!cfg.usesApi) throw IllegalStateException("API 모드가 설정되지 않았습니다")
            if (!hasPermission(context)) throw IllegalStateException("캘린더 읽기 권한이 없습니다")

            val allCals = listCalendars(context)
            val managedIds = fetchManagedGoogleCalendarIds(cfg)
            val selected = filterManagedCalendars(
                allCals.filter { cfg.isCalendarSelected(it.id, it.visible) },
                managedIds,
            )
            val selectedMap = selected.associateBy { it.id }
            val (windowStart, windowEnd, events) = queryInstances(context, selectedMap)
            val payload = buildSyncPayload(
                sourceDevice = cfg.device,
                windowStart = windowStart,
                windowEnd = windowEnd,
                syncedCalendarIds = selected.map { it.id.toString() },
                events = events,
            )

            val base = cfg.apiUrl.trimEnd('/')
            val conn = (URL("$base/api/calendar/external/sync").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val resp = (if (code < 400) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(resp).optString("detail") }.getOrNull()?.ifBlank { null }
                    throw IllegalStateException("HTTP $code${if (detail != null) ": $detail" else ""}")
                }
            } finally {
                conn.disconnect()
            }

            val nowLabel = Instant.now().atZone(KST).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            cfg.calendarLastSyncAt = nowLabel
            cfg.calendarLastSyncSummary = "캘린더 ${selected.size}개 · 일정 ${events.size}건"
            val rStart = windowStart.atZone(KST).toLocalDate().toString()
            val rEnd = windowEnd.atZone(KST).toLocalDate().minusDays(1).toString()
            CalendarSyncResult(selected.size, events.size, rStart, rEnd)
        }
    }
}
