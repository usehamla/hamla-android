package io.hamla.sdk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.RemoteMessage
import io.hamla.sdk.core.HamlaPush
import java.net.HttpURLConnection
import java.net.URL

/**
 * Showing a Hamla push while the app is open. (When it is closed, Android
 * shows it from the push itself, on the same channel, and the tap brings the
 * same `hamla` extra to the app's first screen.)
 */
internal object Notifications {
    const val CHANNEL = "hamla"
    const val EXTRA_BUTTON = "hamla_button"
    /** The shown notification's id, so a button tap can take it away (Android does that only for a tap on the body). */
    const val EXTRA_NOTIFICATION = "hamla_notification"
    const val ICON_META = "com.google.firebase.messaging.default_notification_icon"
    private const val COLOR_META = "com.google.firebase.messaging.default_notification_color"
    private const val MAX_PICTURE_BYTES = 5 * 1024 * 1024

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.hamla_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /** False when the person turned Hamla's channel off in the phone's settings. */
    fun channelOn(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        val channel = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun show(context: Context, message: RemoteMessage, push: HamlaPush) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        // A data-only push (how Hamla sends to 0.1.1 and later) carries its words in Hamla's entry.
        val title = message.notification?.title ?: push.title.orEmpty()
        val body = message.notification?.body ?: push.body.orEmpty()
        if (title.isEmpty() && body.isEmpty()) return
        val raw = message.data[HamlaPush.KEY] ?: return
        // One id per push. Every tap target gets its own request code from it: Android keeps one
        // PendingIntent per code, so two pushes sharing one (two steps of one campaign) would both
        // open the newer push's link.
        val notificationId = (message.messageId ?: "${push.campaignId}/${push.actionId}/$title/$body").hashCode()
        val requestCode = notificationId * 4

        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon(context))
            .apply { iconColor(context)?.let(::setColor) }
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, raw, null, requestCode, notificationId))

        push.image?.let(::download)?.let { picture ->
            builder.setLargeIcon(picture)
            builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
        }
        push.buttons.forEachIndexed { index, button ->
            builder.addAction(0, button.title, openIntent(context, raw, button.id, requestCode + index + 1, notificationId))
        }
        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            Log.w("Notifications are not allowed", e)
        }
    }

    private fun openIntent(context: Context, raw: String, buttonId: String?, requestCode: Int, notificationId: Int): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        launch.putExtra(HamlaPush.KEY, raw)
        launch.putExtra(EXTRA_NOTIFICATION, notificationId)
        buttonId?.let { launch.putExtra(EXTRA_BUTTON, it) }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, requestCode, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * The status-bar icon: the app's own notification icon, the same one
     * Firebase uses for pushes that arrive in the background
     * (com.google.firebase.messaging.default_notification_icon). Android draws
     * it from its alpha only, so the full-colour app icon is a last resort
     * that shows as a blob; Hamla.doctor() says when that happens.
     */
    internal fun smallIcon(context: Context): Int =
        appMeta(context)?.getInt(ICON_META, 0)?.takeIf { it != 0 }
            ?: context.applicationInfo.icon.takeIf { it != 0 }
            ?: android.R.drawable.ic_dialog_info

    internal fun hasOwnIcon(context: Context): Boolean = appMeta(context)?.getInt(ICON_META, 0)?.let { it != 0 } ?: false

    private fun iconColor(context: Context): Int? {
        val res = appMeta(context)?.getInt(COLOR_META, 0)?.takeIf { it != 0 } ?: return null
        return try { ContextCompat.getColor(context, res) } catch (_: Exception) { null }
    }

    private fun appMeta(context: Context) = try {
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
    } catch (_: Exception) {
        null
    }

    /** A picture for the expanded notification; none on any doubt. */
    private fun download(url: String): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
            }
            if (connection.responseCode != 200 || connection.contentLength > MAX_PICTURE_BYTES) return null
            // A server may not say the size: read at most the cap, and give up past it.
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_PICTURE_BYTES) return null
                }
                out.toByteArray()
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
