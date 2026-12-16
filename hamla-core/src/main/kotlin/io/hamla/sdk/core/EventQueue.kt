package io.hamla.sdk.core

import org.json.JSONArray

/**
 * Events waiting to reach Hamla. Bounded, so a phone that is offline for a
 * week never grows without end, and serializable, so a closed app keeps them.
 * Oldest events are dropped first when it is full.
 */
class EventQueue(private val capacity: Int = 200) {
    private val items = ArrayDeque<Requests.Event>()

    @Synchronized
    fun add(event: Requests.Event) {
        while (items.size >= capacity) items.removeFirst()
        items.addLast(event)
    }

    /**
     * Take up to [max] events to send, all from one install id (one request
     * carries one); give them back with [restore] if the send fails.
     */
    @Synchronized
    fun take(max: Int = 50): List<Requests.Event> {
        val batch = mutableListOf<Requests.Event>()
        while (batch.size < max && items.isNotEmpty() && items.first().installId == (batch.firstOrNull() ?: items.first()).installId) {
            batch += items.removeFirst()
        }
        return batch
    }

    @Synchronized
    fun restore(batch: List<Requests.Event>) {
        for (event in batch.asReversed()) {
            if (items.size >= capacity) break
            items.addFirst(event)
        }
    }

    @get:Synchronized
    val size: Int get() = items.size

    @Synchronized
    fun toJson(): String = JSONArray().apply { items.forEach { put(it.toSaved()) } }.toString()

    @Synchronized
    fun loadJson(json: String?) {
        if (json.isNullOrEmpty()) return
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { add(Requests.Event.fromJson(it)) }
            }
        } catch (_: Exception) {
            // A broken saved queue is dropped, never a crash at startup.
        }
    }
}
