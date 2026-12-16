package io.hamla.sdk

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.messaging.RemoteMessage
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A push wakes the app in the background after the person turned its
 * notifications off, before the app's own code started Hamla (a Flutter or
 * React Native app starts it from Dart or JS, which a push does not run).
 * Hamla must still hear, with the reason, and the push stays unshown.
 * Found on a real phone, 16 Dec 2026: the report never left.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushArrivesWhileOffTest {
    private val server = MockWebServer()
    private val requests = LinkedBlockingQueue<Pair<String, JSONObject>>()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                requests.add((request.path ?: "") to JSONObject(body.ifEmpty { "{}" }))
                return MockResponse().setBody("""{"success":true}""")
            }
        }
        server.start()
        // What an earlier launch left behind: started for a business, phone registered for push.
        context.getSharedPreferences("io.hamla.sdk", Context.MODE_PRIVATE).edit()
            .putString("business_id", "biz_1")
            .putString("api_base", server.url("/").toString())
            .putBoolean("auto_screens", false)
            .putString("install_id", "app-test-install")
            .putString("push_token", "tok_1")
            .putString("registered_token", "tok_1")
            .putString("registered_version", Hamla.VERSION)
            .putLong("registered_at", System.currentTimeMillis())
            .commit()
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `a push to a phone with notifications off tells Hamla why, without the app starting Hamla`() {
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)
        val message = RemoteMessage.Builder("sender@fcm.googleapis.com")
            .addData("hamla", """{"v":1,"c":"camp_1","title":"Hi","body":"There"}""")
            .build()

        // The app never called Hamla.init in this process: only its messaging service ran.
        val handled = Hamla.handleMessage(context, message)

        assertTrue("Hamla's push is Hamla's to handle", handled)
        val (path, body) = generateSequence { requests.poll(5, TimeUnit.SECONDS) }
            .first { it.first == "/api/sdk/unsubscribe" }
        assertEquals("/api/sdk/unsubscribe", path)
        assertEquals("biz_1", body.getString("businessId"))
        assertEquals("notifications_off", body.getString("reason"))
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }
}
