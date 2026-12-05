package dev.yicam.client

/**
 * Pure gating logic for the optional auto-connect on launch / Wi-Fi join.
 *
 * Kept free of Android types so it can be unit-tested on the host. The shell
 * only calls this once it knows the current Wi-Fi state; it never probes the
 * camera over mobile data.
 */
internal object AutoConnectPolicy {
    /** Avoid retry storms when several network callbacks arrive together. */
    const val RETRY_THROTTLE_MS = 5_000L

    fun shouldAttempt(
        hasSavedCamera: Boolean,
        autoConnectEnabled: Boolean,
        wifiAvailable: Boolean,
        cameraOnWifiNetwork: Boolean?,
        connected: Boolean,
        connecting: Boolean,
        lastAttemptAt: Long?,
        now: Long,
    ): Boolean {
        if (!hasSavedCamera || !autoConnectEnabled || !wifiAvailable) {
            return false
        }
        // `false` means the saved camera is on a different subnet; `null`
        // means it cannot be determined (e.g. a hostname) and is allowed.
        if (cameraOnWifiNetwork == false) {
            return false
        }
        if (connected || connecting) {
            return false
        }
        if (lastAttemptAt != null && now - lastAttemptAt < RETRY_THROTTLE_MS) {
            return false
        }
        return true
    }
}
