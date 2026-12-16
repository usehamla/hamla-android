package io.hamla.sdk

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.messaging.RemoteMessage
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A launcher screen and a screen that opens yourapp:// links, as a real app has. */
class MainScreen : Activity()
class ItemScreen : Activity()

/**
 * The real SDK, against a local server that answers like Hamla (or fails like
 * a bad network), on the oldest and newest Android it supports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 26, 33, 35])
class HamlaSdkTest {
    private val business = "cmtestbusiness0000000001"
    private val token = "fcm-token-" + "x".repeat(140)
    private lateinit var server: MockWebServer
    private lateinit var context: Application
    private val requests = ConcurrentLinkedQueue<Pair<String, JSONObject>>()

    /** Per path, the statuses to answer with, in order; then 200. */
    private val scripted = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Int>>()

    private val hamla = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                val status = synchronized(scripted) { scripted[path]?.removeFirstOrNull() } ?: 200
                // Only what Hamla accepted counts as arrived.
                if (status == 200) requests += path to JSONObject(request.body.readUtf8())
                return MockResponse().setResponseCode(status).setBody(if (status == 200) """{"success":true}""" else """{"error":"no"}""")
            }
        }

    private var hamlaPort = 0

    /** The phone loses its connection: nothing answers at Hamla's address. */
    private fun offline() = server.shutdown()

    /** The connection is back, at the same address. */
    private fun online() {
        server = MockWebServer().apply { dispatcher = hamla; start(java.net.InetAddress.getByName("127.0.0.1"), hamlaPort) }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer().apply { dispatcher = hamla; start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        hamlaPort = server.port
        val pm = shadowOf(context.packageManager)
        val main = ComponentName(context, MainScreen::class.java)
        pm.addActivityIfNotPresent(main)
        pm.addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        val item = ComponentName(context, ItemScreen::class.java)
        pm.addActivityIfNotPresent(item)
        pm.addIntentFilterForActivity(item, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("yourapp")
        })
    }

    @After
    fun tearDown() {
        Hamla.stopForTest()
        context.getSharedPreferences("io.hamla.sdk", Context.MODE_PRIVATE).edit().clear().commit()
        server.shutdown()
    }

    private fun start() {
        Hamla.init(context, business, apiBase = server.url("/").toString())
        Hamla.awaitIdleForTest()
    }

    private fun script(path: String, vararg statuses: Int) = synchronized(scripted) {
        scripted.getOrPut(path) { ArrayDeque() }.addAll(statuses.toList())
    }

    private fun sent(path: String) = requests.filter { it.first == path }.map { it.second }
    private fun sentEvents() = sent("/api/sdk/events").flatMap { body ->
        val a = body.getJSONArray("events")
        (0 until a.length()).map { a.getJSONObject(it) }
    }

    // ─── Calls that must never throw ──────────────────────────────────────

    @Test
    fun everyCallBeforeInitIsAQuietNoOp() {
        Hamla.identify(userId = "u1")
        Hamla.track("x")
        Hamla.screen("Home")
        Hamla.reset()
        Hamla.setPushEnabled(false)
        Hamla.setPushToken(token)
        assertNull(Hamla.installId())
        assertFalse(Hamla.pushEnabled)
        assertFalse(Hamla.doctor().ok)
        assertFalse(Hamla.handleMessage(context, RemoteMessage.Builder("x").setData(mapOf("a" to "b")).build()))
    }

    @Test
    fun hostileInputIsRefusedQuietly() {
        start()
        Hamla.track("")
        Hamla.track("   ")
        Hamla.track("x".repeat(101))
        Hamla.screen("")
        Hamla.screen("Home", "y".repeat(2001))
        Hamla.identify()
        Hamla.identify(userId = " ", email = "", phone = "\t")
        Hamla.awaitIdleForTest()
        assertEquals(emptyList<JSONObject>(), sentEvents())
        assertEquals(emptyList<JSONObject>(), sent("/api/sdk/identify"))
    }

    @Test
    fun unicodeNamesAndPropertiesArriveIntact() {
        start()
        Hamla.track("حجز ✅", mapOf("الخدمة" to "قص شعر 💇", "n" to 3, "ok" to true, "price" to 12.5))
        Hamla.awaitIdleForTest()
        val event = sentEvents().single()
        assertEquals("حجز ✅", event.getString("type"))
        assertEquals("قص شعر 💇", event.getJSONObject("metadata").getString("الخدمة"))
        assertEquals(3, event.getJSONObject("metadata").getInt("n"))
    }

    // ─── Offline, retry, bad answers ──────────────────────────────────────

    @Test
    fun eventsSurviveAServerOutageAndArriveLater() {
        start()
        script("/api/sdk/events", 503, 500, 502)
        Hamla.track("a")
        Hamla.awaitIdleForTest()
        Hamla.track("b")
        Hamla.awaitIdleForTest()
        Hamla.track("c")
        Hamla.awaitIdleForTest()
        Hamla.track("d") // the server is back
        Hamla.awaitIdleForTest()
        assertEquals(listOf("a", "b", "c", "d"), sentEvents().map { it.getString("type") }.distinct())
    }

    @Test
    fun aRateLimitedBatchIsKeptNotDropped() {
        start()
        script("/api/sdk/events", 429, 408)
        Hamla.track("a")
        Hamla.awaitIdleForTest()
        Hamla.track("b")
        Hamla.awaitIdleForTest()
        Hamla.track("c")
        Hamla.awaitIdleForTest()
        assertEquals(listOf("a", "b", "c"), sentEvents().map { it.getString("type") })
    }

    @Test
    fun aDroppedConnectionKeepsTheEventsAcrossARestart() {
        start()
        offline()
        Hamla.track("offline_1")
        Hamla.awaitIdleForTest()
        Hamla.track("offline_2")
        Hamla.awaitIdleForTest()
        assertEquals(emptyList<String>(), sentEvents().map { it.getString("type") })
        // The app is killed and opened again, now online.
        Hamla.stopForTest()
        online()
        start()
        assertEquals(listOf("offline_1", "offline_2"), sentEvents().map { it.getString("type") })
    }

    @Test
    fun aBatchTheServerRefusesIsDroppedButLaterEventsFlow() {
        start()
        script("/api/sdk/events", 400)
        Hamla.track("bad")
        Hamla.awaitIdleForTest()
        Hamla.track("good")
        Hamla.awaitIdleForTest()
        assertEquals(listOf("good"), sentEvents().map { it.getString("type") })
        Hamla.track("next")
        Hamla.awaitIdleForTest()
        assertEquals("next", sentEvents().last().getString("type"))
    }

    @Test
    fun propertiesJsonCannotCarryNeverBreakTheQueue() {
        start()
        Hamla.track("before")
        Hamla.awaitIdleForTest()
        Hamla.track("weird", mapOf("nan" to Double.NaN, "inf" to Double.POSITIVE_INFINITY, "obj" to Any(), "list" to listOf(1, 2), "nil" to null, "ok" to "yes"))
        Hamla.track("after")
        Hamla.awaitIdleForTest()
        val types = sentEvents().map { it.getString("type") }
        assertEquals(listOf("before", "weird", "after"), types)
        val weird = sentEvents()[1].getJSONObject("metadata")
        assertEquals("yes", weird.getString("ok"))
        assertFalse(weird.has("nil"))
    }

    @Test
    fun aFloodOfEventsStaysBoundedAndNeverCrashes() {
        start()
        offline()
        repeat(1_000) { Hamla.track("e$it") }
        Hamla.awaitIdleForTest()
        Hamla.stopForTest()
        online()
        start()
        val types = sentEvents().map { it.getString("type") }
        assertTrue("kept at most 200, got ${types.size}", types.size in 1..200)
        assertEquals("the newest survive", "e999", types.last())
    }

    // ─── Concurrency ──────────────────────────────────────────────────────

    @Test
    fun manyThreadsTrackingAtOnceLoseNothingTheQueueCanHold() {
        start()
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        repeat(8) { t -> pool.execute { go.await(); repeat(20) { Hamla.track("t${t}_$it") } } }
        go.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))
        Hamla.awaitIdleForTest()
        val types = sentEvents().map { it.getString("type") }
        assertEquals(160, types.size)
        assertEquals(160, types.toSet().size)
    }

    @Test
    fun initFromManyThreadsAtOnceStartsOnce() {
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        repeat(8) { pool.execute { go.await(); Hamla.init(context, business, apiBase = server.url("/").toString()) } }
        go.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))
        Hamla.awaitIdleForTest()
        Robolectric.buildActivity(MainScreen::class.java).setup()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Hamla.awaitIdleForTest()
        assertEquals("one screen event, from one lifecycle watcher", 1, sentEvents().count { it.getString("type") == "page_view" })
    }

    // ─── Who the person is ────────────────────────────────────────────────

    @Test
    fun identifySendsOnlyRealValuesTrimmed() {
        start()
        Hamla.identify(userId = "", email = "  sara@example.com ", phone = " ", name = "  Sara ")
        Hamla.awaitIdleForTest()
        val body = sent("/api/sdk/identify").single()
        val identity = body.getJSONObject("identity")
        assertFalse("blank userId is not sent", identity.has("platformCustomerId"))
        assertFalse(identity.has("phone"))
        assertEquals("sara@example.com", identity.getString("email"))
        assertEquals("Sara", body.getJSONObject("profile").getString("name"))
    }

    @Test
    fun identifyDuringAnOutageArrivesLater() {
        start()
        script("/api/sdk/identify", 503, 502)
        Hamla.identify(userId = "u1", email = "a@example.com")
        Hamla.awaitIdleForTest()
        Hamla.track("next")
        Hamla.awaitIdleForTest()
        Hamla.track("next") // anything that wakes the SDK
        Hamla.awaitIdleForTest()
        assertEquals(listOf("u1"), sent("/api/sdk/identify").map { it.getJSONObject("identity").getString("platformCustomerId") })
    }

    @Test
    fun twentySignInSignOutCyclesKeepEachPersonOnTheirOwnInstall() {
        start()
        Hamla.setPushToken(token)
        Hamla.awaitIdleForTest()
        val ids = mutableListOf<String>()
        repeat(20) { i ->
            val id = Hamla.installId()!!
            ids += id
            Hamla.identify(userId = "user$i")
            Hamla.track("did_$i")
            Hamla.reset()
        }
        Hamla.awaitIdleForTest()
        assertEquals("a new install id after each reset", 20, ids.toSet().size)
        val identifies = sent("/api/sdk/identify")
        assertEquals(20, identifies.size)
        identifies.forEachIndexed { i, body ->
            assertEquals(ids[i], body.getString("visitorId"))
            assertEquals("user$i", body.getJSONObject("identity").getString("platformCustomerId"))
        }
        assertEquals(ids, sent("/api/sdk/reset").map { it.getString("visitorId") })
        // An event belongs to the person who was signed in when it happened.
        val events = sent("/api/sdk/events").flatMap { body ->
            val a = body.getJSONArray("events")
            (0 until a.length()).map { a.getJSONObject(it).getString("type") to body.getString("visitorId") }
        }.toMap()
        repeat(20) { i -> assertEquals("did_$i went to its own install", ids[i], events["did_$i"]) }
        // The phone stays registered for broadcasts under the newest id.
        assertEquals(Hamla.installId(), sent("/api/sdk/subscribe").last().getString("visitorId"))
    }

    @Test
    fun resetDuringAnOutageStillReachesHamla() {
        start()
        val old = Hamla.installId()!!
        offline()
        Hamla.reset()
        Hamla.awaitIdleForTest()
        online()
        Hamla.track("later")
        Hamla.awaitIdleForTest()
        assertEquals(listOf(old), sent("/api/sdk/reset").map { it.getString("visitorId") })
    }

    // ─── Push on and off ──────────────────────────────────────────────────

    @Test
    fun theAppSwitchUnsubscribesAndResubscribes() {
        start()
        Hamla.setPushToken(token)
        Hamla.awaitIdleForTest()
        assertEquals(1, sent("/api/sdk/subscribe").size)
        Hamla.setPushEnabled(false)
        Hamla.awaitIdleForTest()
        assertEquals("app_switch_off", sent("/api/sdk/unsubscribe").single().getString("reason"))
        assertFalse(Hamla.pushEnabled)
        Hamla.setPushEnabled(true)
        Hamla.awaitIdleForTest()
        assertEquals(2, sent("/api/sdk/subscribe").size)
    }

    @Test
    @Config(sdk = [33, 35])
    fun permissionDeniedNeverRegistersAndTellsHamla() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        start()
        Hamla.setPushToken(token)
        Hamla.awaitIdleForTest()
        shadowOf(nm).setNotificationsEnabled(false)
        Robolectric.buildActivity(MainScreen::class.java).setup() // the person comes back to the app
        Hamla.awaitIdleForTest()
        assertEquals("notifications_off", sent("/api/sdk/unsubscribe").single().getString("reason"))
        Hamla.setPushToken(token + "new")
        Hamla.awaitIdleForTest()
        assertEquals("no registration while denied", 1, sent("/api/sdk/subscribe").size)
    }

    @Test
    fun aRefusedRegistrationShowsInTheDoctor() {
        start()
        script("/api/sdk/subscribe", 404)
        Hamla.setPushToken(token)
        Hamla.awaitIdleForTest()
        val text = Hamla.doctor().toString()
        assertTrue(text, text.contains("refused the registration (404)"))
    }

    // ─── Pushes and taps ──────────────────────────────────────────────────

    private fun push(entry: String, id: String = "m1") =
        RemoteMessage.Builder("x").setMessageId(id).setData(mapOf("hamla" to entry)).build()

    private fun notifications() = shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).allNotifications

    @Test
    fun aDataPushShowsWithItsWordsAndAtMostThreeButtons() {
        start()
        val buttons = (1..10).joinToString(",") { """{"id":"b$it","t":"B$it","u":"yourapp://item/$it"}""" }
        assertTrue(Hamla.handleMessage(context, push("""{"v":1,"c":"c1","a":"a1","title":"Hi","body":"There","b":[$buttons]}""")))
        val n = notifications().single()
        assertEquals("Hi", n.extras.getString("android.title"))
        assertEquals(3, n.actions.size)
    }

    @Test
    fun brokenOrForeignPushesAreLeftToTheApp() {
        start()
        assertFalse(Hamla.handleMessage(context, RemoteMessage.Builder("x").setData(mapOf("hamla" to "{nope")).build()))
        assertFalse(Hamla.handleMessage(context, RemoteMessage.Builder("x").setData(mapOf("other" to "1")).build()))
        assertTrue("Hamla's but empty: shown nothing", Hamla.handleMessage(context, push("""{"v":1}""")))
        assertEquals(0, notifications().size)
    }

    @Test
    fun aPushArrivingBeforeInitStillShows() {
        // Android may start only the messaging service (a Flutter app in the background).
        assertTrue(Hamla.handleMessage(context, push("""{"v":1,"c":"c1","title":"Hi","body":"x"}""")))
        assertEquals(1, notifications().size)
    }

    private fun tap(index: Int, button: Int? = null): Activity {
        val n = notifications()[index]
        val pending = if (button == null) n.contentIntent else n.actions[button].actionIntent
        val intent = shadowOf(pending).savedIntent
        return Robolectric.buildActivity(MainScreen::class.java, intent).setup().get()
    }

    @Test
    fun twoPushesFromOneCampaignEachOpenTheirOwnLink() {
        start()
        Hamla.handleMessage(context, push("""{"v":1,"c":"c1","a":"step1","u":"yourapp://item/1","title":"One","body":"1"}""", "m1"))
        Hamla.handleMessage(context, push("""{"v":1,"c":"c1","a":"step2","u":"yourapp://item/2","title":"Two","body":"2"}""", "m2"))
        val first = notifications().first { it.extras.getString("android.title") == "One" }
        val activity = Robolectric.buildActivity(MainScreen::class.java, shadowOf(first.contentIntent).savedIntent).setup().get()
        assertEquals("yourapp://item/1", shadowOf(activity).nextStartedActivity?.dataString)
        Hamla.awaitIdleForTest()
        assertEquals("step1", sentEvents().single { it.getString("type") == "push_clicked" }.getString("actionId"))
    }

    @Test
    fun aTappedButtonOpensItsOwnScreenAndIsCounted() {
        start()
        Hamla.handleMessage(context, push("""{"v":1,"c":"c1","a":"a1","u":"yourapp://item/1","title":"T","body":"B","b":[{"id":"see","t":"See","u":"yourapp://item/9"}]}"""))
        val activity = tap(0, button = 0)
        assertEquals("yourapp://item/9", shadowOf(activity).nextStartedActivity?.dataString)
        Hamla.awaitIdleForTest()
        val click = sentEvents().single { it.getString("type") == "push_clicked" }
        assertEquals("see", click.getJSONObject("metadata").getString("button"))
    }

    @Test
    fun linksThatMustNeverOpenStayClosed() {
        start()
        for (link in listOf("javascript:alert(1)", "file:///data/data/x", "intent://evil#Intent;scheme=http;end", "content://contacts/1", "otherapp://x", "not a url", "")) {
            Hamla.handleMessage(context, push("""{"v":1,"c":"c1","u":${JSONObject.quote(link)},"title":"T","body":"B"}""", "m$link"))
            val activity = tap(notifications().size - 1)
            val next = shadowOf(activity).nextStartedActivity
            assertNull("$link opened ${next?.dataString}", next?.takeIf { it.component?.className != MainScreen::class.java.name })
        }
    }

    @Test
    fun theLinkHandlerGetsTheLinkAndTheTapCountsOnce() {
        start()
        val got = mutableListOf<String>()
        Hamla.setLinkHandler { got += it }
        Hamla.handleMessage(context, push("""{"v":1,"c":"c1","u":"https://example.com/x","title":"T","body":"B"}"""))
        val activity = tap(0)
        // The same activity resumes again (rotation, back from another app): no second open.
        Robolectric.buildActivity(MainScreen::class.java, activity.intent).setup()
        Hamla.awaitIdleForTest()
        assertEquals(listOf("https://example.com/x"), got)
        assertEquals(1, sentEvents().count { it.getString("type") == "push_clicked" })
    }

    @Test
    fun aForgedTapFromAnotherAppOpensNothingOutside() {
        start()
        val forged = Intent(context, MainScreen::class.java).putExtra("hamla", """{"v":1,"c":"c1","u":"https://evil.example.com"}""")
        val activity = Robolectric.buildActivity(MainScreen::class.java, forged).setup().get()
        val next = shadowOf(activity).nextStartedActivity
        // At most an in-app browser tab; never another app's screen with the app's identity.
        if (next != null) assertNotEquals(Intent.ACTION_SEND, next.action)
    }

    @Test
    fun `an install restored from a backup starts fresh, and keeps the person's push switch`() {
        // What a backup restores: state an earlier 0.2.1 install wrote, without the no-backup marker.
        java.io.File(context.noBackupFilesDir, "io.hamla.sdk.install").delete()
        context.getSharedPreferences("io.hamla.sdk", Context.MODE_PRIVATE).edit()
            .putBoolean("install_marked", true)
            .putString("install_id", "app-old-phone")
            .putString("push_token", "old-token")
            .putString("registered_token", "old-token")
            .putString("sync_topic", "hamla-messages-$business")
            .putBoolean("push_off", true)
            .commit()

        start()

        val prefs = context.getSharedPreferences("io.hamla.sdk", Context.MODE_PRIVATE)
        assertNotEquals("app-old-phone", Hamla.installId())
        assertNull(prefs.getString("registered_token", null))
        assertNull(prefs.getString("sync_topic", null))
        assertTrue(prefs.getBoolean("push_off", false))
        assertTrue(java.io.File(context.noBackupFilesDir, "io.hamla.sdk.install").exists())
    }

    @Test
    fun `the same install keeps its id across launches`() {
        start()
        val id = Hamla.installId()
        Hamla.stopForTest()
        start()
        assertEquals(id, Hamla.installId())
    }
}

class RestoredInstallTest {
    @Test
    fun `tells a restore from an update`() {
        // Marker here: this install wrote it.
        assertFalse(RestoredInstall.isRestored(hasMarker = true, writtenWithMarker = true, registeredAt = 1, installedAt = 2))
        // State that says a marker was kept, and no marker: copied from elsewhere.
        assertTrue(RestoredInstall.isRestored(hasMarker = false, writtenWithMarker = true, registeredAt = null, installedAt = null))
        // 0.2.0 state registered before this app was installed: a restore.
        assertTrue(RestoredInstall.isRestored(hasMarker = false, writtenWithMarker = false, registeredAt = 100, installedAt = 200))
        // 0.2.0 state registered after the install: an update on this phone, kept.
        assertFalse(RestoredInstall.isRestored(hasMarker = false, writtenWithMarker = false, registeredAt = 300, installedAt = 200))
        // Nothing to judge by: kept.
        assertFalse(RestoredInstall.isRestored(hasMarker = false, writtenWithMarker = false, registeredAt = null, installedAt = 200))
    }
}
