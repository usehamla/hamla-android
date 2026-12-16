package io.hamla.sdk

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL

/**
 * The real SDK against a real Hamla server and database, a whole person's
 * life on one phone: push on, sign-in (vouched by the business's server),
 * events and screens, sign-out, the next person, push off. Skipped unless
 * pointed at a server, never production:
 *
 *     HAMLA_E2E_URL=http://localhost:3002 HAMLA_E2E_BUSINESS=<id> HAMLA_E2E_SECRET=sk_live_… \
 *       ./gradlew :hamla:testDebugUnitTest --tests '*LiveServerTest*'
 *
 * Then read the database: the install ids it prints are the visitor ids.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveServerTest {
    private val url = System.getenv("HAMLA_E2E_URL")
    private val business = System.getenv("HAMLA_E2E_BUSINESS")
    private val secret = System.getenv("HAMLA_E2E_SECRET")

    @After
    fun tearDown() = Hamla.stopForTest()

    /** What the business's own server sends after sign-in, with its secret key. */
    private fun vouch(installId: String, userId: String, email: String): Int {
        val connection = URL("$url/api/sdk/identify").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $secret")
        connection.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject().put("visitorId", installId)
            .put("identity", JSONObject().put("platformCustomerId", userId).put("email", email))
        connection.outputStream.use { it.write(body.toString().toByteArray()) }
        return connection.responseCode.also { connection.disconnect() }
    }

    @Test
    fun aWholeLifeOnOnePhone() {
        assumeTrue("set HAMLA_E2E_URL, HAMLA_E2E_BUSINESS and HAMLA_E2E_SECRET", url != null && business != null && secret != null)
        assumeTrue("never production", !url.contains("hamla.io"))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val run = System.currentTimeMillis().toString(36)
        Hamla.init(context, business, apiBase = url)
        Hamla.setPushToken("e2e-$run-" + "t".repeat(150))
        Hamla.awaitIdleForTest()
        val report = Hamla.doctor().toString()
        assertTrue(report.lines().first { "Hamla:" in it && "✓" in it || "✗ Hamla" in it }, report.contains("this phone is registered for push"))

        val first = Hamla.installId()!!
        Hamla.identify(userId = "e2e-$run-1", email = "e2e-$run-1@example.com", name = "  First Person ")
        Hamla.track("booked", mapOf("service" to "Haircut", "quantity" to 2, "odd" to Double.NaN))
        Hamla.screen("Product", "yourapp://item/42")
        Hamla.awaitIdleForTest()
        assertEquals(200, vouch(first, "e2e-$run-1", "e2e-$run-1@example.com"))

        Hamla.reset()
        Hamla.awaitIdleForTest()
        val second = Hamla.installId()!!
        assertNotEquals(first, second)
        Hamla.identify(userId = "e2e-$run-2", email = "e2e-$run-2@example.com")
        Hamla.track("viewed", mapOf("n" to 1))
        Hamla.awaitIdleForTest()
        assertEquals(200, vouch(second, "e2e-$run-2", "e2e-$run-2@example.com"))

        Hamla.setPushEnabled(false)
        Hamla.awaitIdleForTest()
        println("E2E run=$run first=$first second=$second")
    }
}
