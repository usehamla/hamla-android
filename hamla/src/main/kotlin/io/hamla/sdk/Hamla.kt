package io.hamla.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import io.hamla.sdk.core.AppMessages
import io.hamla.sdk.core.Doctor
import io.hamla.sdk.core.DoctorInputs
import io.hamla.sdk.core.DoctorReport
import io.hamla.sdk.core.EventQueue
import io.hamla.sdk.core.HamlaPush
import io.hamla.sdk.core.Outbox
import io.hamla.sdk.core.Requests
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID

/**
 * Hamla in an Android app: push from Hamla's campaigns, who the person is,
 * and what they do. Three lines to start:
 *
 *     class App : Application() {
 *         override fun onCreate() {
 *             super.onCreate()
 *             Hamla.init(this, "<businessId>")
 *         }
 *     }
 *
 *     Hamla.identify(userId = user.id, email = user.email)   // after sign-in
 *     Hamla.requestPushPermission(activity)                  // when the person sees why
 *
 * Every call is safe from any thread, never throws, and does its network work
 * in the background. `Hamla.doctor()` says what is missing and how to fix it.
 */
object Hamla {
    const val VERSION: String = BuildConfig.HAMLA_VERSION

    /** The request code [requestPushPermission] asks with, for apps that read the answer themselves. */
    const val PERMISSION_REQUEST_CODE: Int = 0x4A41
    private const val DEFAULT_API = "https://app.hamla.io"
    private const val PREFS = "io.hamla.sdk"
    private const val K_INSTALL = "install_id"
    private const val K_TOKEN = "push_token"
    private const val K_SYNC_TOPIC = "sync_topic"

    /** The data key of Hamla's content-free "check now" ping (an app message went live or changed). */
    internal const val SYNC_KEY = "hamla_sync"
    private const val K_REGISTERED = "registered_token"
    /** The SDK version that registered: a new version registers again, so Hamla knows what it can send. */
    private const val K_REGISTERED_VERSION = "registered_version"
    private const val K_REGISTERED_AT = "registered_at"
    private const val K_QUEUE = "event_queue"
    private const val K_OUTBOX = "outbox"
    private const val K_PUSH_OFF = "push_off"
    /** The last init's business and server, so a push that wakes the app before it starts can still report. */
    private const val K_BUSINESS = "business_id"
    private const val K_API = "api_base"
    private const val K_AUTO_SCREENS = "auto_screens"
    /** Set with the no-backup marker: this state was written by an SDK that keeps one ([RestoredInstall]). */
    private const val K_MARKED = "install_marked"
    private const val INSTALL_MARKER = "io.hamla.sdk.install"
    // The Custom Tabs protocol, spelled out so the SDK needs no androidx.browser.
    private const val CUSTOM_TABS_SERVICE = "android.support.customtabs.action.CustomTabsService"
    private const val CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION"
    private const val REREGISTER_MS = 7L * 24 * 3600 * 1000

    @Volatile private var app: Context? = null
    @Volatile private var businessId: String? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var http: Http
    private val queue = EventQueue()
    private val outbox = Outbox()
    private val sessionId = "app-" + UUID.randomUUID()
    @Volatile private var lastRegistration: DoctorInputs.Result? = null
    @Volatile private var linkHandler: ((String) -> Unit)? = null

    /**
     * Start Hamla. Call once, in Application.onCreate().
     *
     * @param businessId the business's id in Hamla.
     * @param apiBase only for testing against another Hamla server.
     * @param debugLogs log every request to Logcat under the tag "Hamla".
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun init(context: Context, businessId: String, apiBase: String = DEFAULT_API, debugLogs: Boolean = false) {
        if (this.app != null) return
        val appContext = context.applicationContext
        Log.verbose = debugLogs
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        forgetRestoredInstall(appContext)
        // "Mobile" on a phone, as browsers write it, so Hamla tells a phone from a tablet.
        val phone = appContext.resources.configuration.smallestScreenWidthDp < 600
        http = Http(apiBase, "HamlaSDK-Android/$VERSION (${appContext.packageName}; Android ${Build.VERSION.RELEASE}${if (phone) "; Mobile" else ""})")
        this.businessId = businessId.trim()
        this.app = appContext
        prefs.edit().putString(K_BUSINESS, this.businessId).putString(K_API, apiBase).putBoolean(K_AUTO_SCREENS, autoScreens).apply()

        queue.loadJson(prefs.getString(K_QUEUE, null))
        outbox.loadJson(prefs.getString(K_OUTBOX, null))
        Notifications.ensureChannel(appContext)
        (appContext as? Application)?.registerActivityLifecycleCallbacks(OpenWatcher)

        fetchToken()
        flush()
        http.runInBackground {
            val report = doctor()
            if (!report.ok) Log.i(report.toString())
        }
    }

    /**
     * Who is using the app, as soon as you know (sign-in, sign-up). Pass the
     * app's own id for the person as [userId] whenever you have it: it is the
     * strongest link and never merges two people who share an email.
     */
    @JvmStatic
    @JvmOverloads
    fun identify(userId: String? = null, email: String? = null, phone: String? = null, name: String? = null) {
        val business = businessId ?: return warnNotStarted("identify")
        if (userId.isNullOrBlank() && email.isNullOrBlank() && phone.isNullOrBlank()) {
            Log.w("identify needs userId, email or phone")
            return
        }
        // Kept until Hamla has it: a sign-in on a bad network still links this phone.
        outbox.add("/api/sdk/identify", Requests.identify(business, ownInstallId(), userId, email, phone, name, TimeZone.getDefault().id))
        flush()
    }

    /**
     * This phone's id for Hamla, or null before [init]. A push meant for one
     * person reaches this phone only once the business's own server has said
     * the phone is theirs: after sign-in, send this id to your server, and
     * your server calls `POST /api/sdk/identify` with your secret key, this id
     * as `visitorId` and the person's own id as `platformCustomerId`. A new id
     * starts after [reset].
     */
    @JvmStatic
    fun installId(): String? = if (businessId == null) null else ownInstallId()

    /** Something the person did that matters to the business: "signed_up", "booked", "subscribed". */
    @JvmStatic
    @JvmOverloads
    fun track(event: String, properties: Map<String, Any?> = emptyMap()) {
        if (businessId == null) return warnNotStarted("track")
        val name = event.trim()
        if (name.isEmpty() || name.length > 100) {
            Log.w("track needs an event name of 1 to 100 characters")
            return
        }
        queue.add(Requests.Event(name, System.currentTimeMillis(), metadata = properties, deliberate = true, installId = ownInstallId()))
        flush()
        Messages.onEvent(name)
    }

    /**
     * The person opened a screen. [name] says what it is ("Product", "Cart");
     * [link] is the deep link that opens this same screen ("yourapp://item/42"
     * or "https://example.com/item/42"). Hamla learns the app's screens from
     * these and points a push at the one that fits.
     */
    @JvmStatic
    @JvmOverloads
    fun screen(name: String, link: String? = null) {
        if (businessId == null) return warnNotStarted("screen")
        val event = Requests.screenView(name, link, System.currentTimeMillis())
        if (event == null) {
            Log.w("screen needs a name of 1 to 100 characters and a link of at most 2,000")
            return
        }
        queue.add(event.copy(installId = ownInstallId()))
        flush()
        Messages.onScreen(name.trim(), link?.trim()?.takeIf { it.isNotEmpty() })
    }

    /**
     * The app's own look, which Hamla's in-app messages wear so they read as
     * part of the app. Colours as `#rrggbb`, a font family the app's web views
     * have (or a generic one such as `system-ui`), and a corner radius such as
     * `16px`. Unset values keep the message's own look. Call before the first
     * screen, and again when the app's theme changes (dark mode).
     */
    @JvmStatic
    @JvmOverloads
    fun setMessageTheme(
        accent: String? = null,
        onAccent: String? = null,
        surface: String? = null,
        text: String? = null,
        muted: String? = null,
        font: String? = null,
        radius: String? = null,
    ) {
        Messages.setTheme(
            listOf("accent" to accent, "onAccent" to onAccent, "surface" to surface, "text" to text, "muted" to muted, "font" to font, "radius" to radius)
                .mapNotNull { (k, v) -> v?.trim()?.takeIf { it.isNotEmpty() }?.let { k to it } }
                .toMap(),
        )
    }

    /**
     * The person signed out, or hands the phone to someone else. Pushes stop
     * going to them on this phone, and the phone starts over as no one.
     */
    @JvmStatic
    fun reset() {
        val business = businessId ?: return warnNotStarted("reset")
        synchronized(this) {
            // Events already queued keep the old id; the reset waits behind them and is kept until Hamla has it.
            outbox.add("/api/sdk/reset", Requests.reset(business, ownInstallId()))
            prefs.edit().putString(K_INSTALL, newInstallId()).remove(K_REGISTERED).remove(K_REGISTERED_AT).apply()
        }
        flush()
        syncPush()
    }

    /**
     * The app's own switch for Hamla's pushes, such as "Offers and news" in its
     * settings. Off: Hamla stops sending to this phone at once, and the app's
     * other notifications are untouched. On again: this phone is registered
     * again (if notifications are allowed). Kept across launches.
     */
    @JvmStatic
    fun setPushEnabled(enabled: Boolean) {
        if (app == null) return warnNotStarted("setPushEnabled")
        prefs.edit().putBoolean(K_PUSH_OFF, !enabled).apply()
        syncPush()
    }

    /** Whether the app's switch for Hamla's pushes is on ([setPushEnabled]). */
    @JvmStatic
    val pushEnabled: Boolean get() = app != null && !prefs.getBoolean(K_PUSH_OFF, false)

    /**
     * Ask the person to allow notifications (Android 13 and up; earlier
     * versions allow them by default). Ask when they can see why: after they
     * book, buy or save something, not on first launch.
     */
    @JvmStatic
    fun requestPushPermission(activity: Activity) {
        if (app == null) return warnNotStarted("requestPushPermission")
        if (Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_REQUEST_CODE)
        }
        // The answer is read when the app comes back to the front (OpenWatcher).
    }

    /** For apps with their own FirebaseMessagingService: call from onNewToken. */
    @JvmStatic
    fun setPushToken(token: String) {
        if (app == null) return warnNotStarted("setPushToken")
        prefs.edit().putString(K_TOKEN, token).apply()
        syncPush()
    }

    /**
     * For apps with their own FirebaseMessagingService: call first in
     * onMessageReceived, passing the service as [context]. Returns true when
     * the push was Hamla's (Hamla showed it); false means it is yours to handle.
     *
     * Hamla sends Android pushes as data only, so the SDK draws them with their
     * picture and buttons even while the app is in the background. Android may
     * start only the service for that, before the app's own start code runs
     * (a Flutter app's `main`), which is why the service passes itself.
     */
    @JvmStatic
    fun handleMessage(context: Context, message: RemoteMessage): Boolean {
        // Hamla's "check now": an in-app message went live or changed. It carries
        // nothing to show; a phone with the app open asks Hamla again.
        if (message.data[SYNC_KEY] != null) {
            Messages.pinged()
            return true
        }
        val push = HamlaPush.fromData(message.data) ?: return false
        val appContext = app ?: context.applicationContext
        if (app == null) {
            // Woken by this push before the app started Hamla (a Flutter or React Native app
            // starts it from its own code): start from the last init, so the push can report.
            val stored = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            autoScreens = stored.getBoolean(K_AUTO_SCREENS, autoScreens)
            stored.getString(K_BUSINESS, null)?.let { init(appContext, it, stored.getString(K_API, null) ?: DEFAULT_API) }
        }
        Notifications.ensureChannel(appContext)
        // Turned off since Hamla last heard (the app's switch, notifications, or Hamla's channel):
        // it is still Hamla's, stays unshown, and Hamla hears now rather than on the next open.
        if (offReason(appContext) != null) {
            syncPush(now = true)
            return true
        }
        Notifications.show(appContext, message, push)
        return true
    }

    /** Same as handleMessage(context, message), for a started SDK. */
    @JvmStatic
    @Deprecated("Pass the messaging service too: handleMessage(this, message)", ReplaceWith("handleMessage(context, message)"))
    fun handleMessage(message: RemoteMessage): Boolean {
        val context = app ?: return false
        return handleMessage(context, message)
    }

    /**
     * For activities with launchMode singleTop or singleTask: call from
     * onNewIntent, so a tap on a push while the app is open is counted.
     * An app that starts Hamla after its first screen is already up (Flutter,
     * React Native) calls it once after init with that activity, so in-app
     * messages know the screen in front.
     */
    @JvmStatic
    fun handleIntent(activity: Activity, intent: Intent?) {
        OpenWatcher.adopt(activity)
        OpenWatcher.consume(activity, intent)
    }

    /**
     * Each screen (Activity) the person opens is reported by its class name,
     * with no code, so Hamla sees the whole app. Add a link to a screen with
     * [screen]. Turn this off for an app whose screens are not Activities
     * (Flutter and React Native apps run in one); the Flutter plugin does.
     */
    @JvmStatic
    var autoScreens: Boolean = true

    private var lastAutoScreen: String? = null

    private fun autoScreen(name: String) {
        if (businessId == null || name.isEmpty() || name == lastAutoScreen) return
        lastAutoScreen = name
        screen(name)
    }

    /**
     * Where a tapped push's link goes. A push always opens this app; its link
     * (the push's own, or the tapped button's) then opens a screen of this app
     * that declares it in an intent filter. Set a handler to route links
     * yourself instead (for example a web page in your own in-app browser).
     * A link no screen of this app declares, with no handler, stays unopened:
     * Hamla never sends a person out of the app to the browser.
     */
    @JvmStatic
    fun setLinkHandler(handler: ((String) -> Unit)?) {
        linkHandler = handler
    }

    /** Whether [init] has run. */
    @JvmStatic
    val isStarted: Boolean get() = app != null

    /** Whether this app may show notifications right now. */
    @JvmStatic
    fun notificationsAllowed(): Boolean = app?.let { NotificationManagerCompat.from(it).areNotificationsEnabled() } ?: false

    /** Every condition push needs, with the fix for each one that fails. Also logged at start. */
    @JvmStatic
    fun doctor(): DoctorReport {
        val context = app
        val services = context?.let {
            try {
                it.packageManager.queryIntentServices(
                    Intent("com.google.firebase.MESSAGING_EVENT").setPackage(it.packageName),
                    0,
                ).map { info -> info.serviceInfo.name }
            } catch (_: Exception) {
                emptyList()
            }
        } ?: emptyList()
        return Doctor.report(
            DoctorInputs(
                initialized = context != null,
                businessId = businessId,
                appId = context?.packageName ?: "",
                firebaseConfigured = context != null && FirebaseApp.getApps(context).isNotEmpty(),
                messagingServices = services,
                notificationsEnabled = context != null && NotificationManagerCompat.from(context).areNotificationsEnabled(),
                hasToken = context != null && prefs.getString(K_TOKEN, null) != null,
                lastRegistration = lastRegistration,
                ownNotificationIcon = context == null || Notifications.hasOwnIcon(context),
            ),
        )
    }

    // ─── Inside ───────────────────────────────────────────────────────────

    /** Tests only: wait for the SDK's background work. */
    internal fun awaitIdleForTest() {
        if (app != null) repeat(2) { http.awaitIdle() }
    }

    /** Tests only: forget the started SDK, as a fresh process would. */
    internal fun stopForTest() {
        awaitIdleForTest()
        (app as? Application)?.unregisterActivityLifecycleCallbacks(OpenWatcher)
        app = null
        businessId = null
        lastRegistration = null
        linkHandler = null
        autoScreens = true
        lastAutoScreen = null
        queue.take(Int.MAX_VALUE)
        while (true) outbox.done(outbox.first() ?: break)
    }

    /** In-app messages: ask what this phone may show on this screen (POST /api/sdk/init). */
    internal fun fetchMessages(screen: AppMessages.Screen?, slots: List<String>, theme: Map<String, String>, done: (JSONObject?) -> Unit) {
        val context = app ?: return
        val business = businessId ?: return
        http.runInBackground {
            val body = AppMessages.initBody(business, ownInstallId(), sessionId, Requests.SURFACE, screen, slots, context.packageName, VERSION, theme)
            when (val r = http.postNow("/api/sdk/init", body)) {
                is Http.Response.Ok -> done(r.body)
                is Http.Response.Refused -> Log.w("Hamla refused the in-app message sync (${r.status}): ${r.message}").also { done(null) }
                is Http.Response.Unreachable -> done(null)
            }
        }
    }

    internal fun recordMessageEvent(event: Requests.Event) {
        if (businessId == null) return
        queue.add(event.copy(installId = ownInstallId()))
        flush()
    }

    /** A link a message opens: as a push's link, only into the app (its screens, or an in-app browser). */
    internal fun openMessageLink(url: String) {
        val activity = OpenWatcher.resumed ?: return
        OpenWatcher.openLink(activity, url)
    }

    internal fun recordOpen(push: HamlaPush, buttonId: String?) {
        if (push.campaignId == null) return
        queue.add(Requests.pushOpened(push, buttonId, System.currentTimeMillis()).copy(installId = ownInstallId()))
        flush()
    }

    /** Register the phone when it may get push; tell Hamla when it no longer may. */
    /**
     * [now]: run on the calling thread (a background one), for a push that just arrived:
     * Android may freeze the app as soon as the messaging service returns.
     */
    internal fun syncPush(now: Boolean = false) {
        val context = app ?: return
        val business = businessId ?: return
        val body: () -> Unit = body@{
            val token = prefs.getString(K_TOKEN, null) ?: return@body
            // Off three ways, each one an unsubscribe: notifications off for the app, Hamla's
            // channel turned off (a long-press on one of its pushes), or the app's own switch.
            val offReason = offReason(context)
            val registered = prefs.getString(K_REGISTERED, null)
            if (offReason != null) {
                if (registered != null) {
                    val r = http.postNow("/api/sdk/unsubscribe", Requests.unsubscribe(business, ownInstallId(), offReason))
                    if (r is Http.Response.Ok) prefs.edit().remove(K_REGISTERED).remove(K_REGISTERED_AT).apply()
                }
                return@body
            }
            val fresh = registered == token && prefs.getString(K_REGISTERED_VERSION, null) == VERSION &&
                System.currentTimeMillis() - prefs.getLong(K_REGISTERED_AT, 0) < REREGISTER_MS
            if (fresh) {
                lastRegistration = DoctorInputs.Result.Ok
                return@body
            }
            val body = Requests.subscribe(business, ownInstallId(), Requests.Device(token, context.packageName))
            lastRegistration = when (val r = http.postNow("/api/sdk/subscribe", body)) {
                is Http.Response.Ok -> {
                    prefs.edit().putString(K_REGISTERED, token).putString(K_REGISTERED_VERSION, VERSION).putLong(K_REGISTERED_AT, System.currentTimeMillis()).apply()
                    DoctorInputs.Result.Ok
                }
                is Http.Response.Refused -> DoctorInputs.Result.Refused(r.status, r.message).also {
                    Log.w("Hamla refused this phone's push registration (${r.status}): ${r.message}")
                }
                is Http.Response.Unreachable -> DoctorInputs.Result.Unreachable(r.message)
            }
        }
        if (now) {
            runCatching(body).onFailure { Log.w("Could not tell Hamla this phone's push state", it) }
        } else {
            http.runInBackground(body)
        }
    }

    /** Why this phone may not show Hamla's pushes now, or null when it may. */
    private fun offReason(context: Context): String? = when {
        !NotificationManagerCompat.from(context).areNotificationsEnabled() -> "notifications_off"
        !Notifications.channelOn(context) -> "channel_off"
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_PUSH_OFF, false) -> "app_switch_off"
        else -> null
    }

    private fun fetchToken() {
        val context = app ?: return
        if (FirebaseApp.getApps(context).isEmpty()) {
            Log.w("No Firebase project in this app, so it cannot get push. Run Hamla.doctor() for the fix.")
            return
        }
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful && task.result != null) setPushToken(task.result) else Log.w("Firebase gave no push token", task.exception)
            }
            joinSyncTopic()
        } catch (e: Exception) {
            Log.w("Firebase messaging is not available", e)
        }
    }

    /**
     * Join this business's "check now" topic, so a message the business just
     * approved shows while the app is open. Needs no notification permission:
     * the ping is never shown.
     */
    private fun joinSyncTopic() {
        val business = businessId ?: return
        val topic = "hamla-messages-" + business.filter { it.isLetterOrDigit() || it in "-_.~%" }
        val joined = prefs.getString(K_SYNC_TOPIC, null)
        if (joined == topic) return
        val messaging = FirebaseMessaging.getInstance()
        if (joined != null) messaging.unsubscribeFromTopic(joined)
        messaging.subscribeToTopic(topic).addOnCompleteListener { task ->
            if (task.isSuccessful) prefs.edit().putString(K_SYNC_TOPIC, topic).apply()
            else Log.w("Could not join Hamla's message updates; messages still update on the next screen", task.exception)
        }
    }

    /**
     * Send what waits, in order: events first (each with the install id it
     * happened under), then identify and reset. Anything Hamla did not answer
     * stays for the next try: the next call, the app coming back to the
     * front, or the next launch.
     */
    private fun flush() {
        val business = businessId ?: return
        http.runInBackground {
            if (queue.size == 0 && outbox.size == 0) return@runInBackground
            var reachable = true
            while (reachable) {
                val batch = queue.take()
                if (batch.isEmpty()) break
                val installId = batch.first().installId ?: ownInstallId()
                val body = Requests.events(business, installId, sessionId, batch, "HamlaSDK-Android/$VERSION", System.currentTimeMillis())
                when (val r = http.postNow("/api/sdk/events", body)) {
                    is Http.Response.Ok -> Unit
                    // Refused means the batch itself is wrong: keeping it would refuse forever.
                    is Http.Response.Refused -> Log.w("Hamla refused ${batch.size} events (${r.status}): ${r.message}")
                    is Http.Response.Unreachable -> {
                        queue.restore(batch)
                        reachable = false
                    }
                }
            }
            while (reachable) {
                val call = outbox.first() ?: break
                when (val r = http.postNow(call.path, call.body)) {
                    is Http.Response.Ok -> outbox.done(call).also { Log.d("${call.path}: ok") }
                    is Http.Response.Refused -> outbox.done(call).also { Log.w("Hamla refused ${call.path} (${r.status}): ${r.message}") }
                    is Http.Response.Unreachable -> reachable = false
                }
            }
            prefs.edit().putString(K_QUEUE, queue.toJson()).putString(K_OUTBOX, outbox.toJson()).apply()
        }
    }

    /**
     * Drop what belonged to the install a backup was taken from ([RestoredInstall]),
     * so this install gets its own id, registers its own token and joins the
     * topic itself. The app's push switch and its start settings are kept.
     */
    private fun forgetRestoredInstall(context: Context) {
        try {
            val marker = java.io.File(context.noBackupFilesDir, INSTALL_MARKER)
            val installedAt = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
            }.getOrNull()
            val restored = RestoredInstall.isRestored(
                hasMarker = marker.exists(),
                writtenWithMarker = prefs.getBoolean(K_MARKED, false),
                registeredAt = prefs.getLong(K_REGISTERED_AT, 0).takeIf { it > 0 },
                installedAt = installedAt,
            )
            if (restored) {
                Log.i("Saved state came from another install (a backup); starting this install fresh")
                prefs.edit()
                    .remove(K_INSTALL).remove(K_TOKEN).remove(K_SYNC_TOPIC)
                    .remove(K_REGISTERED).remove(K_REGISTERED_VERSION).remove(K_REGISTERED_AT)
                    .remove(K_QUEUE).remove(K_OUTBOX)
                    .apply()
            }
            if (!marker.exists()) marker.createNewFile()
            prefs.edit().putBoolean(K_MARKED, true).apply()
        } catch (e: Exception) {
            Log.w("Could not check whether this install was restored from a backup", e)
        }
    }

    @Synchronized
    private fun ownInstallId(): String =
        prefs.getString(K_INSTALL, null) ?: newInstallId().also { prefs.edit().putString(K_INSTALL, it).apply() }

    private fun newInstallId() = "app-" + UUID.randomUUID()

    private fun warnNotStarted(call: String) {
        Log.w("Hamla.$call was called before Hamla.init")
    }

    /** Counts taps on Hamla's pushes and opens where they point; re-checks permission on return. */
    internal object OpenWatcher : Application.ActivityLifecycleCallbacks {
        fun consume(activity: Activity, intent: Intent?) {
            val raw = intent?.getStringExtra(HamlaPush.KEY) ?: return
            val buttonId = intent.getStringExtra(Notifications.EXTRA_BUTTON)
            intent.removeExtra(HamlaPush.KEY)
            intent.removeExtra(Notifications.EXTRA_BUTTON)
            if (intent.hasExtra(Notifications.EXTRA_NOTIFICATION)) {
                // A button opened the app: the push is done, as after a tap on its body.
                NotificationManagerCompat.from(activity).cancel(intent.getIntExtra(Notifications.EXTRA_NOTIFICATION, 0))
                intent.removeExtra(Notifications.EXTRA_NOTIFICATION)
            }
            val push = HamlaPush.fromJson(raw) ?: return
            recordOpen(push, buttonId)
            val url = push.buttons.firstOrNull { it.id == buttonId }?.url ?: push.url ?: return
            openLink(activity, url)
        }

        @Volatile var resumedRef: java.lang.ref.WeakReference<Activity>? = null
        val resumed: Activity? get() = resumedRef?.get()

        fun openLink(activity: Activity, url: String) {
            linkHandler?.let { handler ->
                handler(url)
                return
            }
            // Only this app's own screens: the app is already open, and a web
            // link must not bounce the person out to the browser.
            val inApp = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(activity.packageName)
            try {
                if (inApp.resolveActivity(activity.packageManager) != null) {
                    activity.startActivity(inApp)
                } else if (!openInApp(activity, url)) {
                    Log.w("No screen of this app opens $url; call Hamla.setLinkHandler to route it")
                }
            } catch (e: Exception) {
                Log.w("Could not open $url", e)
            }
        }

        /**
         * A web page shows in a Custom Tab over the app, so the person stays in
         * the app and returns to it with Back. Never the full browser: with no
         * browser that offers Custom Tabs, nothing opens.
         */
        private fun openInApp(activity: Activity, url: String): Boolean {
            val uri = Uri.parse(url)
            if (uri.scheme != "https" && uri.scheme != "http") return false
            val browser = activity.packageManager
                .queryIntentServices(Intent(CUSTOM_TABS_SERVICE), 0)
                .firstOrNull()?.serviceInfo?.packageName ?: return false
            val tab = Intent(Intent.ACTION_VIEW, uri)
                .setPackage(browser)
                .putExtras(Bundle().apply { putBinder(CUSTOM_TABS_SESSION, null) })
            activity.startActivity(tab)
            return true
        }

        /** Hamla started after this activity came to the front, so its resume was missed. */
        fun adopt(activity: Activity) {
            if (resumedRef?.get() != null || activity.isFinishing) return
            resumedRef = java.lang.ref.WeakReference(activity)
            Messages.onActivityResumed(activity)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (savedInstanceState == null) consume(activity, activity.intent)
        }

        override fun onActivityResumed(activity: Activity) {
            resumedRef = java.lang.ref.WeakReference(activity)
            Messages.onActivityResumed(activity)
            consume(activity, activity.intent)
            syncPush()
            flush() // what an outage held back goes when the person is back
            if (autoScreens) autoScreen(activity.javaClass.simpleName)
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Messages.onActivityPaused(activity)
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
