package io.hamla.sdk.core

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HamlaPushTest {
    // The same entry apps/dashbord/lib/push/app/__tests__/message.test.ts pins on the server.
    private val serverEntry =
        """{"v":1,"c":"c1","a":"a1","u":"https://example.com/booking?hamla_cid=c1","i":"https://cdn.example.com/pic.jpg","b":[{"id":"see","t":"See it","u":"https://example.com/b"}]}"""

    @Test
    fun readsTheServerEntry() {
        val push = HamlaPush.fromData(mapOf("hamla" to serverEntry))!!
        assertEquals("c1", push.campaignId)
        assertEquals("a1", push.actionId)
        assertEquals("https://example.com/booking?hamla_cid=c1", push.url)
        assertEquals("https://cdn.example.com/pic.jpg", push.image)
        assertEquals(listOf(HamlaPush.Button("see", "See it", "https://example.com/b")), push.buttons)
    }

    @Test
    fun ignoresPushesThatAreNotHamlas() {
        assertNull(HamlaPush.fromData(mapOf("other" to "x")))
        assertNull(HamlaPush.fromJson("not json"))
        assertNull(HamlaPush.fromJson("""{"c":"no version"}"""))
    }

    @Test
    fun dropsAPictureThatIsNotHttps() {
        assertNull(HamlaPush.fromJson("""{"v":1,"i":"http://insecure.example.com/a.jpg"}""")!!.image)
    }

    @Test
    fun readsAFutureVersionItDoesNotFullyKnow() {
        val push = HamlaPush.fromJson("""{"v":2,"c":"c9","new":"field"}""")!!
        assertEquals(2, push.version)
        assertEquals("c9", push.campaignId)
    }
}

class RequestsTest {
    @Test
    fun subscribeUsesTheSameDoorAsTheWebsite() {
        val body = Requests.subscribe("biz123", "app-1", Requests.Device("tok", "com.acme.app"))
        assertEquals("push", body.getJSONArray("channels").getString(0))
        assertEquals("push-subscription", body.getString("value"))
        val device = body.getJSONObject("device")
        assertEquals("android", device.getString("platform"))
        assertEquals("com.acme.app", device.getString("appId"))
        assertFalse(device.has("environment"))
    }

    @Test
    fun anOpenCountsAClickOnItsCampaignStep() {
        val push = HamlaPush.fromJson("""{"v":1,"c":"c1","a":"a1"}""")!!
        val event = Requests.pushOpened(push, "see", 42L).toJson()
        assertEquals("push_clicked", event.getString("type"))
        assertEquals("c1", event.getString("campaignId"))
        assertEquals("a1", event.getString("actionId"))
        assertEquals("channel/push", event.getString("toolType"))
        assertEquals("see", event.getJSONObject("metadata").getString("button"))
    }

    @Test
    fun eventsSayTheyCameFromAnAndroidApp() {
        val body = Requests.events("biz", "app-1", "s1", listOf(Requests.Event("signup", 1L, deliberate = true)), "HamlaSDK-Android/0.1.0", 2L)
        assertEquals("android_app", body.getJSONObject("sessionMetadata").getString("appSurface"))
        assertTrue(body.getJSONArray("events").getJSONObject(0).getBoolean("deliberate"))
    }

    @Test
    fun aScreenIsAPageViewWithItsDeepLink() {
        val e = Requests.screenView(" Product ", "yourapp://item/42", 5L)!!.toJson()
        assertEquals("page_view", e.getString("type"))
        assertEquals("Product", e.getJSONObject("metadata").getString("pageType"))
        assertEquals("yourapp://item/42", e.getJSONObject("metadata").getString("pageUrl"))
        assertFalse(Requests.screenView("Home", null, 5L)!!.toJson().getJSONObject("metadata").has("pageUrl"))
        assertNull(Requests.screenView("  ", null, 5L))
        assertNull(Requests.screenView("x".repeat(101), null, 5L))
    }

    @Test
    fun identifySendsOnlyWhatItWasGiven() {
        val body = Requests.identify("biz", "app-1", "user-7", null, null, null, "Africa/Kigali")
        assertEquals(JSONObject().put("platformCustomerId", "user-7").toString(), body.getJSONObject("identity").toString())
        assertEquals("Africa/Kigali", body.getJSONObject("profile").getString("timezone"))
    }
}

class EventQueueTest {
    @Test
    fun keepsTheNewestWhenFull() {
        val q = EventQueue(capacity = 2)
        q.add(Requests.Event("a", 1)); q.add(Requests.Event("b", 2)); q.add(Requests.Event("c", 3))
        assertEquals(listOf("b", "c"), q.take().map { it.type })
    }

    @Test
    fun aFailedSendPutsTheBatchBackInOrder() {
        val q = EventQueue()
        q.add(Requests.Event("a", 1)); q.add(Requests.Event("b", 2))
        val batch = q.take(1)
        q.restore(batch)
        assertEquals(listOf("a", "b"), q.take().map { it.type })
    }

    @Test
    fun survivesARestartAndABrokenSave() {
        val q = EventQueue()
        q.add(Requests.Event("open", 5, campaignId = "c1", metadata = mapOf("button" to "x")))
        val restored = EventQueue().apply { loadJson(q.toJson()) }
        assertEquals("c1", restored.take().single().campaignId)
        EventQueue().loadJson("{broken")
    }
}

class DoctorTest {
    private val ready = DoctorInputs(
        initialized = true,
        businessId = "cm4x7k2p90000abcdefghijk",
        appId = "com.acme.app",
        firebaseConfigured = true,
        messagingServices = listOf("io.hamla.sdk.HamlaMessagingService"),
        notificationsEnabled = true,
        hasToken = true,
        lastRegistration = DoctorInputs.Result.Ok,
    )

    @Test
    fun aReadyAppPassesEveryCheck() {
        val report = Doctor.report(ready)
        assertTrue(report.ok, report.toString())
    }

    @Test
    fun anotherMessagingServiceSaysExactlyWhatToCall() {
        val report = Doctor.report(ready.copy(messagingServices = listOf("io.hamla.sdk.HamlaMessagingService", "com.acme.MyService")))
        assertFalse(report.ok)
        val text = report.toString()
        assertTrue("com.acme.MyService" in text)
        assertTrue("Hamla.handleMessage(this, message)" in text)
    }

    @Test
    fun firebasesOwnFallbackServiceIsNotTheAppsAndAForwardingServiceIsFine() {
        val withFallback = ready.copy(messagingServices = listOf("io.hamla.sdk.HamlaMessagingService", Doctor.FIREBASE_FALLBACK_SERVICE))
        assertTrue(Doctor.report(withFallback).ok)
        val forwarding = ready.copy(messagingServices = listOf("com.acme.MyService", Doctor.FIREBASE_FALLBACK_SERVICE))
        assertTrue(Doctor.report(forwarding).ok)
        val none = ready.copy(messagingServices = listOf(Doctor.FIREBASE_FALLBACK_SERVICE))
        assertFalse(Doctor.report(none).ok)
    }

    @Test
    fun aRefusedRegistrationShowsTheServerReason() {
        val report = Doctor.report(ready.copy(lastRegistration = DoctorInputs.Result.Refused(404, "Business not found or inactive")))
        assertTrue("Business not found" in report.toString())
        assertFalse(report.ok)
    }

    @Test
    fun anAppWithoutItsOwnNotificationIconIsToldWhichManifestLineToAdd() {
        val report = Doctor.report(ready.copy(ownNotificationIcon = false))
        assertFalse(report.ok)
        val icon = report.checks.single { it.name == "Notification icon" }
        assertFalse(icon.ok)
        assertTrue(icon.fix!!.contains("com.google.firebase.messaging.default_notification_icon"))
    }

    @Test
    fun `a data-only push carries its own words`() {
        val push = HamlaPush.fromJson("""{"v":1,"title":"Something new","body":"Have a look"}""")!!
        assertEquals("Something new", push.title)
        assertEquals("Have a look", push.body)
        assertNull(HamlaPush.fromJson("""{"v":1}""")!!.title)
    }

    @Test
    fun `turning push off tells Hamla why`() {
        assertEquals("channel_off", Requests.unsubscribe("biz", "app-1", "channel_off").getString("reason"))
        assertEquals(false, Requests.unsubscribe("biz", "app-1").has("reason"))
    }
}
