package dev.yicam.client

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.yi_cam_core.CameraException
import uniffi.yi_cam_core.CameraInfo
import uniffi.yi_cam_core.MediaItem

/**
 * The Android shell: layout, lifecycle and threading only.
 *
 * Every protocol decision lives in the Rust core. These methods call the
 * generated UniFFI facade on `Dispatchers.IO` because the facade blocks on the
 * camera's serialized request/response stream.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: SharedPreferences
    private lateinit var thumbnailLoader: ThumbnailLoader

    private lateinit var connectScreen: View
    private lateinit var cameraScreen: View
    private lateinit var hostField: EditText
    private lateinit var portField: EditText
    private lateinit var connectButton: Button
    private lateinit var connectStatus: TextView
    private lateinit var connectProgress: ProgressBar

    private lateinit var statusDot: View
    private lateinit var connectionLabel: TextView
    private lateinit var modelLabel: TextView
    private lateinit var firmwareLabel: TextView
    private lateinit var appStatusChip: TextView
    private lateinit var sdValue: TextView
    private lateinit var modeValue: TextView
    private lateinit var batteryValue: TextView
    private lateinit var lastUpdated: TextView
    private lateinit var photoButton: ImageButton
    private lateinit var recordButton: ImageButton
    private lateinit var recordLabel: TextView
    private lateinit var captureHint: TextView
    private lateinit var mediaCount: TextView
    private lateinit var mediaContainer: LinearLayout
    private lateinit var emptyGallery: View
    private lateinit var galleryProgress: ProgressBar

    private var media: List<MediaItem> = emptyList()
    private var connected = false
    private var connecting = false
    private var loadingMedia = false
    private var captureBusy = false
    private var recording = false
    private var recordStartedAt = 0L
    private var recordTicker: Job? = null
    private var statusJob: Job? = null
    private var pendingDownload: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        thumbnailLoader = ThumbnailLoader(this)

        bindViews()
        applyInsets()
        wireActions()

        val savedHost = prefs.getString(KEY_HOST, null)
        if (savedHost != null) {
            hostField.setText(savedHost)
            val savedPort = prefs.getInt(KEY_PORT, CoreHolder.DEFAULT_PORT)
            portField.setText(savedPort.toString())
            connect(savedHost, savedPort, auto = true)
        } else {
            hostField.setText(CoreHolder.DEFAULT_HOST)
            portField.setText(CoreHolder.DEFAULT_PORT.toString())
            showConnect()
        }
    }

    override fun onDestroy() {
        recordTicker?.cancel()
        statusJob?.cancel()
        thumbnailLoader.shutdown()
        scope.cancel()

        if (isFinishing) {
            // Closing the camera session can wait on the network; never block
            // the main thread while the activity is going away.
            val wasRecording = recording
            Thread {
                if (wasRecording) {
                    runCatching { CoreHolder.require().stopRecording() }
                }
                CoreHolder.disconnect()
            }.start()
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_STORAGE) {
            return
        }

        val action = pendingDownload
        pendingDownload = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
        } else {
            showToast(getString(R.string.permission_needed))
        }
    }

    private fun bindViews() {
        connectScreen = findViewById(R.id.connectScreen)
        cameraScreen = findViewById(R.id.cameraScreen)
        hostField = findViewById(R.id.hostField)
        portField = findViewById(R.id.portField)
        connectButton = findViewById(R.id.connectButton)
        connectStatus = findViewById(R.id.connectStatus)
        connectProgress = findViewById(R.id.connectProgress)
        statusDot = findViewById(R.id.statusDot)
        connectionLabel = findViewById(R.id.connectionLabel)
        modelLabel = findViewById(R.id.modelLabel)
        firmwareLabel = findViewById(R.id.firmwareLabel)
        appStatusChip = findViewById(R.id.appStatusChip)
        sdValue = findViewById(R.id.sdValue)
        modeValue = findViewById(R.id.modeValue)
        batteryValue = findViewById(R.id.batteryValue)
        lastUpdated = findViewById(R.id.lastUpdated)
        photoButton = findViewById(R.id.photoButton)
        recordButton = findViewById(R.id.recordButton)
        recordLabel = findViewById(R.id.recordLabel)
        captureHint = findViewById(R.id.captureHint)
        mediaCount = findViewById(R.id.mediaCount)
        mediaContainer = findViewById(R.id.mediaContainer)
        emptyGallery = findViewById(R.id.emptyGallery)
        galleryProgress = findViewById(R.id.galleryProgress)
    }

    private fun applyInsets() {
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                bars.left,
                bars.top,
                bars.right,
                maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
    }

    private fun wireActions() {
        connectButton.setOnClickListener {
            val host = hostField.text.toString().trim().ifEmpty { CoreHolder.DEFAULT_HOST }
            val port = portField.text.toString().toIntOrNull() ?: CoreHolder.DEFAULT_PORT
            connect(host, port)
        }
        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener { showSettings() }
        findViewById<ImageButton>(R.id.refreshInfoButton).setOnClickListener {
            loadInfo(notify = true)
        }
        findViewById<ImageButton>(R.id.refreshMediaButton).setOnClickListener { loadMedia() }
        photoButton.setOnClickListener { capturePhoto() }
        recordButton.setOnClickListener { toggleRecording() }
    }

    // ---------------------------------------------------------------------
    // Connection
    // ---------------------------------------------------------------------

    private fun connect(host: String, port: Int, auto: Boolean = false) {
        if (connecting) {
            return
        }

        connecting = true
        connected = false
        connectButton.isEnabled = false
        connectProgress.visibility = View.VISIBLE
        connectStatus.text = getString(R.string.connecting)
        connectScreen.visibility = View.VISIBLE
        cameraScreen.visibility = View.GONE
        statusJob?.cancel()

        scope.launch {
            val result = ioResult {
                CoreHolder.connect(host, port, if (auto) 4L else 8L)
            }
            connecting = false
            connectButton.isEnabled = true
            connectProgress.visibility = View.GONE

            result.fold(
                onSuccess = {
                    prefs.edit()
                        .putString(KEY_HOST, host)
                        .putInt(KEY_PORT, port)
                        .apply()
                    connected = true
                    showCamera(host)
                    loadInfo()
                    loadMedia()
                    startStatusLoop()
                },
                onFailure = { error ->
                    connected = false
                    showConnect()
                    connectStatus.text = friendlyError(error)
                },
            )
        }
    }

    private fun showCamera(host: String) {
        connectScreen.visibility = View.GONE
        cameraScreen.visibility = View.VISIBLE
        statusDot.setBackgroundResource(R.drawable.bg_dot_online)
        connectionLabel.text = host
        photoButton.isEnabled = true
        recordButton.isEnabled = true
    }

    private fun showConnect() {
        cameraScreen.visibility = View.GONE
        connectScreen.visibility = View.VISIBLE
        statusDot.setBackgroundResource(R.drawable.bg_dot_offline)
        connectionLabel.text = getString(R.string.disconnected)
    }

    private fun disconnect() {
        val wasRecording = recording
        connected = false
        statusJob?.cancel()
        stopRecordingUi()
        media = emptyList()
        renderGallery()
        showConnect()
        connectStatus.text = getString(R.string.disconnected)

        scope.launch {
            if (wasRecording) {
                ioResult { CoreHolder.require().stopRecording() }
            }
            ioResult { CoreHolder.disconnect() }
        }
    }

    // ---------------------------------------------------------------------
    // Status
    // ---------------------------------------------------------------------

    private fun startStatusLoop() {
        statusJob?.cancel()
        statusJob = scope.launch {
            while (isActive && connected) {
                delay(30_000)
                if (!connected) {
                    break
                }
                ioResult { CoreHolder.require().info() }
                    .onSuccess { renderInfo(it) }
            }
        }
    }

    private fun loadInfo(notify: Boolean = false) {
        if (!connected) {
            return
        }
        if (notify) {
            lastUpdated.text = getString(R.string.refreshing)
        }

        scope.launch {
            val result = ioResult { CoreHolder.require().info() }
            result.fold(
                onSuccess = { renderInfo(it) },
                onFailure = {
                    if (notify) {
                        lastUpdated.text = friendlyError(it)
                    }
                },
            )
        }
    }

    private fun renderInfo(info: CameraInfo) {
        if (!connected) {
            return
        }

        modelLabel.text = info.model.ifBlank { getString(R.string.app_name) }
        firmwareLabel.text = info.firmware.ifBlank { info.host }
        sdValue.text = if (info.sdTotalBytes == 0UL) {
            "—"
        } else {
            humanSize(info.sdFreeBytes)
        }
        modeValue.text = info.systemMode
            .replaceFirstChar { it.titlecase(Locale.US) }
            .ifEmpty { "—" }
        batteryValue.text = info.battery
            .takeUnless { it.isBlank() || it == "-" }
            ?: "—"
        lastUpdated.text = getString(R.string.updated_just_now)

        if (recording) {
            appStatusChip.text = "REC"
            appStatusChip.setTextColor(getColor(R.color.brand))
        } else {
            appStatusChip.text = info.appStatus.ifBlank { "idle" }.uppercase(Locale.US)
            appStatusChip.setTextColor(getColor(R.color.text_secondary))
        }
    }

    // ---------------------------------------------------------------------
    // Capture
    // ---------------------------------------------------------------------

    private fun capturePhoto() {
        if (!connected || captureBusy || recording) {
            return
        }

        captureBusy = true
        photoButton.isEnabled = false
        setCaptureHint(getString(R.string.capturing))

        scope.launch {
            val result = ioResult { CoreHolder.require().takePhoto("normal", "off") }
            if (result.isFailure) {
                captureBusy = false
                photoButton.isEnabled = true
                setCaptureHint(
                    "Photo failed: ${friendlyError(result.exceptionOrNull())}",
                    error = true,
                )
                return@launch
            }

            val before = media.firstOrNull()?.name
            var updated: List<MediaItem>? = null
            for (attempt in 0 until 8) {
                delay(800)
                if (!connected) {
                    break
                }
                val listed = ioResult { CoreHolder.require().listMedia(60u) }.getOrNull()
                    ?: continue
                if (listed.firstOrNull()?.name != before) {
                    updated = listed
                    break
                }
            }

            if (updated != null) {
                media = updated
                renderGallery()
                setCaptureHint(getString(R.string.photo_saved))
            } else {
                setCaptureHint(getString(R.string.photo_saved))
                loadMedia()
            }

            captureBusy = false
            photoButton.isEnabled = connected
            loadInfo()
        }
    }

    private fun toggleRecording() {
        if (!connected || captureBusy) {
            return
        }

        recordButton.isEnabled = false
        if (!recording) {
            photoButton.isEnabled = false
            scope.launch {
                val result = ioResult { CoreHolder.require().startRecording() }
                recordButton.isEnabled = true
                result.fold(
                    onSuccess = {
                        recording = true
                        recordStartedAt = SystemClock.elapsedRealtime()
                        recordButton.setImageResource(R.drawable.ic_stop)
                        recordLabel.text = getString(R.string.stop)
                        recordLabel.setTextColor(getColor(R.color.brand))
                        photoButton.isEnabled = false
                        appStatusChip.text = "REC"
                        appStatusChip.setTextColor(getColor(R.color.brand))
                        setCaptureHint(getString(R.string.recording))
                        startRecordTicker()
                    },
                    onFailure = {
                        photoButton.isEnabled = connected
                        setCaptureHint(
                            "Recording failed: ${friendlyError(it)}",
                            error = true,
                        )
                    },
                )
            }
        } else {
            scope.launch {
                val before = media.firstOrNull()?.name
                val result = ioResult { CoreHolder.require().stopRecording() }
                recordButton.isEnabled = true
                result.fold(
                    onSuccess = {
                        stopRecordingUi()
                        setCaptureHint(getString(R.string.saving_clip))
                        val updated = awaitNewMedia(before, attempts = 10, delayMs = 700)
                        if (updated != null) {
                            media = updated
                            renderGallery()
                        }
                        setCaptureHint(getString(R.string.clip_saved))
                        loadInfo()
                    },
                    onFailure = {
                        setCaptureHint(
                            "Stop failed: ${friendlyError(it)}",
                            error = true,
                        )
                    },
                )
            }
        }
    }

    private fun startRecordTicker() {
        recordTicker?.cancel()
        recordTicker = scope.launch {
            while (isActive) {
                val seconds = ((SystemClock.elapsedRealtime() - recordStartedAt) / 1000)
                    .coerceAtLeast(0)
                recordLabel.text = "${getString(R.string.stop)} ${formatDuration(seconds)}"
                delay(1000)
            }
        }
    }

    private fun stopRecordingUi() {
        recording = false
        recordTicker?.cancel()
        recordTicker = null
        recordButton.setImageResource(R.drawable.ic_record)
        recordLabel.text = getString(R.string.record)
        recordLabel.setTextColor(getColor(R.color.brand))
        recordButton.isEnabled = connected
        photoButton.isEnabled = connected
        appStatusChip.text = "IDLE"
        appStatusChip.setTextColor(getColor(R.color.text_secondary))
    }

    private suspend fun awaitNewMedia(
        before: String?,
        attempts: Int,
        delayMs: Long,
    ): List<MediaItem>? {
        for (attempt in 0 until attempts) {
            delay(delayMs)
            if (!connected) {
                return null
            }
            val listed = ioResult { CoreHolder.require().listMedia(60u) }.getOrNull()
                ?: continue
            if (listed.firstOrNull()?.name != before) {
                return listed
            }
        }
        return null
    }

    // ---------------------------------------------------------------------
    // Gallery
    // ---------------------------------------------------------------------

    private fun loadMedia() {
        if (!connected || loadingMedia) {
            return
        }

        loadingMedia = true
        galleryProgress.visibility = View.VISIBLE

        scope.launch {
            val result = ioResult { CoreHolder.require().listMedia(60u) }
            loadingMedia = false
            galleryProgress.visibility = View.GONE
            result.fold(
                onSuccess = {
                    media = it
                    renderGallery()
                },
                onFailure = {
                    showToast("Gallery: ${friendlyError(it)}")
                },
            )
        }
    }

    private fun renderGallery() {
        mediaCount.text = media.size.toString()
        mediaContainer.removeAllViews()
        emptyGallery.visibility = if (media.isEmpty()) View.VISIBLE else View.GONE

        if (media.isEmpty()) {
            return
        }

        val columns = 3
        val spacing = dp(4)
        val available = resources.displayMetrics.widthPixels - dp(32)
        val tileSize = (available - spacing * (columns - 1)) / columns

        var index = 0
        while (index < media.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0 until columns) {
                val position = index + column
                if (position < media.size) {
                    val tile = layoutInflater.inflate(R.layout.item_media, row, false)
                    bindTile(tile, media[position])
                    row.addView(
                        tile,
                        LinearLayout.LayoutParams(tileSize, tileSize).apply {
                            if (column < columns - 1) {
                                marginEnd = spacing
                            }
                        },
                    )
                } else {
                    row.addView(
                        View(this),
                        LinearLayout.LayoutParams(tileSize, tileSize).apply {
                            if (column < columns - 1) {
                                marginEnd = spacing
                            }
                        },
                    )
                }
            }
            mediaContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    tileSize,
                ).apply { bottomMargin = spacing },
            )
            index += columns
        }
    }

    private fun bindTile(tile: View, item: MediaItem) {
        val image = tile.findViewById<ImageView>(R.id.tileImage)
        val name = tile.findViewById<TextView>(R.id.tileName)
        val badge = tile.findViewById<ImageView>(R.id.tileVideoBadge)

        name.text = item.name
        badge.visibility = if (item.kind == "video") View.VISIBLE else View.GONE
        image.contentDescription = item.name
        thumbnailLoader.load(item.thumbnailUrl, image, 512)

        tile.setOnClickListener { showDetail(item) }
    }

    private fun showDetail(item: MediaItem) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_media, null)
        dialog.setContentView(view)

        val image = view.findViewById<ImageView>(R.id.detailImage)
        val progress = view.findViewById<ProgressBar>(R.id.detailProgress)
        val playBadge = view.findViewById<ImageView>(R.id.detailPlayBadge)
        val status = view.findViewById<TextView>(R.id.detailStatus)
        val openButton = view.findViewById<Button>(R.id.detailOpen)
        val downloadButton = view.findViewById<Button>(R.id.detailDownload)
        val closeButton = view.findViewById<Button>(R.id.detailClose)

        view.findViewById<TextView>(R.id.detailName).text = item.name
        view.findViewById<TextView>(R.id.detailMeta).text = buildString {
            append(item.kind.uppercase(Locale.US))
            append("  ·  ")
            append(humanSize(item.size))
            if (item.date.isNotBlank()) {
                append("  ·  ")
                append(item.date)
            }
        }
        playBadge.visibility = if (item.kind == "video") View.VISIBLE else View.GONE

        progress.visibility = View.VISIBLE
        thumbnailLoader.load(item.screenUrl, image, 1400) { loaded ->
            progress.visibility = View.GONE
            if (!loaded) {
                status.text = getString(R.string.preview_unavailable)
                status.setTextColor(getColor(R.color.text_secondary))
            }
        }

        val mime = if (item.kind == "video") "video/mp4" else "image/jpeg"
        var saved: Uri? = null
        openButton.visibility = View.GONE
        openButton.setOnClickListener { saved?.let { openMedia(it, mime) } }
        closeButton.setOnClickListener { dialog.dismiss() }
        downloadButton.setOnClickListener {
            if (needsStoragePermission()) {
                pendingDownload = {
                    startDownload(item, dialog, status, downloadButton, openButton) {
                        saved = it
                    }
                }
                requestPermissions(
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_STORAGE,
                )
            } else {
                startDownload(item, dialog, status, downloadButton, openButton) {
                    saved = it
                }
            }
        }
        dialog.setOnDismissListener { pendingDownload = null }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun startDownload(
        item: MediaItem,
        dialog: Dialog,
        status: TextView,
        downloadButton: Button,
        openButton: Button,
        onSaved: (Uri) -> Unit,
    ) {
        if (!dialog.isShowing) {
            return
        }

        downloadButton.isEnabled = false
        status.setTextColor(getColor(R.color.accent))
        status.text = getString(R.string.downloading)

        scope.launch {
            val result = try {
                Result.success(downloadToLibrary(item))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }

            if (!dialog.isShowing) {
                return@launch
            }

            result.fold(
                onSuccess = { uri ->
                    onSaved(uri)
                    status.setTextColor(getColor(R.color.success))
                    status.text = getString(
                        if (item.kind == "video") {
                            R.string.saved_to_movies
                        } else {
                            R.string.saved_to_dcim
                        },
                    )
                    openButton.visibility = View.VISIBLE
                    downloadButton.isEnabled = true
                },
                onFailure = { error ->
                    status.setTextColor(getColor(R.color.brand))
                    status.text = "Download failed: ${friendlyError(error)}"
                    downloadButton.isEnabled = true
                },
            )
        }
    }

    private suspend fun downloadToLibrary(item: MediaItem): Uri = withContext(Dispatchers.IO) {
        val name = item.name.substringAfterLast('/')
        val temp = File(cacheDir, "download_${System.currentTimeMillis()}_$name")
        try {
            CoreHolder.require().download(item.path, temp.absolutePath)
            MediaSaver.save(this@MainActivity, item, temp)
        } finally {
            temp.delete()
        }
    }

    private fun needsStoragePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED

    private fun openMedia(uri: Uri, mime: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
        } catch (_: ActivityNotFoundException) {
            showToast(getString(R.string.no_app_for_file))
        }
    }

    // ---------------------------------------------------------------------
    // Camera connection dialog
    // ---------------------------------------------------------------------

    private fun showSettings() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_connection, null)
        dialog.setContentView(view)

        val host = view.findViewById<EditText>(R.id.settingHost)
        val port = view.findViewById<EditText>(R.id.settingPort)
        host.setText(hostField.text)
        port.setText(portField.text)

        view.findViewById<Button>(R.id.settingsCancel).setOnClickListener {
            dialog.dismiss()
        }
        view.findViewById<Button>(R.id.settingsDisconnect).setOnClickListener {
            dialog.dismiss()
            disconnect()
        }
        view.findViewById<Button>(R.id.settingsApply).setOnClickListener {
            val newHost = host.text.toString().trim().ifEmpty { CoreHolder.DEFAULT_HOST }
            val newPort = port.text.toString().toIntOrNull() ?: CoreHolder.DEFAULT_PORT
            hostField.setText(newHost)
            portField.setText(newPort.toString())
            dialog.dismiss()
            connect(newHost, newPort)
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun setCaptureHint(text: String, error: Boolean = false) {
        captureHint.text = text
        captureHint.setTextColor(
            getColor(if (error) R.color.brand else R.color.text_secondary),
        )
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun friendlyError(error: Throwable?): String {
        val text = when (error) {
            is CameraException.Camera -> error.reason
            else -> error?.message
        }?.takeIf { it.isNotBlank() }
            ?: error?.javaClass?.simpleName
            ?: "Unknown error"
        val lower = text.lowercase(Locale.US)
        return when {
            lower.contains("timed out") ||
                lower.contains("timeout") ||
                lower.contains("read timed out") -> getString(R.string.camera_offline)

            lower.contains("unreachable") || lower.contains("no route") ->
                getString(R.string.camera_unreachable)

            lower.contains("refused") -> getString(R.string.camera_refused)
            else -> text
        }
    }

    private suspend fun <T> ioResult(block: () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
        }

    private fun formatDuration(seconds: Long): String =
        String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)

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
            String.format(Locale.US, "%.1f %s", value, units[unit])
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val PREFS = "yi-cam"
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val REQUEST_STORAGE = 42
    }
}
