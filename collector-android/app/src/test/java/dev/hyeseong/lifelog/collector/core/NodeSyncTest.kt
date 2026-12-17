package dev.hyeseong.lifelog.collector.core

import dev.hyeseong.lifelog.collector.activity.ActivityStateNotifier
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeSyncTest {
    private data class AckCall(
        val nodeId: String,
        val commandId: Long,
        val ok: Boolean,
        val result: String,
    )

    @Test
    fun constants_match_secondbrain_mobile_contract() {
        assertEquals("dev.hyeseong.secondbrain", ActivityStateNotifier.MOBILE_PACKAGE)
        assertEquals("dev.hyeseong.secondbrain.ACTION_ALARM_SYNC", NodeSync.ACTION_ALARM_SYNC)
        assertEquals("dev.hyeseong.secondbrain.widget.OpenPageActivity", ActivityStateNotifier.OPEN_PAGE_ACTIVITY)
    }

    @Test
    fun processPendingCommands_handles_alarm_sync_and_acks_ok() {
        val acks = mutableListOf<AckCall>()
        var alarmSyncCalls = 0
        val json = """
            {
              "ok": true,
              "pendingCommands": [
                { "id": 101, "kind": "alarm_sync", "payload": {} }
              ]
            }
        """.trimIndent()

        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = json,
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
            onAlarmSync = {
                alarmSyncCalls++
                true
            },
        )

        assertEquals(1, alarmSyncCalls)
        assertEquals(1, acks.size)
        assertEquals("s26u", acks[0].nodeId)
        assertEquals(101L, acks[0].commandId)
        assertTrue(acks[0].ok)
    }

    @Test
    fun processPendingCommands_acks_false_when_alarm_sync_throws_or_fails() {
        val acks = mutableListOf<AckCall>()
        val json = """
            {
              "pendingCommands": [
                { "id": 102, "kind": "alarm_sync" }
              ]
            }
        """.trimIndent()

        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = json,
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
            onAlarmSync = { throw SecurityException("blocked") },
        )

        assertEquals(1, acks.size)
        assertEquals(102L, acks[0].commandId)
        assertFalse(acks[0].ok)
    }

    @Test
    fun processPendingCommands_handles_delivery_push_payload_object_and_string() {
        val acks = mutableListOf<AckCall>()
        val received = mutableListOf<Pair<Long, JSONObject?>>()
        val json = """
            {
              "pendingCommands": [
                {
                  "id": 201,
                  "kind": "delivery_push",
                  "payload": {
                    "title": "하루 리뷰",
                    "body": "오늘 리포트가 준비됐습니다",
                    "deepLink": "/review-report",
                    "vibrate": true,
                    "kind": "review_report"
                  }
                },
                {
                  "id": 202,
                  "kind": "delivery_push",
                  "payload": "{\"title\":\"조용한 브리핑\",\"deepLink\":\"/notes\",\"vibrate\":false,\"kind\":\"briefing\"}"
                }
              ]
            }
        """.trimIndent()

        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = json,
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
            onDeliveryPush = { cmdId, payload ->
                received.add(cmdId to payload)
                NodeSync.DeliveryPushResult(ok = true, result = "표시 완료")
            },
        )

        assertEquals(2, received.size)
        assertEquals(201L, received[0].first)
        assertNotNull(received[0].second)
        assertEquals("/review-report", received[0].second!!.getString("deepLink"))

        assertEquals(202L, received[1].first)
        assertNotNull(received[1].second)
        assertEquals("조용한 브리핑", received[1].second!!.getString("title"))
        assertFalse(received[1].second!!.getBoolean("vibrate"))

        assertEquals(2, acks.size)
        assertTrue(acks[0].ok)
        assertTrue(acks[1].ok)
    }

    @Test
    fun processPendingCommands_handles_mixed_commands_and_malformed_entries_safely() {
        val acks = mutableListOf<AckCall>()
        var restarted = 0
        var updatedApp = ""
        val json = """
            {
              "pendingCommands": [
                { "id": 0, "kind": "alarm_sync" },
                { "id": 301, "kind": "" },
                { "id": 302, "kind": "sync_now" },
                { "id": 303, "kind": "update_app", "payload": { "app": "mobile" } },
                { "id": 304, "kind": "delivery_push", "payload": { "title": "권한 없음 테스트" } },
                { "id": 305, "kind": "unknown_cmd" },
                { "id": 306, "kind": "restart_collector" }
              ]
            }
        """.trimIndent()

        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = json,
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
            onRestart = { restarted++ },
            onUpdateApp = { _, app -> updatedApp = app },
            onDeliveryPush = { _, _ -> NodeSync.DeliveryPushResult(ok = false, result = "알림 권한 없음") },
        )

        assertEquals(1, restarted)
        assertEquals("mobile", updatedApp)
        assertEquals(listOf(302L, 304L, 305L, 306L), acks.map { it.commandId })
        assertTrue(acks[0].ok)
        assertFalse(acks[1].ok)
        assertFalse(acks[2].ok)
        assertTrue(acks[3].ok)

        // Malformed JSON is ignored without throwing
        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = "{not-valid-json",
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
        )
        assertEquals(4, acks.size)
    }
}
