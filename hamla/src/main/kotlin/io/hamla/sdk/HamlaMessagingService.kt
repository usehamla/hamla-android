package io.hamla.sdk

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Receives the app's pushes when the app has no messaging service of its own
 * (declared in the SDK's manifest). Apps that have one forward to Hamla
 * instead: Hamla.setPushToken and Hamla.handleMessage(this, message).
 */
class HamlaMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Hamla.setPushToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        Hamla.handleMessage(this, message)
    }
}
