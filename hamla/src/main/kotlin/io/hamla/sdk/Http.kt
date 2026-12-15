package io.hamla.sdk

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The SDK's only network door. One background thread, short time limits, no
 * dependency beyond the platform: a marketing SDK must never slow, crash or
 * bloat the app it lives in.
 */
internal class Http(private val apiBase: String, private val userAgent: String) {
    sealed class Response {
        data class Ok(val body: JSONObject?) : Response()
        data class Refused(val status: Int, val message: String) : Response()
        data class Unreachable(val message: String) : Response()
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hamla-sdk").apply { isDaemon = true }
    }

    fun post(path: String, body: JSONObject, done: (Response) -> Unit = {}) {
        executor.execute {
            val response = postNow(path, body)
            try {
                done(response)
            } catch (e: Exception) {
                Log.w("callback failed after $path", e)
            }
        }
    }

    /** Blocking. Call only from the SDK's own thread or a worker. */
    fun postNow(path: String, body: JSONObject): Response {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(apiBase.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", userAgent)
            }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = try { if (text.isNotEmpty()) JSONObject(text) else null } catch (_: Exception) { null }
            if (status in 200..299) {
                Response.Ok(json)
            } else {
                Response.Refused(status, json?.optString("message")?.takeIf { it.isNotEmpty() } ?: json?.optString("error").orEmpty())
            }
        } catch (e: IOException) {
            Response.Unreachable(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            Response.Unreachable(e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    fun runInBackground(block: () -> Unit) = executor.execute {
        try {
            block()
        } catch (e: Exception) {
            Log.w("background task failed", e)
        }
    }
}

internal object Log {
    private const val TAG = "Hamla"
    var verbose = false

    fun d(message: String) { if (verbose) android.util.Log.d(TAG, message) }
    fun i(message: String) = android.util.Log.i(TAG, message)
    fun w(message: String, error: Throwable? = null) = android.util.Log.w(TAG, message, error)
}
