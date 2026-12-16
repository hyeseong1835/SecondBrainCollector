package dev.hyeseong.lifelog.collector.activity

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityStateClientTest {
    @Test
    fun parseResolvedState_and_formatShortChip_work() {
        val json = """
            {
              "logId": 42,
              "stateId": "bedtime",
              "name": "수면 준비",
              "icon": "🌃",
              "accent": "warning",
              "title": "잠자기 준비 중",
              "subtitle": "23:30 목표",
              "showProgress": true,
              "progressPct": 50.0,
              "remainingMinutes": 15,
              "overdue": false,
              "guardMode": "bedtime_guard",
              "delayCount": 1,
              "delayedMinutes": 15,
              "buttons": [
                { "id": "start_sleep", "label": "잠들기 시작", "style": "primary", "requireUnlock": false },
                { "id": "delay_15", "label": "15분 미루기", "style": "secondary", "requireUnlock": false }
              ],
              "undoableUntil": "2099-01-01T00:00:00+09:00"
            }
        """.trimIndent()

        val state = ActivityStateClient.parseResolvedState(json)
        assertEquals("bedtime", state.stateId)
        assertEquals(2, state.buttons.size)
        assertEquals("15분", ActivityStateClient.formatShortChip(state))
        assertTrue(ActivityStateClient.isUndoable(state.undoableUntil, 0L))

        val overdueState = state.copy(overdue = true, remainingMinutes = -12)
        assertEquals("+12분", ActivityStateClient.formatShortChip(overdueState))
        assertFalse(ActivityStateClient.isUndoable("2020-01-01T00:00:00Z", 1_700_000_000_000L))
    }

    @Test
    fun parseActionResponse_readsOpenHubAndThread() {
        val json = """
            {
              "state": {
                "logId": 7,
                "stateId": "free",
                "name": "자유",
                "icon": "🌿",
                "accent": "primary",
                "title": "자유 활동",
                "subtitle": "",
                "showProgress": false,
                "guardMode": "normal",
                "delayCount": 0,
                "delayedMinutes": 0,
                "buttons": []
              },
              "openHub": "resume",
              "openThreadId": 19,
              "undoable": true
            }
        """.trimIndent()

        val res = ActivityStateClient.parseActionResponse(json)
        assertEquals("free", res.state.stateId)
        assertEquals("resume", res.openHub)
        assertEquals(19L, res.openThreadId)
        assertTrue(res.undoable)
    }

    @Test
    fun toJson_roundTrips_and_dismissBackoff_throttles() {
        val orig = ActivityStateClient.parseResolvedState("""
            {
              "logId": 10,
              "stateId": "focus",
              "name": "집중 작업",
              "icon": "🎯",
              "accent": "primary",
              "title": "코딩",
              "subtitle": "다음: 09:00",
              "showProgress": true,
              "progressPct": 25.0,
              "remainingMinutes": 60,
              "overdue": false,
              "guardMode": "strict",
              "delayCount": 0,
              "delayedMinutes": 0,
              "buttons": [
                { "id": "finish_focus", "label": "완료", "style": "primary", "requireUnlock": false }
              ],
              "undoableUntil": null,
              "startedAt": "2026-12-16T08:00:00+09:00",
              "plannedEndAt": "2026-12-16T09:30:00+09:00"
            }
        """.trimIndent())

        val parsed = ActivityStateClient.parseResolvedState(ActivityStateClient.toJson(orig))
        assertEquals(orig.stateId, parsed.stateId)
        assertEquals(orig.title, parsed.title)
        assertEquals(orig.buttons.size, parsed.buttons.size)
        assertEquals("2026-12-16T09:30:00+09:00", parsed.plannedEndAt)
        assertTrue((ActivityStateClient.parseInstantMs(parsed.plannedEndAt) ?: 0L) > 0L)
        assertTrue(ActivityStateClient.isDirectOpenAction("wake_up"))
        assertTrue(ActivityStateClient.isDirectOpenAction("adjust_plan"))
        assertTrue(ActivityStateClient.isDirectOpenAction("open_resume"))
        assertFalse(ActivityStateClient.isDirectOpenAction("delay_bedtime"))

        DismissBackoff.reset()
        assertEquals(1_200L, DismissBackoff.nextDelayMs(10_000L))
        assertEquals(1_200L, DismissBackoff.nextDelayMs(12_000L))
        assertEquals(10_000L, DismissBackoff.nextDelayMs(15_000L))
        assertEquals(1_200L, DismissBackoff.nextDelayMs(60_000L))
    }

    @Test
    fun focusNudgeChannelRouting_routesStage1SoftToQuietWatchHapticChannel() {
        assertTrue(ActivityStateNotifier.isFocusNudgeMessage(mapOf("kind" to "focus_drift_stage1")))
        assertEquals(
            ActivityStateNotifier.CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("kind" to "focus_drift_stage1")),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("kind" to "focus_drift_soft")),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("kind" to "focus_drift", "stage" to "1")),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("kind" to "focus_nudge", "soft" to "true")),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_FOCUS_GUARD_WATCH_HAPTIC,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("channel" to "focus_guard_watch_haptic")),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_ALERT,
            ActivityStateNotifier.selectFocusNudgeChannel(mapOf("kind" to "focus_drift_warn", "stage" to "2")),
        )
        assertFalse(ActivityStateNotifier.isFocusNudgeMessage(mapOf("kind" to "activity_state_changed")))
        assertEquals(2, ActivityStateNotifier.WATCH_HAPTIC_VIBRATION_PATTERN.size)
        assertEquals(0L, ActivityStateNotifier.WATCH_HAPTIC_VIBRATION_PATTERN[0])
        assertEquals(120L, ActivityStateNotifier.WATCH_HAPTIC_VIBRATION_PATTERN[1])
    }

    @Test
    fun shareBoardSignal_parsesPayload_and_buildsReplyJson() {
        assertNull(ActivityStateClient.parseShareBoardSignal(mapOf("kind" to "activity_state_changed", "signalId" to "1")))
        assertNull(ActivityStateClient.parseShareBoardSignal(mapOf("kind" to "share_board_signal", "signalId" to "abc")))

        val parsed = ActivityStateClient.parseShareBoardSignal(
            data = mapOf(
                "kind" to "share_board_signal",
                "signalId" to "123",
                "boardSlug" to "mom",
                "boardName" to "엄마 보드",
                "buttonKey" to "eat_meal",
                "focusGuardAction" to "meal_pause",
                "title" to "엄마: 밥먹어!",
                "body" to "밥 먹으러 나와!",
            )
        )
        assertNotNull(parsed)
        assertEquals(123L, parsed!!.signalId)
        assertEquals("mom", parsed.boardSlug)
        assertEquals("meal_pause", parsed.focusGuardAction)
        assertEquals("엄마: 밥먹어!", parsed.title)
        assertEquals("밥 먹으러 나와!", parsed.body)

        val mealActions = ActivityStateClient.buildShareBoardReplyActions("meal_pause")
        assertEquals(3, mealActions.size)
        assertEquals("🍽️ 식사 중지·지금 감", mealActions[0].label)
        assertTrue(mealActions[0].pauseFocusGuard)
        assertEquals("⏰ 5분만요!", mealActions[1].label)
        assertFalse(mealActions[1].pauseFocusGuard)
        assertEquals("💬 잠깐만요", mealActions[2].label)
        assertFalse(mealActions[2].pauseFocusGuard)

        val defaultActions = ActivityStateClient.buildShareBoardReplyActions("")
        assertEquals(3, defaultActions.size)
        assertEquals("✅ 지금 확인·감", defaultActions[0].label)
        assertFalse(defaultActions[0].pauseFocusGuard)

        val replyJson = JSONObject(ActivityStateClient.buildShareBoardReplyJson(mealActions[0].replyText, mealActions[0].pauseFocusGuard))
        assertEquals("지금 나가요! (식사 일시정지)", replyJson.getString("replyText"))
        assertTrue(replyJson.getBoolean("pauseFocusGuard"))
    }
}
