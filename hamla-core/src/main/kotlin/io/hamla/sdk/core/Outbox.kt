package io.hamla.sdk.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Calls that must reach Hamla even when the phone is offline at that moment:
 * who the person is (identify) and that they signed out (reset). A sign-in on
 * a bad network that never arrives means the person's own pushes never reach
 * them; a lost sign-out means the next person's phone keeps the last one's.
 * Kept in order, bounded, and saved so a closed app still sends them.
 */
class Outbox(private val capacity: Int = 100) {
    data class Call(val path: String, val body: JSONObject)

    private val items = ArrayDeque<Call>()

    @Synchronized
    fun add(path: String, body: JSONObject) {
        while (items.size >= capacity) items.removeFirst()
        items.addLast(Call(path, body))
    }

    @Synchronized
    fun first(): Call? = items.firstOrNull()

    /** Remove [call] once Hamla answered it (accepted or refused for good). */
    @Synchronized
    fun done(call: Call) {
        if (items.firstOrNull() === call) items.removeFirst()
    }

    @get:Synchronized
    val size: Int get() = items.size

    @Synchronized
    fun toJson(): String = JSONArray().apply {
        items.forEach { put(JSONObject().put("path", it.path).put("body", it.body)) }
    }.toString()

    @Synchronized
    fun loadJson(json: String?) {
        if (json.isNullOrEmpty()) return
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val body = o.optJSONObject("body") ?: continue
                add(o.optString("path").takeIf { it.startsWith("/api/sdk/") } ?: continue, body)
            }
        } catch (_: Exception) {
            // A broken save is dropped, never a crash at startup.
        }
    }
}
