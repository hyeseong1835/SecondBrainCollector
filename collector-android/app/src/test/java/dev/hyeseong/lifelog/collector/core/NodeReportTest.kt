package dev.hyeseong.lifelog.collector.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

class NodeReportTest {
    @Before fun reset() = NodeReportState.resetForTest()

    private fun input(block: (NodeReport.MobileInput) -> NodeReport.MobileInput = { it }) =
        block(NodeReport.MobileInput(appVersion = "0.6.0", healthGranted = 14, healthTotal = 14, batteryPct = 80.0))

    @Test fun healthy_is_ok() {
        val r = NodeReport.buildMobile(input())
        assertEquals("ok", r.tone)
        assertEquals("ok", r.state)
        assertEquals(1800, r.staleAfterSec)
    }

    @Test fun missing_permission_is_warn_and_named() {
        val r = NodeReport.buildMobile(input { it.copy(healthGranted = 3, notificationOk = false, batteryOptimizationIgnored = false) })
        assertEquals("warn", r.tone)
        assertTrue(r.summary!!.contains("Health Connect") && r.summary!!.contains("알림") && r.summary!!.contains("배터리 최적화"))
    }

    @Test fun no_health_connect_is_not_a_missing_permission() {
        val r = NodeReport.buildMobile(input { it.copy(healthGranted = null) })
        assertEquals("ok", r.tone)
    }

    @Test fun failures_warn_then_err_at_three() {
        assertEquals("warn", NodeReport.buildMobile(input { it.copy(uploadFailures = 2, uploadError = "timeout") }).tone)
        val r = NodeReport.buildMobile(input { it.copy(uploadFailures = 3, uploadError = "timeout") })
        assertEquals("err", r.tone)
        assertEquals(3, r.consecutiveFailures)
        assertEquals("timeout", r.error)
    }

    @Test fun err_beats_missing_permission() {
        val r = NodeReport.buildMobile(input { it.copy(uploadFailures = 5, healthGranted = 0) })
        assertEquals("err", r.tone)
    }

    @Test fun stopped_collector_is_warn() {
        assertEquals("warn", NodeReport.buildMobile(input { it.copy(collectorRunning = false) }).tone)
    }

    @Test fun json_has_contract_fields_and_caps_log() {
        val log = (1..30).map { NodeReport.LogLine("2026-12-18T00:00:00Z", "info", "m$it") }
        val j = NodeReport.buildMobile(input { it.copy(log = log, lastHealthSyncAt = "2026-12-18T01:00:00Z", lastHealthRows = 120) }).toJson()
        assertEquals(20, j.getJSONArray("log").length())
        assertEquals("m30", j.getJSONArray("log").getJSONObject(19).getString("msg"))
        assertEquals(1800, j.getInt("staleAfterSec"))
        assertTrue(j.getJSONObject("detail").getString("마지막 건강 동기화").contains("120행"))
        assertTrue(j.has("actions") && j.has("state") && j.has("label"))
        assertTrue(j.getString("tone") in NodeReport.TONES)
    }

    @Test fun unknown_tone_becomes_idle() {
        assertEquals("idle", NodeReport.Report("x", "x", "purple").toJson().getString("tone"))
    }

    @Test fun attach_keeps_existing_reports() {
        val meta = JSONObject().put("collector", JSONObject()).put("reports", JSONObject().put("collector", JSONObject().put("state", "a")))
        NodeReport.attach(meta, "mobile", NodeReport.buildMobile(input()))
        val rep = meta.getJSONObject("reports")
        assertTrue(rep.has("collector") && rep.has("mobile"))
        assertTrue(meta.has("collector"))
    }

    @Test fun state_tracks_upload_failures_and_health_rows() {
        NodeReportState.uploadFailed("e1", Instant.parse("2026-12-18T00:00:00Z"))
        NodeReportState.uploadFailed("e2")
        assertEquals(2, NodeReportState.uploadFailures)
        NodeReportState.uploadOk(mapOf("health/point" to 40, "health/span" to 2, "usage/event" to 9), Instant.parse("2026-12-18T02:00:00Z"))
        assertEquals(0, NodeReportState.uploadFailures)
        assertEquals(42, NodeReportState.lastHealthRows)
        assertEquals("2026-12-18T02:00:00Z", NodeReportState.lastHealthSyncAt)
        NodeReportState.uploadOk(mapOf("usage/event" to 3))
        assertEquals(42, NodeReportState.lastHealthRows) // 건강 행이 없으면 마지막 동기화를 지우지 않는다
    }

    @Test fun log_ring_keeps_last_20() {
        repeat(25) { NodeReportState.addLog("l$it") }
        val l = NodeReportState.recentLog()
        assertEquals(20, l.size)
        assertEquals("l5", l.first().msg)
        assertFalse(l.any { it.msg == "l4" })
    }

    @Test fun attachVersion_adds_collector_entry_and_preserves_existing() {
        val meta = JSONObject().put("collector", JSONObject().put("appVersion", "0.7.0"))
        NodeReport.attachVersion(meta, "collector", "0.7.0", 9)
        NodeReport.attachVersion(meta, "desktop", "0.8.0", commit = "abc1234")
        val versions = meta.getJSONObject("versions")
        assertEquals("0.7.0", versions.getJSONObject("collector").getString("versionName"))
        assertEquals(9, versions.getJSONObject("collector").getInt("versionCode"))
        assertEquals("abc1234", versions.getJSONObject("desktop").getString("commit"))
        assertTrue(meta.has("collector"))
    }
}
