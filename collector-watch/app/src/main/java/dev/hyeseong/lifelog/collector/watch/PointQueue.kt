package dev.hyeseong.lifelog.collector.watch

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * 초경량 오프라인 버퍼 큐(JSONL). SQLite/JDBC 없이 파일 한 줄 = health__point@1 row JSON 하나.
 * 최대 5,000줄 유지(초과 시 오래된 줄부터 정리).
 */
class PointQueue(context: Context) {
    private val file = File(context.filesDir, "health_points.jsonl")
    private val lock = Any()

    fun enqueue(sample: StressSample) {
        val iso = Instant.ofEpochMilli(sample.timestampMs).toString()
        val lines = ArrayList<String>(3)
        lines += makeRowJson(iso, "stress", sample.stressScore, "score")
        sample.rmssdMs?.let { lines += makeRowJson(iso, "hrv_rmssd", it, "ms") }
        sample.heartRateBpm?.let { lines += makeRowJson(iso, "heart_rate", it, "bpm") }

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

    private fun makeRowJson(startIso: String, metric: String, value: Double, unit: String): String {
        val cols = JSONObject()
            .put("metric", metric)
            .put("value", value)
            .put("unit", unit)
        return JSONObject()
            .put("id", UUID.randomUUID().toString())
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
    }
}
