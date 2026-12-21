package dev.hyeseong.lifelog.collector.watch

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 초경량 오프라인 버퍼 큐(JSONL). SQLite/JDBC 없이 파일 한 줄 = health__point@1 row JSON 하나.
 * 최대 5,000줄 유지(초과 시 오래된 줄부터 정리).
 */
class PointQueue(context: Context, private val device: String = "watch5") {
    private val file = File(context.filesDir, "health_points.jsonl")
    private val lock = Any()

    fun enqueue(sample: StressSample) {
        val instant = Instant.ofEpochMilli(sample.timestampMs)
        val iso = instant.toString()
        val lines = ArrayList<String>(3)
        lines += makeRowJson(instant, iso, "stress", sample.stressScore, "score")
        sample.rmssdMs?.let { lines += makeRowJson(instant, iso, "hrv_rmssd", it, "ms") }
        sample.heartRateBpm?.let { lines += makeRowJson(instant, iso, "heart_rate", it, "bpm") }

        synchronized(lock) {
            val existing = if (file.exists()) file.readLines(Charsets.UTF_8).filter { it.isNotBlank() } else emptyList()
            val merged = existing + lines
            val trimmed = if (merged.size > MAX_LINES) merged.takeLast(MAX_LINES) else merged
            writeAtomic(trimmed)
        }
    }

    fun peekBatch(limit: Int = 200): List<String> = synchronized(lock) {
        if (!file.exists()) return emptyList()
        file.readLines(Charsets.UTF_8).asSequence().filter { it.isNotBlank() }.take(limit).toList()
    }

    fun dropFirst(count: Int) {
        if (count <= 0) return
        synchronized(lock) {
            if (!file.exists()) return
            val all = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            if (count >= all.size) {
                file.delete()
            } else {
                writeAtomic(all.drop(count))
            }
        }
    }

    fun count(): Int = synchronized(lock) {
        if (!file.exists()) 0 else file.readLines(Charsets.UTF_8).count { it.isNotBlank() }
    }

    private fun makeRowJson(start: Instant, startIso: String, metric: String, value: Double, unit: String): String {
        val cols = JSONObject()
            .put("metric", metric)
            .put("value", value)
            .put("unit", unit)
        return JSONObject()
            .put("id", healthPointId(device, start, metric).toString())
            .put("start", startIso)
            .put("end", JSONObject.NULL)
            .put("cols", cols)
            .toString()
    }

    private fun writeAtomic(lines: List<String>) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n", Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        private const val MAX_LINES = 5000
        val NS: UUID = UUID.fromString("7d1b3c2e-5a4f-4e8b-9c6d-2f1e0a9b8c7d")
        private const val SEP = "\u001f"
        private val ISO_BASE: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC)

        fun pyIso(t: Instant): String {
            val micro = t.nano / 1000
            val s = ISO_BASE.format(t)
            return if (micro == 0) "$s+00:00" else "$s.${micro.toString().padStart(6, '0')}+00:00"
        }

        fun healthPointId(device: String, instant: Instant, metric: String): UUID {
            val escaped = metric.replace("\\", "\\\\").replace("\"", "\\\"")
            val name = "health${SEP}${device}${SEP}point${SEP}${pyIso(instant)}${SEP}[\"$escaped\"]"
            return uuid5(NS, name)
        }

        fun uuid5(ns: UUID, name: String): UUID {
            val md = MessageDigest.getInstance("SHA-1")
            md.update(toBytes(ns))
            md.update(name.toByteArray(Charsets.UTF_8))
            val h = md.digest()
            h[6] = ((h[6].toInt() and 0x0F) or 0x50).toByte()
            h[8] = ((h[8].toInt() and 0x3F) or 0x80).toByte()
            var msb = 0L
            var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (h[i].toLong() and 0xff)
            for (i in 8 until 16) lsb = (lsb shl 8) or (h[i].toLong() and 0xff)
            return UUID(msb, lsb)
        }

        private fun toBytes(u: UUID): ByteArray {
            val b = ByteArray(16)
            var msb = u.mostSignificantBits
            var lsb = u.leastSignificantBits
            for (i in 7 downTo 0) { b[i] = (msb and 0xff).toByte(); msb = msb ushr 8 }
            for (i in 15 downTo 8) { b[i] = (lsb and 0xff).toByte(); lsb = lsb ushr 8 }
            return b
        }
    }
}
