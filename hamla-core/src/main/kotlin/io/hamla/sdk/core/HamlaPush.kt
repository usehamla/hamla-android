package io.hamla.sdk.core

import org.json.JSONObject

/**
 * What Hamla puts in every push it sends to an app: the `hamla` entry.
 *
 * Server side: apps/dashbord/lib/push/app/message.ts. The keys are a contract
 * with every installed copy of the app, so they are only ever added to:
 *
 *   { v: 1, c?: campaignId, a?: actionId, u?: url, i?: image, b?: [{ id, t, u? }],
 *     title?, body? }
 *
 * `title` and `body` travel here too (since 0.1.1), so the SDK can draw a push
 * Google delivers as data only: that is the only way Android keeps the picture
 * and the buttons while the app is in the background.
 */
data class HamlaPush(
    val version: Int,
    val campaignId: String?,
    val actionId: String?,
    val url: String?,
    val image: String?,
    val buttons: List<Button>,
    val title: String? = null,
    val body: String? = null,
) {
    data class Button(val id: String, val title: String, val url: String?)

    companion object {
        /** The key Hamla's entry travels under, in FCM data and in intent extras. */
        const val KEY = "hamla"

        /** Read Hamla's entry from an FCM data map. Null when the push is not Hamla's. */
        fun fromData(data: Map<String, String>): HamlaPush? = data[KEY]?.let(::fromJson)

        /** Read Hamla's entry from its JSON text. Null when it is not Hamla's or is broken. */
        fun fromJson(json: String): HamlaPush? = try {
            val o = JSONObject(json)
            if (!o.has("v")) {
                null
            } else {
                val buttons = mutableListOf<Button>()
                o.optJSONArray("b")?.let { array ->
                    for (i in 0 until array.length()) {
                        val b = array.optJSONObject(i) ?: continue
                        val id = b.optString("id").takeIf { it.isNotEmpty() } ?: continue
                        buttons += Button(id, b.optString("t"), b.optString("u").takeIf { it.isNotEmpty() })
                    }
                }
                HamlaPush(
                    version = o.optInt("v", 1),
                    campaignId = o.optString("c").takeIf { it.isNotEmpty() },
                    actionId = o.optString("a").takeIf { it.isNotEmpty() },
                    url = o.optString("u").takeIf { it.isNotEmpty() },
                    image = o.optString("i").takeIf { it.isNotEmpty() && it.startsWith("https://") },
                    buttons = buttons.take(3),
                    title = o.optString("title").takeIf { it.isNotEmpty() },
                    body = o.optString("body").takeIf { it.isNotEmpty() },
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
