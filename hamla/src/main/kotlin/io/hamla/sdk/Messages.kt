package io.hamla.sdk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import io.hamla.sdk.core.AppMessages
import io.hamla.sdk.core.MessageBook
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Hamla's in-app messages on Android. Each message is one page from Hamla
 * (its sealed frame and a relay) in a web view the SDK owns: on top of the
 * screen, or inside a [HamlaSlotView] the app placed in a screen.
 *
 * The page's code runs in a sandboxed frame inside that web view. It reaches
 * the app only through the bridge below, which answers the same few requests
 * as a website (size, close, track, open) plus two only an app has: open one
 * of its screens, and ask for push.
 */
internal object Messages {
    private val main = Handler(Looper.getMainLooper())
    /** How long a message may take to draw (its page and script loading) before it is dropped. */
    private const val LOAD_TIMEOUT_MS = 20_000L
    private const val BACK_MS = 10_000L
    private val book = MessageBook()
    private val slots = LinkedHashMap<String, MutableList<WeakReference<HamlaSlotView>>>()
    @Volatile private var current: WeakReference<Activity>? = null
    @Volatile private var inFront = false
    @Volatile private var screen: AppMessages.Screen? = null
    @Volatile private var theme: Map<String, String> = emptyMap()
    private var onTop: MessageView? = null
    private var pendingShow: Runnable? = null
    private var lastSyncAt = 0L
    private var lastSyncScreen: AppMessages.Screen? = null

    fun setTheme(values: Map<String, String>) {
        theme = values
    }

    fun onActivityResumed(activity: Activity) {
        current = WeakReference(activity)
        inFront = true
        // The first screen of a launch, before the app names one, and every
        // return to the app: what changed while it was away shows now.
        if (lastSyncAt == 0L || System.currentTimeMillis() - lastSyncAt > BACK_MS) sync(force = true)
    }

    fun onActivityPaused(activity: Activity) {
        if (current?.get() === activity) {
            inFront = false
            pendingShow?.let(main::removeCallbacks)
            pendingShow = null
        }
    }

    /**
     * Hamla's "check now" ping: a message changed. Only an app in front asks;
     * one in the background asks anyway when it comes back.
     */
    fun pinged() {
        main.post { if (inFront) sync(force = true) }
    }

    fun onScreen(name: String, link: String?) {
        screen = AppMessages.Screen(name, link)
        sync()
    }

    /** The app tracked an event: a message waiting for it shows now. */
    fun onEvent(name: String) {
        val message = book.onTopForEvent(name, System.currentTimeMillis()) ?: return
        main.post { showOnTop(message) }
    }

    /** Ask Hamla what this phone may show on this screen. A screen asked about seconds ago is not asked again. */
    fun sync(force: Boolean = false) {
        if (!Hamla.isStarted) return
        val now = System.currentTimeMillis()
        val asked = screen
        if (!force && asked == lastSyncScreen && now - lastSyncAt < 30_000) {
            scheduleOnTop()
            return
        }
        lastSyncAt = now
        lastSyncScreen = asked
        val slotNames = synchronized(slots) { slots.filterValues { refs -> refs.any { it.get() != null } }.keys.toList() }
        Hamla.fetchMessages(asked, slotNames, theme) { answer ->
            if (answer == null) return@fetchMessages
            book.replace(AppMessages.parse(answer))
            main.post {
                refreshSlots()
                scheduleOnTop()
            }
        }
    }

    // ─── On top ──────────────────────────────────────────────────────────

    private fun scheduleOnTop() {
        main.post {
            if (onTop != null) return@post
            val message = book.onTopForScreen(System.currentTimeMillis()) ?: return@post
            pendingShow?.let(main::removeCallbacks)
            val shownOn = screen
            val show = Runnable {
                pendingShow = null
                // Only on the screen it was meant for, and only while the app is in front.
                if (screen == shownOn) showOnTop(message)
            }
            pendingShow = show
            main.postDelayed(show, (message.after ?: 0) * 1000L)
        }
    }

    private fun showOnTop(message: AppMessages.Message) {
        if (onTop != null) return
        val activity = current?.get()?.takeIf { !it.isFinishing } ?: return
        if (!book.claimOnTop(message)) return
        val root = activity.window?.decorView as? ViewGroup ?: return
        val view = MessageView(activity, message, onTop = true)
        onTop = view
        root.addView(view.container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.load()
    }

    internal fun closed(view: MessageView) {
        if (view === onTop) onTop = null
        book.dismiss(view.message)
        refreshSlots()
        scheduleOnTop()
    }

    // ─── Slots ───────────────────────────────────────────────────────────

    fun attach(slot: HamlaSlotView) {
        val isNew = synchronized(slots) {
            val refs = slots.getOrPut(slot.name) { mutableListOf() }
            refs.removeAll { it.get() == null }
            val fresh = refs.isEmpty()
            refs += WeakReference(slot)
            fresh
        }
        val message = book.forSlot(slot.name, System.currentTimeMillis())
        slot.show(message)
        // A slot Hamla has not heard of yet: ask again, now that it can be filled.
        if (isNew && message == null) {
            lastSyncScreen = null
            sync()
        }
    }

    fun detach(slot: HamlaSlotView) = synchronized(slots) {
        slots[slot.name]?.removeAll { it.get() == null || it.get() === slot }
    }

    private fun refreshSlots() {
        val now = System.currentTimeMillis()
        val live = synchronized(slots) { slots.values.flatMap { refs -> refs.mapNotNull { it.get() } } }
        for (slot in live) slot.show(book.forSlot(slot.name, now))
    }

    // ─── What a shown message tells the app ──────────────────────────────

    internal fun seen(message: AppMessages.Message) {
        if (book.firstImpression(message)) Hamla.recordMessageEvent(AppMessages.event("impression", message, System.currentTimeMillis()))
    }

    /** One message on screen: its web view and the bridge it answers. */
    @SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
    internal class MessageView(context: Context, val message: AppMessages.Message, private val onTop: Boolean) {
        private val density = context.resources.displayMetrics.density
        val web: WebView = WebView(context)
        val container: FrameLayout = FrameLayout(context)
        private var closed = false
        private var heightPx = 0
        /** Told the message's height in dp, for a slot (and a Flutter slot) to size itself. */
        var onHeight: ((Float) -> Unit)? = null

        init {
            web.setBackgroundColor(Color.TRANSPARENT)
            web.isVerticalScrollBarEnabled = false
            web.isHorizontalScrollBarEnabled = false
            web.overScrollMode = View.OVER_SCROLL_NEVER
            with(web.settings) {
                javaScriptEnabled = true // the relay and the frame runtime are scripts
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setGeolocationEnabled(false)
                setSupportMultipleWindows(false)
                mediaPlaybackRequiresUserGesture = true
                @Suppress("DEPRECATION")
                saveFormData = false
            }
            web.webViewClient = object : WebViewClient() {
                // Nothing navigates the web view or the message's frame; a tapped link, in either,
                // is opened as the app opens links (its own screen, else the in-app browser).
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val scheme = request.url.scheme?.lowercase()
                    if (request.hasGesture() && scheme != null && scheme != "about" && scheme != "data" && scheme != "javascript") {
                        val url = request.url.toString()
                        Hamla.recordMessageEvent(AppMessages.event("click", message, System.currentTimeMillis(), mapOf("ctaType" to "link", "ctaLabel" to url.take(80))))
                        Hamla.openMessageLink(url)
                    }
                    return true
                }

                // The web engine's own process died (out of memory, a crash in it). Unhandled,
                // Android ends the whole app with it: the message goes, the app stays.
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Log.w("An in-app message's web view stopped (crashed: ${detail.didCrash()}); it is closed and the app goes on")
                    gone()
                    return true
                }
            }
            web.addJavascriptInterface(Bridge(), "HamlaBridge")
            if (onTop) {
                container.setBackgroundColor(if (message.place == "top") Color.TRANSPARENT else Color.argb(89, 0, 0, 0))
                container.isClickable = true
                if (message.place != "top") container.setOnClickListener { close("outside") }
                val margin = dp(8)
                val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                when (message.place) {
                    "top" -> { params.gravity = Gravity.TOP; params.setMargins(margin, 0, margin, 0) }
                    "center" -> {
                        params.gravity = Gravity.CENTER
                        params.width = minOf(context.resources.displayMetrics.widthPixels - dp(48), dp(420))
                    }
                    else -> { params.gravity = Gravity.BOTTOM; params.setMargins(margin, 0, margin, margin) }
                }
                container.addView(web, params)
                container.setOnApplyWindowInsetsListener { v, insets ->
                    @Suppress("DEPRECATION")
                    v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                    insets
                }
                web.alpha = 0f
                // Nothing shows, the dim included, until the message has drawn: a frame that
                // never loads (offline, its script blocked) must not leave the app under a dim.
                container.visibility = View.INVISIBLE
            }
        }

        fun load() {
            web.loadDataWithBaseURL(null, message.page, "text/html", "utf-8", null)
            // A message that has not drawn in this time goes quietly, as if it never showed.
            main.postDelayed({ if (heightPx <= 0) gone() }, LOAD_TIMEOUT_MS)
        }

        private fun dp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), web.resources.displayMetrics).toInt()

        private fun reply(type: String, payload: JSONObject = JSONObject()) {
            payload.put("type", type)
            val js = "window.hamlaHost&&window.hamlaHost(" + payload.toString() + ")"
            main.post { if (!closed) web.evaluateJavascript(js, null) }
        }

        /** The web view cannot go on: take it away with no report, as if it never showed. */
        fun gone() {
            if (closed) return
            closed = true
            main.post {
                (container.parent as? ViewGroup)?.removeView(container)
                (web.parent as? ViewGroup)?.removeView(web)
                if (!onTop) onHeight?.invoke(0f)
                web.destroy()
                Messages.closed(this)
            }
        }

        fun close(reason: String) {
            if (closed) return
            closed = true
            Hamla.recordMessageEvent(AppMessages.event("dismiss", message, System.currentTimeMillis(), mapOf("reason" to reason)))
            main.post {
                (container.parent as? ViewGroup)?.removeView(container)
                if (!onTop) {
                    (web.parent as? ViewGroup)?.removeView(web)
                    onHeight?.invoke(0f)
                }
                web.destroy()
                Messages.closed(this)
            }
        }

        private fun sized(height: Double) {
            val px = (height * density).toInt().coerceAtLeast(0)
            val limit = (web.resources.displayMetrics.heightPixels * 0.9).toInt()
            heightPx = minOf(px, limit)
            main.post {
                if (closed) return@post
                val params = web.layoutParams ?: return@post
                if (params.height != heightPx) {
                    params.height = heightPx
                    web.layoutParams = params
                }
                if (onTop && web.alpha == 0f && heightPx > 0) {
                    container.visibility = View.VISIBLE
                    web.translationY = if (message.place == "top") -dp(24).toFloat() else dp(24).toFloat()
                    web.animate().alpha(1f).translationY(0f).setDuration(220).start()
                    seen(message)
                }
                if (!onTop) {
                    onHeight?.invoke(heightPx / density)
                    if (heightPx > 0) seen(message)
                }
            }
        }

        private inner class Bridge {
            @JavascriptInterface
            fun post(raw: String) {
                val data = try { JSONObject(raw) } catch (_: Exception) { return }
                when (data.optString("type")) {
                    "hamla:ready" -> if (onTop && message.place != "slot") {
                        // A floating card has round corners on every side.
                        reply("hamla:edge", JSONObject().put("edge", JSONObject.NULL))
                    }
                    "hamla:size" -> {
                        val h = data.optDouble("height", -1.0)
                        if (h.isFinite() && h >= 0) sized(minOf(h, 20_000.0))
                    }
                    "hamla:close" -> close(data.optString("reason").ifEmpty { "user_close" })
                    "hamla:track" -> {
                        val name = data.optString("name").trim().take(80)
                        if (name.isEmpty()) return
                        val now = System.currentTimeMillis()
                        if (name == "click") {
                            Hamla.recordMessageEvent(
                                AppMessages.event("click", message, now, mapOf("ctaType" to data.optString("ctaType").take(40).ifEmpty { "click" }, "ctaLabel" to data.optString("label").take(80))),
                            )
                        } else {
                            Hamla.recordMessageEvent(AppMessages.tracked(name, data.optJSONObject("props"), message, now))
                        }
                    }
                    "hamla:open" -> data.optString("url").takeIf { it.isNotEmpty() }?.let { main.post { Hamla.openMessageLink(it) } }
                    "hamla:verb" -> when (data.optString("verb")) {
                        "open-screen" -> if ("verb:open-screen" in message.verbs) {
                            data.optString("link").takeIf { it.isNotEmpty() }?.let { link ->
                                Hamla.recordMessageEvent(AppMessages.event("click", message, System.currentTimeMillis(), mapOf("ctaType" to "open_screen", "ctaLabel" to link.take(80))))
                                main.post { Hamla.openMessageLink(link) }
                            }
                        }
                        "ask-push" -> if ("verb:ask-push" in message.verbs) {
                            Hamla.recordMessageEvent(AppMessages.event("click", message, System.currentTimeMillis(), mapOf("ctaType" to "ask_push")))
                            main.post { current?.get()?.let { Hamla.requestPushPermission(it) } }
                        }
                    }
                    // Sending answers and site actions are a website's; an app message tracks instead.
                    "hamla:submit" -> reply("hamla:submitted", JSONObject().put("id", data.optString("id")).put("ok", false).put("error", "not_supported"))
                    "hamla:site" -> reply("hamla:site-result", JSONObject().put("id", data.optString("id")).put("ok", false).put("error", "not_supported"))
                }
            }
        }
    }
}

/**
 * A place in one of the app's screens where Hamla may show a message, full
 * width, between the app's own blocks. Empty, it takes no space. Add it once
 * where a band fits (under a screen's header, above a list), with a name the
 * app keeps: `HamlaSlotView(context, "home_top")`. Hamla's campaigns then fill
 * it by that name, and the owner moves messages between slots by chat.
 */
class HamlaSlotView(context: Context, val name: String) : FrameLayout(context) {
    private var shown: Messages.MessageView? = null

    /** Told the slot's height in dp whenever it changes (0 when empty). */
    var onHeightChange: ((Float) -> Unit)? = null

    init {
        if (!AppMessages.isSlotName(name)) {
            Log.w("HamlaSlotView name \"$name\" is not a slot name: lower-case letters, digits and _, starting with a letter")
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (AppMessages.isSlotName(name)) Messages.attach(this)
    }

    override fun onDetachedFromWindow() {
        Messages.detach(this)
        super.onDetachedFromWindow()
    }

    internal fun show(message: AppMessages.Message?) {
        val current = shown
        if (current != null && current.message.contentHash == message?.contentHash) return
        if (current != null) {
            removeView(current.web)
            current.web.destroy()
            shown = null
            onHeightChange?.invoke(0f)
        }
        if (message == null) return
        val view = Messages.MessageView(context, message, onTop = false)
        view.onHeight = { onHeightChange?.invoke(it) }
        shown = view
        addView(view.web, LayoutParams(LayoutParams.MATCH_PARENT, 0))
        view.load()
    }
}

@Suppress("unused")
private val sdkInt = Build.VERSION.SDK_INT
