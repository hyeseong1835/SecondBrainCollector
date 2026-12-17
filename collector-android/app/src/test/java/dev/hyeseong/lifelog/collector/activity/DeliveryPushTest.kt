package dev.hyeseong.lifelog.collector.activity

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryPushTest {
    @Test
    fun parseDeepLinkPage_extracts_page_from_paths_queries_and_uris() {
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("/review-report"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("review-report"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("/review-report/"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("  /review-report  "))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("/review-report?date=2026-12-17&tab=today"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("/review-report#section"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("secondbrain://review-report"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("secondbrain:///review-report"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("secondbrain://open/review-report"))
        assertEquals("review-report", ActivityStateNotifier.parseDeepLinkPage("https://secondbrain.local/review-report"))
        assertEquals("tasks/42", ActivityStateNotifier.parseDeepLinkPage("/tasks/42"))

        assertNull(ActivityStateNotifier.parseDeepLinkPage("/"))
        assertNull(ActivityStateNotifier.parseDeepLinkPage(""))
        assertNull(ActivityStateNotifier.parseDeepLinkPage("   "))
        assertNull(ActivityStateNotifier.parseDeepLinkPage(null))
    }

    @Test
    fun parseDeliveryPushPayload_parses_all_fields_and_defaults_gracefully() {
        val full = ActivityStateNotifier.parseDeliveryPushPayload(
            JSONObject(
                """
                {
                  "title": "주간 리뷰 도착",
                  "body": "이번 주 활동 요약을 확인하세요.",
                  "deepLink": "/review-report",
                  "vibrate": false,
                  "kind": "review_report"
                }
                """.trimIndent()
            )
        )
        assertEquals("주간 리뷰 도착", full.title)
        assertEquals("이번 주 활동 요약을 확인하세요.", full.body)
        assertEquals("/review-report", full.deepLink)
        assertEquals("review-report", full.page)
        assertFalse(full.vibrate)
        assertEquals("review_report", full.kind)

        val stringFalse = ActivityStateNotifier.parseDeliveryPushPayload(
            JSONObject("""{"title":"조용한 알림","vibrate":"false"}""")
        )
        assertFalse(stringFalse.vibrate)

        val numericFalse = ActivityStateNotifier.parseDeliveryPushPayload(
            JSONObject("""{"title":"조용한 알림","vibrate":0}""")
        )
        assertFalse(numericFalse.vibrate)

        val emptyWithNulls = ActivityStateNotifier.parseDeliveryPushPayload(
            JSONObject("""{"title":null,"body":null,"deepLink":null,"kind":null}""")
        )
        assertEquals("SecondBrain", emptyWithNulls.title)
        assertEquals("", emptyWithNulls.body)
        assertNull(emptyWithNulls.deepLink)
        assertNull(emptyWithNulls.page)
        assertTrue(emptyWithNulls.vibrate)
        assertEquals("", emptyWithNulls.kind)

        val nullObj = ActivityStateNotifier.parseDeliveryPushPayload(null)
        assertEquals("SecondBrain", nullObj.title)
        assertTrue(nullObj.vibrate)
        assertNull(nullObj.page)
    }

    @Test
    fun selectDeliveryPushChannel_respects_vibrate_flag() {
        assertEquals(
            ActivityStateNotifier.CHANNEL_DELIVERY_PUSH,
            ActivityStateNotifier.selectDeliveryPushChannel(vibrate = true),
        )
        assertEquals(
            ActivityStateNotifier.CHANNEL_DELIVERY_PUSH_QUIET,
            ActivityStateNotifier.selectDeliveryPushChannel(vibrate = false),
        )
    }
}
