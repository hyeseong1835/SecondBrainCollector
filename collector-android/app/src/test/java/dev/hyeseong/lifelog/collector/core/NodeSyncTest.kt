package dev.hyeseong.lifelog.collector.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun processPendingCommands_allows_only_collector_control_commands() {
        val acks = mutableListOf<AckCall>()
        var restarted = 0
        var updatedApp = ""
        val json = """
            {
              "pendingCommands": [
                { "id": 0, "kind": "sync_now" },
                { "id": 301, "kind": "" },
                { "id": 302, "kind": "sync_now" },
                { "id": 303, "kind": "update_app", "payload": { "app": "collector" } },
                { "id": 304, "kind": "update_app", "payload": { "app": "mobile" } },
                { "id": 305, "kind": "alarm_sync" },
                { "id": 306, "kind": "delivery_push", "payload": { "title": "배달" } },
                { "id": 307, "kind": "unknown_cmd" },
                { "id": 308, "kind": "restart_collector" }
              ]
            }
        """.trimIndent()

        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = json,
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
            onRestart = { restarted++ },
            onUpdateApp = { _, app -> updatedApp = app },
        )

        assertEquals(1, restarted)
        assertEquals("collector", updatedApp)
        assertEquals(listOf(302L, 304L, 305L, 306L, 307L, 308L), acks.map { it.commandId })
        assertTrue(acks[0].ok)   // sync_now
        assertFalse(acks[1].ok)  // update_app(mobile) rejected
        assertFalse(acks[2].ok)  // alarm_sync rejected
        assertFalse(acks[3].ok)  // delivery_push rejected
        assertFalse(acks[4].ok)  // unknown_cmd rejected
        assertTrue(acks[5].ok)   // restart_collector

        // Malformed JSON is ignored without throwing
        NodeSync.processPendingCommands(
            nodeId = "s26u",
            ackJson = "{not-valid-json",
            onAck = { nodeId, id, ok, result -> acks.add(AckCall(nodeId, id, ok, result)) },
        )
        assertEquals(6, acks.size)
    }

    @Test
    fun optPayloadObject_parses_object_and_string_json() {
        val objCmd = JSONObject("""{ "payload": { "app": "collector" } }""")
        assertEquals("collector", NodeSync.optPayloadObject(objCmd)?.optString("app"))

        val strCmd = JSONObject("""{ "payload": "{\"app\":\"collector\"}" }""")
        assertEquals("collector", NodeSync.optPayloadObject(strCmd)?.optString("app"))
    }
}
