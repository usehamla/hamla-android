package io.hamla.sdk.core

/**
 * `Hamla.doctor()`: every condition push needs, each with the exact fix.
 *
 * Written for whoever installs the SDK, a person or their coding agent: run
 * it, read the first failing line, do what it says, run it again. The same
 * report goes to the log at startup when something is wrong.
 */
data class DoctorReport(val checks: List<Check>) {
    data class Check(val name: String, val ok: Boolean, val detail: String, val fix: String? = null)

    val ok: Boolean get() = checks.all { it.ok }

    override fun toString(): String = buildString {
        appendLine(if (ok) "Hamla: ready for push." else "Hamla: push is not ready yet.")
        for (c in checks) {
            append(if (c.ok) "  ✓ " else "  ✗ ").append(c.name).append(": ").appendLine(c.detail)
            if (!c.ok && c.fix != null) append("      fix: ").appendLine(c.fix)
        }
    }
}

/** What the platform layer observed. Plain data, so the rules are testable. */
data class DoctorInputs(
    val initialized: Boolean,
    val businessId: String?,
    val appId: String,
    val firebaseConfigured: Boolean,
    val messagingServices: List<String>,
    val notificationsEnabled: Boolean,
    val hasToken: Boolean,
    /** The server's answer to the last registration: null = not tried yet. */
    val lastRegistration: Result?,
    /** The app names a status-bar icon (Firebase's default_notification_icon). */
    val ownNotificationIcon: Boolean = true,
) {
    sealed class Result {
        data object Ok : Result()
        data class Refused(val status: Int, val message: String) : Result()
        data class Unreachable(val message: String) : Result()
    }
}

object Doctor {
    /** Declared by firebase-messaging itself in every app; never the app's own. */
    const val FIREBASE_FALLBACK_SERVICE = "com.google.firebase.messaging.FirebaseMessagingService"

    private val BUSINESS_ID = Regex("^[a-z0-9]{20,40}$")

    fun report(i: DoctorInputs): DoctorReport {
        val checks = mutableListOf<DoctorReport.Check>()

        checks += DoctorReport.Check(
            "Started",
            i.initialized,
            if (i.initialized) "Hamla.init was called" else "Hamla.init has not been called",
            "Call Hamla.init(this, \"<businessId>\") in Application.onCreate().",
        )
        val idOk = i.businessId != null && BUSINESS_ID.matches(i.businessId)
        checks += DoctorReport.Check(
            "Business id",
            idOk,
            if (idOk) i.businessId!! else "\"${i.businessId ?: ""}\" is not a Hamla business id",
            "Copy the business id from Hamla (ask Hamla in chat: \"what is my business id?\").",
        )
        checks += DoctorReport.Check(
            "Firebase",
            i.firebaseConfigured,
            if (i.firebaseConfigured) "this app's Firebase project is set up" else "no Firebase project in this app",
            "Add the app to a Firebase project, put google-services.json in the app module, and apply the com.google.gms.google-services plugin.",
        )
        // Android delivers each push to one service. Firebase's own fallback
        // (priority -500) only matters when no app service is declared.
        val hamlas = "io.hamla.sdk.HamlaMessagingService"
        val others = i.messagingServices.filter { it != hamlas && it != FIREBASE_FALLBACK_SERVICE }
        val hasHamlas = hamlas in i.messagingServices
        val (servicesOk, servicesDetail) = when {
            others.isEmpty() && hasHamlas -> true to "Hamla receives this app's pushes"
            others.isEmpty() -> false to "no service receives this app's pushes (Hamla's was removed)"
            !hasHamlas -> true to "${others.joinToString()} receives pushes and forwards Hamla's"
            else -> false to "two services want this app's pushes: Hamla's and ${others.joinToString()}"
        }
        checks += DoctorReport.Check(
            "Push service",
            servicesOk,
            servicesDetail,
            if (others.isEmpty()) {
                "Remove the tools:node=\"remove\" line for io.hamla.sdk.HamlaMessagingService from the app's manifest."
            } else {
                "In ${others.first()} call Hamla.setPushToken(token) from onNewToken and `if (Hamla.handleMessage(this, message)) return` first in onMessageReceived. " +
                    "Then remove Hamla's: <service android:name=\"io.hamla.sdk.HamlaMessagingService\" tools:node=\"remove\"/>."
            },
        )
        checks += DoctorReport.Check(
            "Notification icon",
            i.ownNotificationIcon,
            if (i.ownNotificationIcon) "the app names its status-bar icon" else "no status-bar icon named: Android shows the app icon as a plain blob",
            "Add a white-on-transparent drawable (e.g. res/drawable/ic_stat_notify.xml) and name it in the manifest's <application>: " +
                "<meta-data android:name=\"com.google.firebase.messaging.default_notification_icon\" android:resource=\"@drawable/ic_stat_notify\"/> " +
                "(optional colour: com.google.firebase.messaging.default_notification_color).",
        )
        checks += DoctorReport.Check(
            "Permission",
            i.notificationsEnabled,
            if (i.notificationsEnabled) "notifications are allowed" else "this person has not allowed notifications",
            "Call Hamla.requestPushPermission(activity) at a moment the person sees why (after they finish something), not on first launch.",
        )
        checks += DoctorReport.Check(
            "Token",
            i.hasToken,
            if (i.hasToken) "Firebase gave this phone a push token" else "no push token yet",
            "Wait a few seconds after launch with a network connection; if it stays missing, check the Firebase setup above.",
        )
        val reg = i.lastRegistration
        checks += when (reg) {
            DoctorInputs.Result.Ok -> DoctorReport.Check("Hamla", true, "this phone is registered for push")
            null -> DoctorReport.Check("Hamla", false, "not registered yet", "Registration runs once the checks above pass.")
            is DoctorInputs.Result.Refused -> DoctorReport.Check(
                "Hamla",
                false,
                "Hamla refused the registration (${reg.status}): ${reg.message}",
                if (reg.status == 404) "The business id is wrong or the business is paused." else "Read the message above; it names the field.",
            )
            is DoctorInputs.Result.Unreachable -> DoctorReport.Check("Hamla", false, "could not reach Hamla: ${reg.message}", "Check the phone's connection.")
        }
        checks += DoctorReport.Check(
            "Push key",
            true,
            "Hamla sends with this app's own Firebase key for ${i.appId}",
            null,
        )
        return DoctorReport(checks)
    }
}
