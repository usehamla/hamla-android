package io.hamla.sdk.core

import org.json.JSONObject

/**
 * What Hamla puts in every push it sends to an app: the `hamla` entry.
 *
 * Server side: apps/dashbord/lib/push/app/message.ts. The keys are a contract
 * with every installed copy of the app, so they are only ever added to:
 *
 *   { v: 1, c?: campaignId, a?: actionId, u?: url, i?: image, b?: [{ id, t, u? }] }
 */
data class HamlaPush(
    val version: Int,
    val campaignId: String?,
    val actionId: String?,
    val url: String?,
    val image: String?,
    val buttons: List<Button>,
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
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
