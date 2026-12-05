package dev.yicam.client

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.yi_cam_core.CameraInfo
import uniffi.yi_cam_core.MediaItem

/**
 * The Android shell: UI, lifecycle and threading only.
 *
 * Every protocol decision lives in the Rust core. These methods call the
 * generated UniFFI facade on `Dispatchers.IO` because the facade blocks on the
 * camera's serialized request/response stream.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var hostField: EditText
    private lateinit var portField: EditText
    private lateinit var statusView: TextView
    private lateinit var detailsView: TextView

    private var media: List<MediaItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Android 15+ draws the app edge-to-edge; keep the form clear of the
        // status and navigation bars without hard-coding a status-bar height.
        val root = findViewById<View>(R.id.scrollRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        hostField = findViewById(R.id.hostField)
        portField = findViewById(R.id.portField)
        statusView = findViewById(R.id.statusView)
        detailsView = findViewById(R.id.detailsView)

        hostField.setText(CoreHolder.DEFAULT_HOST)
        portField.setText(CoreHolder.DEFAULT_PORT.toString())
        statusView.setText(R.string.hint_disconnected)

        findViewById<Button>(R.id.connectButton).setOnClickListener { connect() }
        findViewById<Button>(R.id.infoButton).setOnClickListener { readInfo() }
        findViewById<Button>(R.id.photoButton).setOnClickListener { takePhoto() }
        findViewById<Button>(R.id.recordStartButton).setOnClickListener { setRecording(true) }
        findViewById<Button>(R.id.recordStopButton).setOnClickListener { setRecording(false) }
        findViewById<Button>(R.id.mediaButton).setOnClickListener { listMedia() }
        findViewById<Button>(R.id.thumbnailButton).setOnClickListener { downloadThumbnail() }
        findViewById<Button>(R.id.downloadButton).setOnClickListener { downloadOriginal() }
        findViewById<Button>(R.id.previewButton).setOnClickListener { showPreview() }
    }

    override fun onDestroy() {
        scope.cancel()
        if (isFinishing) {
            CoreHolder.disconnect()
        }
        super.onDestroy()
    }

    private fun connect() {
        val host = hostField.text.toString().trim()
            .ifEmpty { CoreHolder.DEFAULT_HOST }
        val port = portField.text.toString().toIntOrNull()
            ?: CoreHolder.DEFAULT_PORT

        task("Connecting to $host:$port") {
            val client = CoreHolder.connect(host, port)
            renderInfo(client.info())
        }
    }

    private fun readInfo() = task("Reading camera info") {
        renderInfo(CoreHolder.require().info())
    }

    private fun takePhoto() = task("Taking photo") {
        CoreHolder.require().takePhoto("normal", "off")
        "Capture requested. The camera saves the photo to its SD card."
    }

    private fun setRecording(start: Boolean) = task(
        if (start) "Starting recording" else "Stopping recording",
    ) {
        val client = CoreHolder.require()
        if (start) {
            client.startRecording()
            "Recording started."
        } else {
            client.stopRecording()
            "Recording stopped."
        }
    }

    private fun listMedia() = task("Listing media") {
        val items = CoreHolder.require().listMedia(60u)
        media = items

        buildString {
            appendLine("${items.size} item(s)")
            for (item in items.take(20)) {
                appendLine()
                appendLine(item.name)
                appendLine("  ${item.kind}  ${humanSize(item.size)}  ${item.date}")
                appendLine("  ${item.url}")
            }
            if (items.size > 20) {
                appendLine()
                appendLine("… ${items.size - 20} more")
            }
        }
    }

    private fun downloadThumbnail() = task("Downloading thumbnail") {
        val item = media.firstOrNull()
            ?: error("List media first, then try again.")
        val file = File(cacheDir, "thumb_${item.name}.jpg")
        val bytes = CoreHolder.require().thumbnail(
            item.path,
            "thumb",
            item.date,
            file.absolutePath,
        )
        "Saved ${file.absolutePath}\n${humanSize(bytes)}"
    }

    private fun downloadOriginal() = task("Downloading original") {
        val item = media.firstOrNull()
            ?: error("List media first, then try again.")
        val file = File(filesDir, item.name)
        val bytes = CoreHolder.require().download(item.path, file.absolutePath)
        "Saved ${file.absolutePath}\n${humanSize(bytes)}"
    }

    private fun showPreview() = task("Preparing preview") {
        val url = CoreHolder.require().previewUrl()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("RTSP preview", url))
        "$url\n\nCopied to the clipboard. Open it with an RTSP player such as mpv or VLC."
    }

    /**
     * Run a blocking core call off the main thread and show its result.
     * Errors are surfaced verbatim; the Rust error text names the failed
     * command, which is usually enough to diagnose a wrong host or Wi-Fi.
     */
    private fun task(label: String, block: () -> String) {
        statusView.text = "$label…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching(block).fold(
                    onSuccess = { it },
                    onFailure = { "error: ${it.message ?: it.javaClass.simpleName}" },
                )
            }
            statusView.text = label
            detailsView.text = result
        }
    }

    private fun renderInfo(info: CameraInfo): String = buildString {
        appendLine("host:        ${info.host}")
        appendLine("model:       ${info.model.ifEmpty { "-" }}")
        appendLine("serial:      ${info.serialNumber.ifEmpty { "-" }}")
        appendLine("firmware:    ${info.firmware.ifEmpty { "-" }}")
        appendLine("battery:     ${info.battery.ifEmpty { "-" }}")
        appendLine("sd card:     ${info.sdCardStatus.ifEmpty { "-" }}")
        appendLine(
            "sd space:    ${humanSize(info.sdFreeBytes)} free of " +
                humanSize(info.sdTotalBytes),
        )
        appendLine("system mode: ${info.systemMode.ifEmpty { "-" }}")
        appendLine("capture:     ${info.captureMode.ifEmpty { "-" }}")
        appendLine("record:      ${info.recordMode.ifEmpty { "-" }}")
        appendLine("wifi ssid:   ${info.wifiSsid.ifEmpty { "-" }}")
        appendLine("app status:  ${info.appStatus.ifEmpty { "-" }}")
    }

    private fun humanSize(bytes: ULong): String {
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) {
            "$bytes ${units[unit]}"
        } else {
            String.format("%.1f %s", value, units[unit])
        }
    }
}
