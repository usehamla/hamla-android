package io.hamla.sdk

/**
 * Whether the SDK's saved state was copied here from another install.
 *
 * Android's backup brings an app's saved settings back after a reinstall or
 * onto a new phone. Most of Hamla's are the person's (the app's switch for
 * Hamla's pushes) and should come back. Some belong to the install that wrote
 * them: its id, its push token, whether that token was registered, the "check
 * now" topic it joined, and events it had not sent yet. Restored, they made
 * the new install believe it was already registered and joined, and share an
 * id with the old phone.
 *
 * The SDK keeps a marker where backups never reach (Android's no-backup
 * folder). Saved state without the marker came from somewhere else:
 *  - state written by 0.2.1 or later says so, so a missing marker proves a restore;
 *  - older state is a restore only when its registration is older than this
 *    install of the app; otherwise it is an update from 0.2.0 on this phone.
 */
internal object RestoredInstall {
    fun isRestored(hasMarker: Boolean, writtenWithMarker: Boolean, registeredAt: Long?, installedAt: Long?): Boolean = when {
        hasMarker -> false
        writtenWithMarker -> true
        registeredAt != null && registeredAt > 0 && installedAt != null -> registeredAt < installedAt
        else -> false
    }
}
