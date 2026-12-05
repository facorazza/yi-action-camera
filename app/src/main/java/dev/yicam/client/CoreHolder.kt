package dev.yicam.client

import uniffi.yi_cam_core.CameraClient

/**
 * Process-wide handle to the Rust core.
 *
 * The Rust side owns the TCP session; the shell just holds the object. The
 * camera allows one control session at a time, so every screen goes through
 * this holder rather than opening its own connection.
 */
object CoreHolder {
    const val DEFAULT_HOST = "192.168.42.1"
    const val DEFAULT_PORT = 7878
    private const val TIMEOUT_SECONDS = 10L

    @Volatile
    private var current: CameraClient? = null

    fun connect(
        host: String,
        port: Int,
        timeoutSeconds: Long = TIMEOUT_SECONDS,
    ): CameraClient {
        disconnect()
        val client = CameraClient.connect(host, port.toUShort(), timeoutSeconds.toULong())
        current = client
        return client
    }

    fun require(): CameraClient = current ?: error("not connected to a camera")

    fun disconnect() {
        current?.let { client ->
            runCatching { client.endSession() }
            runCatching { client.destroy() }
        }
        current = null
    }
}
