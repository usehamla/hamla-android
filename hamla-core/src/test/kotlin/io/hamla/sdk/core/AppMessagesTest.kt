package io.hamla.sdk.core

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppMessagesTest {
    // The shape /api/sdk/init answers an app SDK with (lib/app-messages/page.ts on the server).
    private val answer = JSONObject(
        """{"success":true,"data":{"instructions":{
          "time_on_page:5":{"campaignId":"c-welcome","nodeId":"step-1","actionId":"a1","app":{"contentHash":"h1","expiresAt":"2026-12-17T09:00:00.000Z","verbs":["verb:ask-push"],"place":"bottom","show":{"after":5},"page":"<p>welcome</p>"}},
          "time_on_page:5|slot:home_top":{"campaignId":"c-band","nodeId":"step-1","app":{"contentHash":"h2","expiresAt":"2026-12-17T09:00:00Z","verbs":[],"slot":"home_top","place":"slot","show":{"after":5},"page":"<p>band</p>"}},
          "booked":{"campaignId":"c-thanks","app":{"contentHash":"h3","expiresAt":"2026-12-17T09:00:00.000Z","verbs":[],"place":"center","show":{"onEvent":"booked"},"page":"<p>thanks</p>"}},
          "time_on_page:9":{"campaignId":"c-old","app":{"contentHash":"h4","expiresAt":"2026-12-17T09:00:00.000Z","show":{"after":9}}},
          "exit_intent":null
        }}}""",
    )
    private val before = Iso8601.parse("2026-12-16T09:00:00.000Z")!!
    private val after = Iso8601.parse("2026-12-17T09:00:01.000Z")!!

    @Test
    fun readsOnlyMessagesWithAReadyPage() {
        val messages = AppMessages.parse(answer).associateBy { it.campaignId }
        assertEquals(setOf("c-welcome", "c-band", "c-thanks"), messages.keys)
        val welcome = messages.getValue("c-welcome")
        assertEquals("bottom", welcome.place)
        assertEquals(5, welcome.after)
        assertEquals(listOf("verb:ask-push"), welcome.verbs)
        assertEquals("step-1", welcome.nodeId)
        assertEquals(1797498000000L, welcome.expiresAt)
        assertEquals("home_top", messages.getValue("c-band").slot)
        assertEquals("booked", messages.getValue("c-thanks").onEvent)
        assertNull(messages.getValue("c-thanks").after)
        assertTrue(AppMessages.parse(null).isEmpty())
    }

    @Test
    fun showsOnTopOncePerLaunchAndNeverAfterExpiry() {
        val book = MessageBook()
        book.replace(AppMessages.parse(answer))
        val first = book.onTopForScreen(before)!!
        assertEquals("c-welcome", first.campaignId)
        assertTrue(book.claimOnTop(first))
        assertFalse(book.claimOnTop(first))
        assertNull(book.onTopForScreen(before))
        assertEquals("c-thanks", book.onTopForEvent("booked", before)?.campaignId)
        assertNull(book.onTopForEvent("booked", after))
        assertEquals("c-band", book.forSlot("home_top", before)?.campaignId)
        assertNull(book.forSlot("home_top", after))
        assertNull(book.forSlot("other", before))
    }

    @Test
    fun countsAnImpressionOnceAndADismissedMessageIsGone() {
        val book = MessageBook()
        book.replace(AppMessages.parse(answer))
        val band = book.forSlot("home_top", before)!!
        assertTrue(book.firstImpression(band))
        assertFalse(book.firstImpression(band))
        book.dismiss(band)
        assertNull(book.forSlot("home_top", before))
    }

    @Test
    fun asksWithWhatThisPhoneCanDo() {
        val body = AppMessages.initBody(
            "b1", "app-1", "s1", Requests.SURFACE, AppMessages.Screen("Offers", "shop://offers"),
            listOf("home_top", "Bad Name", "home_top"), "io.example.app", "0.2.0",
            mapOf("accent" to "#e8590c", "evil" to "x"),
        )
        assertEquals("shop://offers", body.getJSONObject("pageContext").getString("url"))
        assertEquals("Offers", body.getJSONObject("pageContext").getString("pageType"))
        assertEquals("""["home_top"]""", body.getJSONArray("slots").toString())
        assertEquals("""["app-frame","verb:open-screen","verb:ask-push"]""", body.getJSONArray("capabilities").toString())
        val theme = body.getJSONObject("app").getJSONObject("theme")
        assertEquals("#e8590c", theme.getString("accent"))
        assertFalse(theme.has("evil"))
        val noScreen = AppMessages.initBody("b1", "app-1", "s1", Requests.SURFACE, null, emptyList(), "io.example.app", "0.2.0", emptyMap())
        assertEquals("app://screen/app", noScreen.getJSONObject("pageContext").getString("url"))
    }

    @Test
    fun reportsWhatTheMessageDidOnItsStep() {
        val welcome = AppMessages.parse(answer).first { it.campaignId == "c-welcome" }
        val json = AppMessages.event("impression", welcome, 7).toJson()
        assertEquals("onsite/popup", json.getString("toolType"))
        assertEquals("step-1", json.getString("nodeId"))
        assertEquals("c-welcome", json.getString("campaignId"))
        val answered = AppMessages.tracked("question_answered", JSONObject("""{"answer":"friend"}"""), welcome, 7).toJson()
        assertEquals("question_answered", answered.getString("type"))
        assertEquals("friend", answered.getJSONObject("metadata").getString("answer"))
        assertEquals("popup", answered.getJSONObject("metadata").getString("source"))
    }
}
