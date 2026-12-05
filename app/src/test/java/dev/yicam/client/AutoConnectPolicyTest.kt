package dev.yicam.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoConnectPolicyTest {
    private fun attempt(
        hasSavedCamera: Boolean = true,
        autoConnectEnabled: Boolean = true,
        wifiAvailable: Boolean = true,
        cameraOnWifiNetwork: Boolean? = true,
        connected: Boolean = false,
        connecting: Boolean = false,
        lastAttemptAt: Long? = null,
        now: Long = 100_000L,
    ) = AutoConnectPolicy.shouldAttempt(
        hasSavedCamera = hasSavedCamera,
        autoConnectEnabled = autoConnectEnabled,
        wifiAvailable = wifiAvailable,
        cameraOnWifiNetwork = cameraOnWifiNetwork,
        connected = connected,
        connecting = connecting,
        lastAttemptAt = lastAttemptAt,
        now = now,
    )

    @Test
    fun connectsWhenWifiIsAvailableForAKnownCamera() {
        assertTrue(attempt())
    }

    @Test
    fun refusesAWifiNetworkThatDoesNotContainTheCamera() {
        assertFalse(attempt(cameraOnWifiNetwork = false))
    }

    @Test
    fun allowsAHostnameWhoseSubnetCannotBeChecked() {
        assertTrue(attempt(cameraOnWifiNetwork = null))
    }

    @Test
    fun doesNothingWithoutAPreviouslySavedCamera() {
        assertFalse(attempt(hasSavedCamera = false))
    }

    @Test
    fun waitsUntilThePhoneHasWifi() {
        assertFalse(attempt(wifiAvailable = false))
    }

    @Test
    fun respectsTheAutoConnectToggle() {
        assertFalse(attempt(autoConnectEnabled = false))
    }

    @Test
    fun doesNotDuplicateAnOpenOrInFlightSession() {
        assertFalse(attempt(connected = true))
        assertFalse(attempt(connecting = true))
    }

    @Test
    fun throttlesRepeatedAttempts() {
        assertFalse(attempt(lastAttemptAt = 99_000L, now = 100_000L))
        assertTrue(attempt(lastAttemptAt = 95_000L, now = 100_000L))
    }
}
