package io.hamla.sdk.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The bodies the SDK sends. Each is one of Hamla's public SDK endpoints, the
 * same ones the website SDK uses: no private door for apps.
 *
 *   POST /api/sdk/subscribe   this phone can get push (or no longer can)
 *   POST /api/sdk/identify    this phone belongs to this person
 *   POST /api/sdk/events      something happened (a push was opened, a custom event)
 *   POST /api/sdk/unsubscribe this phone turned push off
 *   POST /api/sdk/reset       this phone's person signed out
 */
object Requests {
    const val SURFACE = "android_app"

    data class Device(val token: String, val appId: String, val platform: String = "android", val environment: String? = null)

    fun subscribe(businessId: String, installId: String, device: Device): JSONObject = JSONObject()
        .put("businessId", businessId)
        .put("visitorId", installId)
        .put("channels", JSONArray().put("push"))
        .put("value", "push-subscription")
        .put(
            "device",
            JSONObject()
                .put("platform", device.platform)
                .put("token", device.token)
                .put("appId", device.appId)
                .apply { device.environment?.let { put("environment", it) } },
        )

    /**
     * [reason] says why, so the business sees it: notifications_off (the whole
     * app), channel_off (Hamla's channel on Android), app_switch_off
     * (Hamla.setPushEnabled(false)).
     */
    fun unsubscribe(businessId: String, installId: String, reason: String? = null): JSONObject = JSONObject()
        .put("businessId", businessId)
        .put("visitorId", installId)
        .put("channel", "push")
        .apply { reason?.let { put("reason", it) } }

    fun reset(businessId: String, installId: String): JSONObject = JSONObject()
        .put("businessId", businessId)
        .put("visitorId", installId)

    /**
     * At least one of userId, email or phone (blank values are left out, the
     * rest trimmed). `userId` is the app's own id for
     * the person (sent as platformCustomerId), the strongest link there is.
     */
    fun identify(
        businessId: String,
        installId: String,
        userId: String?,
        email: String?,
        phone: String?,
        name: String?,
        timezone: String?,
    ): JSONObject {
        fun real(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() }
        val identity = JSONObject()
        real(userId)?.let { identity.put("platformCustomerId", it) }
        real(email)?.let { identity.put("email", it) }
        real(phone)?.let { identity.put("phone", it) }
        val profile = JSONObject()
        real(name)?.let { profile.put("name", it) }
        real(timezone)?.let { profile.put("timezone", it) }
        return JSONObject()
            .put("businessId", businessId)
            .put("visitorId", installId)
            .put("identity", identity)
            .apply { if (profile.length() > 0) put("profile", profile) }
    }

    /** One event as /api/sdk/events reads it. */
    data class Event(
        val type: String,
        val timestamp: Long,
        val campaignId: String? = null,
        val actionId: String? = null,
        val toolType: String? = null,
        /** The campaign step it belongs to (an in-app message's step). */
        val nodeId: String? = null,
        val metadata: Map<String, Any?> = emptyMap(),
        /** True for the app's own Hamla.track() calls. */
        val deliberate: Boolean = false,
        /**
         * The install id when it happened. A reset starts a new id, and an
         * event still waiting to be sent belongs to the person who did it,
         * not to whoever signs in next. Kept on the phone, never sent per event.
         */
        val installId: String? = null,
    ) {
        /** The event as Hamla reads it. */
        fun toJson(): JSONObject = JSONObject()
            .put("type", type)
            .put("timestamp", timestamp)
            .apply {
                campaignId?.let { put("campaignId", it) }
                actionId?.let { put("actionId", it) }
                toolType?.let { put("toolType", it) }
                nodeId?.let { put("nodeId", it) }
                val values = jsonSafe(metadata)
                if (values.length() > 0) put("metadata", values)
                if (deliberate) put("deliberate", true)
            }

        /** The event as the phone keeps it until it is sent. */
        fun toSaved(): JSONObject = toJson().apply { installId?.let { put("installId", it) } }

        companion object {
            fun fromJson(o: JSONObject): Event = Event(
                type = o.getString("type"),
                timestamp = o.getLong("timestamp"),
                campaignId = o.optString("campaignId").takeIf { it.isNotEmpty() },
                actionId = o.optString("actionId").takeIf { it.isNotEmpty() },
                toolType = o.optString("toolType").takeIf { it.isNotEmpty() },
                nodeId = o.optString("nodeId").takeIf { it.isNotEmpty() },
                metadata = o.optJSONObject("metadata")?.let { m -> m.keys().asSequence().associateWith { m.get(it) } } ?: emptyMap(),
                deliberate = o.optBoolean("deliberate", false),
                installId = o.optString("installId").takeIf { it.isNotEmpty() },
            )
        }
    }

    /**
     * Property values as JSON can carry them: text, true/false and finite
     * numbers as they are; anything else (NaN, infinity, a list, an object)
     * as its text; nulls left out. An app can pass anything to track and
     * the event still arrives.
     */
    fun jsonSafe(values: Map<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in values) {
            when (value) {
                null, JSONObject.NULL -> Unit
                is String, is Boolean -> out.put(key, value)
                is Double -> if (value.isFinite()) out.put(key, value) else out.put(key, value.toString())
                is Float -> if (value.isFinite()) out.put(key, value.toDouble()) else out.put(key, value.toString())
                is Int, is Long, is Short, is Byte -> out.put(key, (value as Number).toLong())
                is Number -> value.toDouble().let { if (it.isFinite()) out.put(key, it) else out.put(key, value.toString()) }
                else -> out.put(key, value.toString())
            }
        }
        return out
    }

    /**
     * A screen the person opened, as the web SDK reports a page: `page_view`
     * with the screen's name as `pageType` and its deep link as `pageUrl`.
     * Null when the name is empty or longer than 100 characters, or the link
     * is longer than 2,000.
     */
    fun screenView(name: String, link: String?, now: Long): Event? {
        val screen = name.trim()
        if (screen.isEmpty() || screen.length > 100) return null
        val url = link?.trim()?.takeIf { it.isNotEmpty() }
        if (url != null && url.length > 2000) return null
        return Event(type = "page_view", timestamp = now, metadata = mapOf("pageType" to screen, "pageUrl" to url))
    }

    /** A tap on a Hamla push: counts a click on its campaign step. */
    fun pushOpened(push: HamlaPush, buttonId: String?, now: Long): Event = Event(
        type = "push_clicked",
        timestamp = now,
        campaignId = push.campaignId,
        actionId = push.actionId,
        toolType = "channel/push",
        metadata = if (buttonId != null) mapOf("button" to buttonId) else emptyMap(),
    )

    fun events(
        businessId: String,
        installId: String,
        sessionId: String,
        events: List<Event>,
        userAgent: String,
        now: Long,
    ): JSONObject = JSONObject()
        .put("businessId", businessId)
        .put("visitorId", installId)
        .put("sessionId", sessionId)
        .put("timestamp", now)
        .put("events", JSONArray().apply { events.forEach { put(it.toJson()) } })
        .put("sessionMetadata", JSONObject().put("userAgent", userAgent).put("appSurface", SURFACE))
}
