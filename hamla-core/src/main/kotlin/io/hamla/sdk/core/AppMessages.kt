package io.hamla.sdk.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * In-app messages: what Hamla's campaigns show inside the app, on top of a
 * screen or in a place the app made for them (a slot). The server decides
 * what this phone may show and hands each message as one ready page; the SDK
 * only asks, keeps, shows at the right moment and reports what happened.
 *
 *   POST /api/sdk/init    what may this phone show on this screen (the same door as a site)
 *   POST /api/sdk/events  impression, click, dismiss, and what the message tracked
 */
object AppMessages {
    /** What this SDK can do with a message: show it in a sealed frame, open a screen, ask for push. */
    val CAPABILITIES: List<String> = listOf("app-frame", "verb:open-screen", "verb:ask-push")
    const val TOOL_TYPE = "onsite/popup"

    private val SLOT_NAME = Regex("^[a-z][a-z0-9_]{0,39}$")
    private val THEME_KEYS = setOf("accent", "onAccent", "surface", "text", "muted", "font", "radius")

    fun isSlotName(name: String): Boolean = SLOT_NAME.matches(name)

    /** The screen the person is on, as Hamla.screen reported it. */
    data class Screen(val name: String, val link: String?)

    /** One message the phone may show, as the server handed it. */
    data class Message(
        val key: String,
        val campaignId: String,
        val actionId: String?,
        val nodeId: String?,
        val contentHash: String,
        val expiresAt: Long,
        val verbs: List<String>,
        val slot: String?,
        /** bottom (a sheet), top (a banner), center (a card) or slot. */
        val place: String,
        /** Seconds after a screen opens; null when it waits for [onEvent]. */
        val after: Int?,
        val onEvent: String?,
        val page: String,
    ) {
        val onTop: Boolean get() = slot == null
    }

    fun initBody(
        businessId: String,
        installId: String,
        sessionId: String,
        surface: String,
        screen: Screen?,
        slots: Collection<String>,
        appId: String,
        sdkVersion: String,
        theme: Map<String, String>,
    ): JSONObject {
        val name = screen?.name?.take(100) ?: "app"
        val url = screen?.link ?: "app://screen/" + name.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return JSONObject()
            .put("businessId", businessId)
            .put("visitorId", installId)
            .put("sessionId", sessionId)
            .put("appSurface", surface)
            .put("pageContext", JSONObject().put("url", url).put("path", "/").put("pageType", name))
            .put("capabilities", JSONArray(CAPABILITIES))
            .put("slots", JSONArray(slots.filter(::isSlotName).distinct().take(20)))
            .put(
                "app",
                JSONObject().put("id", appId).put("sdkVersion", sdkVersion)
                    .put("theme", JSONObject().apply { theme.filterKeys { it in THEME_KEYS }.forEach { (k, v) -> put(k, v.take(80)) } }),
            )
    }

    /** The messages in an init answer. Anything without a ready page, a known place or a time to show is left out. */
    fun parse(answer: JSONObject?): List<Message> {
        val instructions = answer?.optJSONObject("data")?.optJSONObject("instructions") ?: return emptyList()
        val out = ArrayList<Message>()
        for (key in instructions.keys()) {
            val i = instructions.optJSONObject(key) ?: continue
            val app = i.optJSONObject("app") ?: continue
            val page = app.optString("page").takeIf { it.isNotEmpty() } ?: continue
            val hash = app.optString("contentHash").takeIf { it.isNotEmpty() } ?: continue
            val campaignId = i.optString("campaignId").takeIf { it.isNotEmpty() } ?: continue
            val expires = Iso8601.parse(app.optString("expiresAt")) ?: continue
            val show = app.optJSONObject("show") ?: continue
            val after = if (show.has("after")) show.optInt("after", 0).coerceIn(0, 3600) else null
            val onEvent = show.optString("onEvent").takeIf { it.isNotEmpty() }
            if (after == null && onEvent == null) continue
            val slot = app.optString("slot").takeIf { isSlotName(it) }
            val place = app.optString("place").takeIf { it in setOf("bottom", "top", "center", "slot") } ?: if (slot != null) "slot" else "bottom"
            val verbs = app.optJSONArray("verbs")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            out += Message(
                key = key,
                campaignId = campaignId,
                actionId = i.optString("actionId").takeIf { it.isNotEmpty() },
                nodeId = i.optString("nodeId").takeIf { it.isNotEmpty() },
                contentHash = hash,
                expiresAt = expires,
                verbs = verbs,
                slot = slot,
                place = if (slot != null) "slot" else place,
                after = after,
                onEvent = onEvent,
                page = page,
            )
        }
        return out
    }

    /** What a shown message reports: impression, click, dismiss, as a site's popup does. */
    fun event(type: String, message: Message, now: Long, metadata: Map<String, Any?> = emptyMap()): Requests.Event =
        Requests.Event(
            type = type,
            timestamp = now,
            campaignId = message.campaignId,
            actionId = message.actionId,
            toolType = TOOL_TYPE,
            nodeId = message.nodeId,
            metadata = metadata,
        )

    /** Something the message's own code tracked (`hamla.track(name, props)`), as a site's popup reports it. */
    fun tracked(name: String, props: JSONObject?, message: Message, now: Long): Requests.Event {
        val values = HashMap<String, Any?>()
        props?.keys()?.forEach { values[it] = props.opt(it) }
        values["campaignId"] = message.campaignId
        message.nodeId?.let { values["nodeId"] = it }
        values["source"] = "popup"
        return Requests.Event(type = name.take(80), timestamp = now, metadata = values)
    }
}

/**
 * The messages this phone holds, and which it showed. Safe from any thread.
 * A message on top shows once per launch; a slot's message shows whenever its
 * slot is on screen. An expired message is never shown.
 */
class MessageBook {
    private val lock = Any()
    private var messages: List<AppMessages.Message> = emptyList()
    private val shownOnTop = HashSet<String>()
    private val seen = HashSet<String>()

    fun replace(list: List<AppMessages.Message>) = synchronized(lock) { messages = list }

    fun all(now: Long): List<AppMessages.Message> = synchronized(lock) { messages.filter { it.expiresAt > now } }

    /** The next message to show on top after a screen opens, if any. */
    fun onTopForScreen(now: Long): AppMessages.Message? = synchronized(lock) {
        messages.filter { it.onTop && it.after != null && it.expiresAt > now && it.campaignId !in shownOnTop }.minByOrNull { it.after!! }
    }

    /** The message on top that waits for this tracked event, if any. */
    fun onTopForEvent(event: String, now: Long): AppMessages.Message? = synchronized(lock) {
        messages.firstOrNull { it.onTop && it.onEvent == event && it.expiresAt > now && it.campaignId !in shownOnTop }
    }

    fun forSlot(name: String, now: Long): AppMessages.Message? = synchronized(lock) {
        messages.firstOrNull { it.slot == name && it.expiresAt > now }
    }

    /** Whether this message may still show on top; false once it has (it then never shows again this launch). */
    fun claimOnTop(message: AppMessages.Message): Boolean = synchronized(lock) { shownOnTop.add(message.campaignId) }

    /** True the first time this message is seen in this launch: its impression is counted once. */
    fun firstImpression(message: AppMessages.Message): Boolean = synchronized(lock) { seen.add(message.campaignId + ":" + message.contentHash) }

    /** A closed message on top or in a slot: gone for this launch. */
    fun dismiss(message: AppMessages.Message) = synchronized(lock) {
        shownOnTop.add(message.campaignId)
        messages = messages.filter { it.campaignId != message.campaignId }
    }
}

/** ISO 8601 times as the server writes them (`2026-12-16T09:00:00.000Z`), to epoch milliseconds. */
internal object Iso8601 {
    private val PATTERN = Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,9}))?Z$")

    fun parse(value: String?): Long? {
        val m = PATTERN.matchEntire(value ?: return null) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        val fraction = m.groupValues[7].padEnd(3, '0').take(3).toIntOrNull() ?: 0
        val days = daysFromCivil(y.toInt(), mo.toInt(), d.toInt())
        return ((days * 24 + h.toLong()) * 60 + mi.toLong()) * 60_000 + s.toLong() * 1000 + fraction
    }

    // Howard Hinnant's days_from_civil: no java.time, which Android has only from API 26.
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468
    }
}
