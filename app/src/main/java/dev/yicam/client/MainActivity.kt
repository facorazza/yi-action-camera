package dev.yicam.client

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Patterns
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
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

    // Connection screen
    private lateinit var connectScreen: View
    private lateinit var mainScreen: View
    private lateinit var hostField: EditText
    private lateinit var portField: EditText
    private lateinit var connectButton: Button
    private lateinit var connectStatus: TextView
    private lateinit var connectProgress: ProgressBar
    private lateinit var networkStatus: TextView
    private lateinit var autoConnectCheck: CheckBox

    // Live screen
    private lateinit var liveScreen: View
    private lateinit var statusDot: View
    private lateinit var liveConnectionLabel: TextView
    private lateinit var liveBatteryChip: TextView
    private lateinit var liveStateChip: TextView
    private lateinit var liveSdValue: TextView
    private lateinit var liveStream: VideoView
    private lateinit var streamPlaceholder: View
    private lateinit var streamStatus: TextView
    private lateinit var openStreamButton: Button
    private lateinit var modePhotoButton: Button
    private lateinit var modeVideoButton: Button
    private lateinit var actionButton: ImageButton
    private lateinit var actionLabel: TextView
    private lateinit var captureHint: TextView

    // Gallery screen
    private lateinit var galleryScreen: View
    private lateinit var galleryCount: TextView
    private lateinit var galleryHint: TextView
    private lateinit var selectionBar: View
    private lateinit var selectionCount: TextView
    private lateinit var selectAllButton: Button
    private lateinit var mediaContainer: LinearLayout
    private lateinit var emptyGallery: View
    private lateinit var galleryProgress: ProgressBar
    private lateinit var galleryActions: View
    private lateinit var shareButton: LinearLayout
    private lateinit var deleteButton: LinearLayout

    // Settings screen
    private lateinit var settingsScreen: View
    private lateinit var settingHost: EditText
    private lateinit var settingPort: EditText
    private lateinit var wifiSsid: EditText
    private lateinit var wifiPassword: EditText
    private lateinit var wifiApply: Button
    private lateinit var clockStatus: TextView
    private lateinit var clockSyncButton: Button
    private lateinit var infoModel: TextView
    private lateinit var infoFirmware: TextView
    private lateinit var infoSerial: TextView
    private lateinit var infoBattery: TextView
    private lateinit var infoStorage: TextView

    // Bottom navigation
    private lateinit var navLive: View
    private lateinit var navGallery: View
    private lateinit var navSettings: View
    private lateinit var navLiveIcon: ImageView
    private lateinit var navGalleryIcon: ImageView
    private lateinit var navSettingsIcon: ImageView
    private lateinit var navLiveLabel: TextView
    private lateinit var navGalleryLabel: TextView
    private lateinit var navSettingsLabel: TextView

    private var media: List<MediaItem> = emptyList()
    private val selectedPaths = linkedSetOf<String>()
    private var connected = false
    private var connecting = false
    private var loadingMedia = false
    private var captureBusy = false
    private var modeBusy = false
    private var recording = false
    private var liveMode = MODE_PHOTO
    private var recordStartedAt = 0L
    private var recordTicker: Job? = null
    private var statusJob: Job? = null
    private var currentTab = TAB_LIVE
    private var connectedHost: String? = null
    private var streamPrepared = false
    private var pendingDownload: (() -> Unit)? = null
    private var wifiPrefilled = false
    private var clockSyncedAt: Long? = null
    private var cameraStateAdopted = false
    private var vpnWatchJob: Job? = null

    // Wi-Fi/auto-connect state
    private lateinit var connectivity: ConnectivityManager
    private var wifiAvailable = false
    private var autoConnectEnabled = true
    private var autoConnectSuppressed = false
    private var lastAutoAttemptAt = 0L
    private val wifiNetworks = CopyOnWriteArraySet<Network>()
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        thumbnailLoader = ThumbnailLoader(this)
        connectivity = getSystemService(ConnectivityManager::class.java)
        autoConnectEnabled = prefs.getBoolean(KEY_AUTO_CONNECT, true)

        bindViews()
        autoConnectCheck.isChecked = autoConnectEnabled
        applyInsets()
        wireActions()
        updateNav()
        updateActionUi()
        showClockStatus()
        registerWifiCallback()
        startVpnWatch()
        refreshWifiState()
        updateNetworkUi()

        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()
        findViewById<TextView>(R.id.aboutVersion).text =
            getString(R.string.version_label, version.ifBlank { "—" })

        val savedHost = prefs.getString(KEY_HOST, null)
        if (savedHost != null) {
            hostField.setText(savedHost)
            val savedPort = prefs.getInt(KEY_PORT, CoreHolder.DEFAULT_PORT)
            portField.setText(savedPort.toString())
            showConnect()
            // Only retry over Wi-Fi; a camera address on mobile data would
            // just burn the connect timeout.
            maybeAutoConnect()
        } else {
            hostField.setText(CoreHolder.DEFAULT_HOST)
            portField.setText(CoreHolder.DEFAULT_PORT.toString())
            showConnect()
        }
    }

    override fun onPause() {
        liveStream.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refreshWifiState()
        updateNetworkUi()
        updateStreamPlayback()
    }

    override fun onDestroy() {
        liveStream.stopPlayback()
        wifiCallback?.let { callback ->
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
        wifiCallback = null
        wifiNetworks.clear()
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
        mainScreen = findViewById(R.id.mainScreen)
        hostField = findViewById(R.id.hostField)
        portField = findViewById(R.id.portField)
        connectButton = findViewById(R.id.connectButton)
        connectStatus = findViewById(R.id.connectStatus)
        connectProgress = findViewById(R.id.connectProgress)
        networkStatus = findViewById(R.id.networkStatus)
        autoConnectCheck = findViewById(R.id.autoConnectCheck)

        liveScreen = findViewById(R.id.liveScreen)
        statusDot = findViewById(R.id.statusDot)
        liveConnectionLabel = findViewById(R.id.liveConnectionLabel)
        liveBatteryChip = findViewById(R.id.liveBatteryChip)
        liveStateChip = findViewById(R.id.liveStateChip)
        liveSdValue = findViewById(R.id.liveSdValue)
        liveStream = findViewById(R.id.liveStream)
        streamPlaceholder = findViewById(R.id.streamPlaceholder)
        streamStatus = findViewById(R.id.streamStatus)
        openStreamButton = findViewById(R.id.openStreamButton)
        modePhotoButton = findViewById(R.id.modePhotoButton)
        modeVideoButton = findViewById(R.id.modeVideoButton)
        actionButton = findViewById(R.id.actionButton)
        actionLabel = findViewById(R.id.actionLabel)
        captureHint = findViewById(R.id.captureHint)

        galleryScreen = findViewById(R.id.galleryScreen)
        galleryCount = findViewById(R.id.galleryCount)
        galleryHint = findViewById(R.id.galleryHint)
        selectionBar = findViewById(R.id.selectionBar)
        selectionCount = findViewById(R.id.selectionCount)
        selectAllButton = findViewById(R.id.selectAllButton)
        mediaContainer = findViewById(R.id.mediaContainer)
        emptyGallery = findViewById(R.id.emptyGallery)
        galleryProgress = findViewById(R.id.galleryProgress)
        galleryActions = findViewById(R.id.galleryActions)
        shareButton = findViewById(R.id.shareButton)
        deleteButton = findViewById(R.id.deleteButton)

        settingsScreen = findViewById(R.id.settingsScreen)
        settingHost = findViewById(R.id.settingHost)
        settingPort = findViewById(R.id.settingPort)
        wifiSsid = findViewById(R.id.wifiSsid)
        wifiPassword = findViewById(R.id.wifiPassword)
        wifiApply = findViewById(R.id.wifiApply)
        clockStatus = findViewById(R.id.clockStatus)
        clockSyncButton = findViewById(R.id.clockSyncButton)
        infoModel = findViewById(R.id.infoModel)
        infoFirmware = findViewById(R.id.infoFirmware)
        infoSerial = findViewById(R.id.infoSerial)
        infoBattery = findViewById(R.id.infoBattery)
        infoStorage = findViewById(R.id.infoStorage)

        navLive = findViewById(R.id.navLive)
        navGallery = findViewById(R.id.navGallery)
        navSettings = findViewById(R.id.navSettings)
        navLiveIcon = findViewById(R.id.navLiveIcon)
        navGalleryIcon = findViewById(R.id.navGalleryIcon)
        navSettingsIcon = findViewById(R.id.navSettingsIcon)
        navLiveLabel = findViewById(R.id.navLiveLabel)
        navGalleryLabel = findViewById(R.id.navGalleryLabel)
        navSettingsLabel = findViewById(R.id.navSettingsLabel)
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
            autoConnectSuppressed = false
            val host = hostField.text.toString().trim().ifEmpty { CoreHolder.DEFAULT_HOST }
            val port = portField.text.toString().toIntOrNull() ?: CoreHolder.DEFAULT_PORT
            connect(host, port)
        }
        findViewById<LinearLayout>(R.id.openWifiSettings).setOnClickListener { openWifiSettings() }
        hostField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            // The Wi-Fi hint compares this field with the current subnet.
            override fun afterTextChanged(s: Editable?) = updateNetworkUi()
        })
        autoConnectCheck.setOnCheckedChangeListener { _, checked ->
            autoConnectEnabled = checked
            prefs.edit().putBoolean(KEY_AUTO_CONNECT, checked).apply()
            if (checked) {
                autoConnectSuppressed = false
                maybeAutoConnect()
            }
        }
        findViewById<ImageButton>(R.id.refreshInfoButton).setOnClickListener {
            loadInfo(notify = true)
        }
        findViewById<ImageButton>(R.id.refreshMediaButton).setOnClickListener { loadMedia() }
        openStreamButton.setOnClickListener { openStream() }
        modePhotoButton.setOnClickListener { selectLiveMode(MODE_PHOTO) }
        modeVideoButton.setOnClickListener { selectLiveMode(MODE_VIDEO) }
        actionButton.setOnClickListener { onActionPressed() }

        navLive.setOnClickListener { selectTab(TAB_LIVE) }
        navGallery.setOnClickListener { selectTab(TAB_GALLERY) }
        navSettings.setOnClickListener { selectTab(TAB_SETTINGS) }

        selectAllButton.setOnClickListener { toggleSelectAll() }
        findViewById<Button>(R.id.cancelSelectionButton).setOnClickListener { exitSelection() }
        shareButton.setOnClickListener { shareItems(selectedItems()) }
        deleteButton.setOnClickListener { confirmDelete(selectedItems()) }

        findViewById<Button>(R.id.settingsReconnect).setOnClickListener {
            autoConnectSuppressed = false
            val host = settingHost.text.toString().trim().ifEmpty { CoreHolder.DEFAULT_HOST }
            val port = settingPort.text.toString().toIntOrNull() ?: CoreHolder.DEFAULT_PORT
            hostField.setText(host)
            portField.setText(port.toString())
            connect(host, port)
        }
        findViewById<Button>(R.id.settingsDisconnect).setOnClickListener { disconnect() }
        wifiApply.setOnClickListener { confirmWifiUpdate() }
        clockSyncButton.setOnClickListener { syncClock(manual = true) }
    }

    // ---------------------------------------------------------------------
    // Tabs
    // ---------------------------------------------------------------------

    private fun selectTab(tab: Int) {
        currentTab = tab
        liveScreen.visibility = if (tab == TAB_LIVE) View.VISIBLE else View.GONE
        galleryScreen.visibility = if (tab == TAB_GALLERY) View.VISIBLE else View.GONE
        settingsScreen.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        updateNav()

        if (tab == TAB_GALLERY && media.isEmpty() && connected && !loadingMedia) {
            loadMedia()
        }
        if (tab == TAB_SETTINGS) {
            settingHost.setText(hostField.text)
            settingPort.setText(portField.text)
            showClockStatus()
        }
        updateStreamPlayback()
    }

    private fun updateNav() {
        styleNav(navLive, navLiveIcon, navLiveLabel, currentTab == TAB_LIVE)
        styleNav(navGallery, navGalleryIcon, navGalleryLabel, currentTab == TAB_GALLERY)
        styleNav(navSettings, navSettingsIcon, navSettingsLabel, currentTab == TAB_SETTINGS)
    }

    private fun styleNav(item: View, icon: ImageView, label: TextView, selected: Boolean) {
        item.setBackgroundResource(if (selected) R.drawable.bg_nav_active else 0)
        val color = getColor(if (selected) R.color.brand else R.color.text_tertiary)
        icon.setColorFilter(color)
        label.setTextColor(color)
        label.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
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
        mainScreen.visibility = View.GONE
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
                    showMain(host)
                    selectTab(TAB_LIVE)
                    wifiPrefilled = false
                    cameraStateAdopted = false
                    loadInfo()
                    loadMedia()
                    startStatusLoop()
                    syncClock(manual = false)
                },
                onFailure = { error ->
                    connected = false
                    showConnect()
                    val failure = StringBuilder(friendlyError(error))
                    if (isVpnActive()) {
                        failure.append('\n').append(getString(R.string.network_vpn_warning))
                    }
                    connectStatus.text = failure.toString()
                },
            )
        }
    }

    private fun showMain(host: String) {
        connectScreen.visibility = View.GONE
        mainScreen.visibility = View.VISIBLE
        statusDot.setBackgroundResource(R.drawable.bg_dot_online)
        liveConnectionLabel.text = getString(R.string.connected)
        connectedHost = host
        actionButton.isEnabled = true
        startLiveStream(host)
    }

    private fun showConnect() {
        mainScreen.visibility = View.GONE
        connectScreen.visibility = View.VISIBLE
        statusDot.setBackgroundResource(R.drawable.bg_dot_offline)
        liveConnectionLabel.text = getString(R.string.disconnected)
        connectedHost = null
        stopLiveStream()
        updateNetworkUi()
    }

    private fun disconnect() {
        val wasRecording = recording
        autoConnectSuppressed = true
        connected = false
        statusJob?.cancel()
        stopRecordingUi()
        exitSelection()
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

    private fun cameraRebooting() {
        connected = false
        statusJob?.cancel()
        stopRecordingUi()
        exitSelection()
        media = emptyList()
        renderGallery()
        showConnect()
        connectStatus.text = getString(R.string.wifi_updated)
        scope.launch(Dispatchers.IO) { CoreHolder.disconnect() }
    }

    // ---------------------------------------------------------------------
    // Live stream
    // ---------------------------------------------------------------------

    private fun startLiveStream(host: String) {
        streamPrepared = false
        streamPlaceholder.visibility = View.VISIBLE
        streamStatus.text = getString(R.string.stream_starting)
        openStreamButton.visibility = View.GONE

        liveStream.setOnPreparedListener { player ->
            streamPrepared = true
            player.isLooping = true
            streamPlaceholder.visibility = View.GONE
            updateStreamPlayback()
        }
        liveStream.setOnErrorListener { _, _, _ ->
            streamPrepared = false
            streamPlaceholder.visibility = View.VISIBLE
            streamStatus.text = getString(R.string.stream_unavailable)
            openStreamButton.visibility = View.VISIBLE
            true
        }
        liveStream.setOnCompletionListener {
            updateStreamPlayback()
        }

        // The camera does not reliably start RTP after RTSP PLAY alone; the
        // official flow sends `259` (preview start) first.
        scope.launch {
            if (!connected || connectedHost != host) {
                return@launch
            }
            ioResult { CoreHolder.require().startPreview() }
            if (!connected || connectedHost != host) {
                return@launch
            }
            liveStream.setVideoURI(Uri.parse("rtsp://$host/live"))
            liveStream.requestFocus()
        }
    }

    private fun stopLiveStream() {
        streamPrepared = false
        liveStream.stopPlayback()
        streamPlaceholder.visibility = View.VISIBLE
        streamStatus.text = getString(R.string.stream_starting)
        openStreamButton.visibility = View.GONE
    }

    private fun updateStreamPlayback() {
        if (!connected || currentTab != TAB_LIVE || isFinishing || isDestroyed) {
            liveStream.pause()
            return
        }
        if (streamPrepared) {
            liveStream.start()
        }
    }

    // ---------------------------------------------------------------------
    // Wi-Fi and auto-connect
    // ---------------------------------------------------------------------

    private fun registerWifiCallback() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // VPN on/off must refresh the connection-screen warning too.
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (hasWifiTransport(network)) {
                    wifiNetworks.add(network)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    refreshWifiState()
                    updateNetworkUi()
                    maybeAutoConnect()
                }
            }

            override fun onLost(network: Network) {
                wifiNetworks.remove(network)
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    refreshWifiState()
                    updateNetworkUi()
                }
            }
        }
        wifiCallback = callback
        runCatching { connectivity.registerNetworkCallback(request, callback) }
    }

    private fun hasWifiTransport(network: Network): Boolean = runCatching {
        connectivity.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    private fun isVpnActive(): Boolean = runCatching {
        connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)

    /**
     * The network callback normally fires when a VPN appears or disappears,
     * but it can miss the transition; poll as a safety net so the warning
     * clears on its own when the user turns the VPN off.
     */
    private fun startVpnWatch() {
        vpnWatchJob?.cancel()
        vpnWatchJob = scope.launch {
            var last: Boolean? = null
            while (isActive) {
                val active = isVpnActive()
                if (last == null || active != last) {
                    last = active
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateNetworkUi()
                        }
                    }
                }
                delay(2_000)
            }
        }
    }

    private fun refreshWifiState() {
        val activeIsWifi = runCatching {
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
        wifiAvailable = wifiNetworks.isNotEmpty() || activeIsWifi
    }

    private fun updateNetworkUi() {
        if (!::networkStatus.isInitialized) {
            return
        }
        if (!wifiAvailable) {
            networkStatus.text = getString(R.string.network_wifi_off)
            networkStatus.setTextColor(getColor(R.color.accent))
            return
        }

        val host = cameraAddress()
        val onSubnet = cameraOnWifiSubnet(host)
        val message = when (onSubnet) {
            true -> getString(R.string.network_wifi_camera, host)
            false -> getString(R.string.network_wifi_wrong_camera, host)
            // A hostname or non-IPv4 address: the subnet cannot be checked, so
            // stay neutral instead of claiming the network is right.
            null -> getString(R.string.network_wifi_ready)
        }

        if (isVpnActive()) {
            // A VPN tunnel can hijack the route to the camera's subnet, so the
            // Wi-Fi verdict alone is not enough; warn instead of promising.
            networkStatus.text = "${getString(R.string.network_vpn_warning)}\n$message"
            networkStatus.setTextColor(getColor(R.color.accent))
            return
        }

        networkStatus.text = message
        networkStatus.setTextColor(
            getColor(if (onSubnet == true) R.color.success else R.color.text_secondary),
        )
    }

    /**
     * Reconnect to the last camera once the phone is on Wi-Fi *and* the saved
     * camera address belongs to that Wi-Fi subnet.
     *
     * Only a previously saved camera is retried, so a first launch on a home
     * network never sprays connection attempts at `192.168.42.1`. When the
     * subnet cannot be determined (for example a hostname), the attempt is
     * allowed and the normal connect error is shown.
     */
    private fun maybeAutoConnect() {
        if (autoConnectSuppressed) {
            return
        }
        val host = prefs.getString(KEY_HOST, null) ?: return
        val port = prefs.getInt(KEY_PORT, CoreHolder.DEFAULT_PORT)
        val now = SystemClock.elapsedRealtime()
        val allowed = AutoConnectPolicy.shouldAttempt(
            hasSavedCamera = true,
            autoConnectEnabled = autoConnectEnabled,
            wifiAvailable = wifiAvailable,
            cameraOnWifiNetwork = cameraOnWifiSubnet(host),
            connected = connected,
            connecting = connecting,
            lastAttemptAt = lastAutoAttemptAt.takeIf { it > 0 },
            now = now,
        )
        if (!allowed) {
            return
        }
        lastAutoAttemptAt = now
        connect(host, port, auto = true)
    }

    private fun cameraAddress(): String =
        hostField.text.toString().trim().ifEmpty {
            prefs.getString(KEY_HOST, CoreHolder.DEFAULT_HOST) ?: CoreHolder.DEFAULT_HOST
        }

    /**
     * Whether the camera address is in the prefix of a connected Wi-Fi link.
     *
     * Returns `null` when the host is not a literal IPv4 address, because
     * resolving a hostname on the UI thread would block and the answer would
     * not be trustworthy before connecting anyway.
     */
    private fun cameraOnWifiSubnet(host: String = cameraAddress()): Boolean? {
        if (!Patterns.IP_ADDRESS.matcher(host).matches()) {
            return null
        }
        val address = runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: return null
        if (address.address.size != 4) {
            return null
        }

        val candidates = wifiNetworks.toMutableSet()
        connectivity.activeNetwork?.let { active ->
            val caps = connectivity.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                candidates.add(active)
            }
        }

        return candidates.any { network ->
            val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
            link?.linkAddresses?.any { linkAddress ->
                sameSubnet(address, linkAddress.address, linkAddress.prefixLength)
            } == true
        }
    }

    private fun sameSubnet(address: InetAddress, iface: InetAddress, prefix: Int): Boolean {
        val left = address.address
        val right = iface.address
        if (left.size != 4 || right.size != 4 || prefix !in 0..32) {
            return false
        }
        val fullBytes = prefix / 8
        val remainder = prefix % 8
        for (index in 0 until fullBytes) {
            if (left[index] != right[index]) {
                return false
            }
        }
        if (remainder == 0) {
            return true
        }
        val mask = (0xFF shl (8 - remainder)) and 0xFF
        return (left[fullBytes].toInt() and mask) == (right[fullBytes].toInt() and mask)
    }

    private fun openWifiSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_WIFI_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // Try the older settings action next.
            }
        }
        showToast(getString(R.string.wifi_settings_failed))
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

        scope.launch {
            val result = ioResult { CoreHolder.require().info() }
            result.fold(
                onSuccess = { renderInfo(it) },
                onFailure = {
                    if (notify) {
                        showToast(friendlyError(it))
                    }
                },
            )
        }
    }

    private fun renderInfo(info: CameraInfo) {
        if (!connected) {
            return
        }

        val battery = validBattery(info.battery)
        val charging = info.charging
        val batteryText = battery?.let { "$it%" } ?: if (charging) "USB" else "—"
        applyBatteryChip(batteryText, charging)
        infoBattery.text = if (charging) {
            getString(R.string.battery_charging, batteryText)
        } else {
            batteryText
        }

        liveSdValue.text = if (info.sdTotalBytes == 0UL) {
            "—"
        } else {
            getString(R.string.storage_free, humanSize(info.sdFreeBytes))
        }

        infoModel.text = info.model.ifBlank { "—" }
        infoFirmware.text = if (info.firmware.isBlank()) {
            "—"
        } else {
            "${getString(R.string.firmware)}  ${info.firmware}"
        }
        infoSerial.text = if (info.serialNumber.isBlank()) {
            "—"
        } else {
            "${getString(R.string.serial_number)}  ${info.serialNumber}"
        }
        infoStorage.text = if (info.sdTotalBytes == 0UL) {
            "—"
        } else {
            humanSize(info.sdFreeBytes)
        }

        if (!wifiPrefilled && info.wifiSsid.isNotBlank() && wifiSsid.text.isBlank()) {
            wifiSsid.setText(info.wifiSsid)
            wifiPrefilled = true
        }

        if (!cameraStateAdopted) {
            cameraStateAdopted = true
            adoptCameraState(info)
        }

        if (recording) {
            liveStateChip.text = "REC"
            liveStateChip.setTextColor(getColor(R.color.brand))
        } else {
            liveStateChip.text = info.appStatus.ifBlank { "idle" }.uppercase(Locale.US)
            liveStateChip.setTextColor(getColor(R.color.text_secondary))
        }
    }

    /**
     * Adopt the camera's own mode/recording state once, right after a
     * (re)connect, so the UI does not claim photo mode while the camera is
     * actually recording video.
     */
    private fun adoptCameraState(info: CameraInfo) {
        val mode = when (info.systemMode.trim().lowercase(Locale.US)) {
            "record" -> MODE_VIDEO
            "capture" -> MODE_PHOTO
            else -> liveMode
        }
        liveMode = mode
        if (info.appStatus.contains("record", ignoreCase = true) && !recording) {
            recording = true
            recordStartedAt = SystemClock.elapsedRealtime()
            startRecordTicker()
        }
        updateActionUi()
    }

    // ---------------------------------------------------------------------
    // Live screen
    // ---------------------------------------------------------------------

    private fun selectLiveMode(mode: Int) {
        if (mode == liveMode || recording || captureBusy || modeBusy) {
            return
        }
        val previous = liveMode
        liveMode = mode
        updateActionUi()

        modeBusy = true
        modePhotoButton.isEnabled = false
        modeVideoButton.isEnabled = false
        actionButton.isEnabled = false
        setCaptureHint(getString(R.string.switching_mode))

        scope.launch {
            val result = ioResult {
                CoreHolder.require().setSystemMode(
                    if (mode == MODE_VIDEO) "record" else "capture",
                )
            }
            modeBusy = false
            modePhotoButton.isEnabled = connected && !recording
            modeVideoButton.isEnabled = connected && !recording
            result.fold(
                onSuccess = {
                    setCaptureHint(getString(R.string.ready))
                    loadInfo()
                },
                onFailure = {
                    liveMode = previous
                    updateActionUi()
                    setCaptureHint(
                        "Mode switch failed: ${friendlyError(it)}",
                        error = true,
                    )
                },
            )
        }
    }

    private fun onActionPressed() {
        if (liveMode == MODE_PHOTO) {
            capturePhoto()
        } else {
            toggleRecording()
        }
    }

    private fun updateActionUi() {
        val photo = liveMode == MODE_PHOTO
        modePhotoButton.setBackgroundResource(
            if (photo) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected,
        )
        modeVideoButton.setBackgroundResource(
            if (!photo) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected,
        )
        modePhotoButton.setTextColor(getColor(if (photo) R.color.text_primary else R.color.text_secondary))
        modeVideoButton.setTextColor(getColor(if (photo) R.color.text_secondary else R.color.text_primary))

        val modeEnabled = connected && !recording && !modeBusy
        modePhotoButton.isEnabled = modeEnabled
        modeVideoButton.isEnabled = modeEnabled

        when {
            recording -> {
                actionButton.setImageResource(R.drawable.ic_stop)
                actionButton.setBackgroundResource(R.drawable.bg_record)
                actionButton.imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.white))
                actionButton.contentDescription = getString(R.string.shutter_stop)
                actionButton.isEnabled = connected
            }

            photo -> {
                actionButton.setImageResource(R.drawable.ic_camera)
                actionButton.setBackgroundResource(R.drawable.bg_shutter)
                actionButton.imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.brand))
                actionButton.contentDescription = getString(R.string.shutter_photo)
                actionLabel.text = getString(R.string.shutter_photo)
                actionLabel.setTextColor(getColor(R.color.text_primary))
                actionButton.isEnabled = connected && !captureBusy && !modeBusy
            }

            else -> {
                actionButton.setImageResource(R.drawable.ic_record)
                actionButton.setBackgroundResource(R.drawable.bg_record)
                actionButton.imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.white))
                actionButton.contentDescription = getString(R.string.shutter_record)
                actionLabel.text = getString(R.string.shutter_record)
                actionLabel.setTextColor(getColor(R.color.brand))
                actionButton.isEnabled = connected && !captureBusy && !modeBusy
            }
        }
    }

    /**
     * Show the charge level, with a bolt and a success tint while the camera
     * reports USB power (`msg_id 13`, `type: "adapter"`).
     */
    private fun applyBatteryChip(text: String, charging: Boolean) {
        liveBatteryChip.text = text
        liveBatteryChip.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (charging) R.drawable.ic_battery_charging else R.drawable.ic_battery,
            0,
            0,
            0,
        )
        liveBatteryChip.setCompoundDrawableTintList(
            ColorStateList.valueOf(
                getColor(if (charging) R.color.success else R.color.text_secondary),
            ),
        )
    }

    private fun openStream() {
        val host = connectedHost ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse("rtsp://$host/live"), "video/*")
                },
            )
        } catch (_: ActivityNotFoundException) {
            showToast(getString(R.string.no_rtsp_app))
        }
    }

    // ---------------------------------------------------------------------
    // Capture
    // ---------------------------------------------------------------------

    private fun capturePhoto() {
        if (!connected || captureBusy || recording || modeBusy) {
            return
        }

        captureBusy = true
        actionButton.isEnabled = false
        setCaptureHint(getString(R.string.capturing))

        scope.launch {
            val result = ioResult { CoreHolder.require().takePhoto("normal", "off") }
            if (result.isFailure) {
                captureBusy = false
                updateActionUi()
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
            updateActionUi()
            loadInfo()
        }
    }

    private fun toggleRecording() {
        if (!connected || captureBusy || modeBusy) {
            return
        }

        captureBusy = true
        actionButton.isEnabled = false
        if (!recording) {
            scope.launch {
                val result = ioResult { CoreHolder.require().startRecording() }
                captureBusy = false
                result.fold(
                    onSuccess = {
                        recording = true
                        recordStartedAt = SystemClock.elapsedRealtime()
                        updateActionUi()
                        liveStateChip.text = "REC"
                        liveStateChip.setTextColor(getColor(R.color.brand))
                        setCaptureHint(getString(R.string.recording))
                        startRecordTicker()
                    },
                    onFailure = {
                        updateActionUi()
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
                captureBusy = false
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
                        updateActionUi()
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
                actionLabel.text = "${getString(R.string.stop)} ${formatDuration(seconds)}"
                delay(1000)
            }
        }
    }

    private fun stopRecordingUi() {
        recording = false
        captureBusy = false
        recordTicker?.cancel()
        recordTicker = null
        liveStateChip.text = "IDLE"
        liveStateChip.setTextColor(getColor(R.color.text_secondary))
        updateActionUi()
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
                    selectedPaths.retainAll(it.map(MediaItem::path).toSet())
                    renderGallery()
                },
                onFailure = {
                    showToast("Gallery: ${friendlyError(it)}")
                },
            )
        }
    }

    private fun renderGallery() {
        galleryCount.text = resources.getQuantityString(
            R.plurals.gallery_items,
            media.size,
            media.size,
        )
        mediaContainer.removeAllViews()
        emptyGallery.visibility = if (media.isEmpty()) View.VISIBLE else View.GONE
        galleryHint.visibility = if (media.isEmpty()) View.GONE else View.VISIBLE

        if (media.isEmpty()) {
            selectedPaths.clear()
            updateSelectionUi()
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

        updateSelectionUi()
    }

    private fun bindTile(tile: View, item: MediaItem) {
        val image = tile.findViewById<ImageView>(R.id.tileImage)
        val name = tile.findViewById<TextView>(R.id.tileName)
        val badge = tile.findViewById<ImageView>(R.id.tileVideoBadge)
        val scrim = tile.findViewById<View>(R.id.tileSelectionScrim)
        val check = tile.findViewById<ImageView>(R.id.tileCheck)

        name.text = item.name
        badge.visibility = if (item.kind == "video") View.VISIBLE else View.GONE
        image.contentDescription = item.name
        image.scaleType = ImageView.ScaleType.CENTER_CROP
        image.clearColorFilter()
        image.setPadding(0, 0, 0, 0)
        thumbnailLoader.load(item.thumbnailUrl, image, 512) { loaded ->
            if (!loaded) {
                image.setImageResource(
                    if (item.kind == "video") R.drawable.ic_play else R.drawable.ic_camera,
                )
                image.setPadding(dp(28), dp(28), dp(28), dp(28))
                image.scaleType = ImageView.ScaleType.CENTER
                image.imageTintList = android.content.res.ColorStateList.valueOf(
                    getColor(R.color.text_tertiary),
                )
            }
        }

        val selected = item.path in selectedPaths
        scrim.visibility = if (selected) View.VISIBLE else View.GONE
        check.visibility = if (selected) View.VISIBLE else View.GONE

        tile.setOnClickListener {
            if (selectedPaths.isNotEmpty()) {
                toggleSelection(item.path)
            } else {
                showDetail(item)
            }
        }
        tile.setOnLongClickListener {
            if (selectedPaths.isEmpty()) {
                toggleSelection(item.path)
            }
            true
        }
    }

    private fun toggleSelection(path: String) {
        if (!selectedPaths.remove(path)) {
            selectedPaths.add(path)
        }
        renderGallery()
    }

    private fun selectAll() {
        selectedPaths.clear()
        selectedPaths.addAll(media.map(MediaItem::path))
        renderGallery()
    }

    private fun toggleSelectAll() {
        if (selectedPaths.size == media.size) {
            exitSelection()
        } else {
            selectAll()
        }
    }

    private fun exitSelection() {
        selectedPaths.clear()
        if (!::selectionBar.isInitialized) {
            return
        }
        if (media.isEmpty()) {
            updateSelectionUi()
        } else {
            renderGallery()
        }
    }

    private fun updateSelectionUi() {
        val selecting = selectedPaths.isNotEmpty()
        selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        galleryActions.visibility = if (selecting) View.VISIBLE else View.GONE
        galleryHint.visibility = if (selecting || media.isEmpty()) View.GONE else View.VISIBLE
        selectAllButton.text = if (media.isNotEmpty() && selectedPaths.size == media.size) {
            getString(R.string.clear_selection)
        } else {
            getString(R.string.select_all)
        }
        selectionCount.text = getString(R.string.selected_count, selectedPaths.size)
    }

    private fun selectedItems(): List<MediaItem> =
        media.filter { it.path in selectedPaths }

    private fun confirmDelete(items: List<MediaItem>) {
        if (items.isEmpty()) {
            return
        }
        val message = if (items.size == 1) {
            getString(R.string.delete_message_one)
        } else {
            getString(R.string.delete_message, items.size)
        }
        confirm(
            title = getString(R.string.delete_title),
            message = message,
            action = getString(R.string.delete),
            onConfirm = { deleteItems(items) },
        )
    }

    private fun deleteItems(items: List<MediaItem>) {
        if (items.isEmpty() || !connected) {
            return
        }
        val progress = showProgress(getString(R.string.deleting))
        scope.launch {
            var deleted = 0
            var firstError: Throwable? = null
            for (item in items) {
                val result = ioResult { CoreHolder.require().deleteMedia(item.path) }
                result.fold(
                    onSuccess = { deleted++ },
                    onFailure = { if (firstError == null) firstError = it },
                )
            }
            dismissProgress(progress)
            exitSelection()
            loadMedia()
            loadInfo()

            if (firstError != null) {
                showToast(
                    getString(
                        R.string.delete_failed,
                        friendlyError(firstError),
                    ),
                )
            } else {
                showToast(getString(R.string.deleted_count, deleted))
            }
        }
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
        val shareButton = view.findViewById<Button>(R.id.detailShare)
        val deleteButton = view.findViewById<Button>(R.id.detailDelete)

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
        shareButton.setOnClickListener { shareItems(listOf(item)) }
        deleteButton.setOnClickListener {
            dialog.dismiss()
            confirmDelete(listOf(item))
        }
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

    // ---------------------------------------------------------------------
    // Share
    // ---------------------------------------------------------------------

    private fun shareItems(items: List<MediaItem>) {
        if (items.isEmpty() || !connected) {
            return
        }
        val progress = showProgress(getString(R.string.share_preparing))
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(prepareShare(items))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Result.failure(error)
                }
            }
            dismissProgress(progress)
            result.fold(
                onSuccess = { launchShare(it) },
                onFailure = {
                    showToast(getString(R.string.share_failed, friendlyError(it)))
                },
            )
        }
    }

    private fun prepareShare(items: List<MediaItem>): List<Pair<Uri, String>> {
        val directory = File(cacheDir, "share").apply {
            deleteRecursively()
            mkdirs()
        }
        val authority = "$packageName.files"
        return items.mapIndexed { index, item ->
            val name = item.name.substringAfterLast('/').ifBlank { "media_$index" }
            val temp = File(directory, "$index-$name")
            CoreHolder.require().download(item.path, temp.absolutePath)
            val uri = FileProvider.getUriForFile(this, authority, temp)
            uri to (if (item.kind == "video") "video/mp4" else "image/jpeg")
        }
    }

    private fun launchShare(files: List<Pair<Uri, String>>) {
        if (files.isEmpty()) {
            return
        }
        val mime = files.map { it.second }.distinct().singleOrNull() ?: "*/*"
        val uris = ArrayList(files.map { it.first })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newUri(contentResolver, "media", uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }

        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share)))
        } catch (_: ActivityNotFoundException) {
            showToast(getString(R.string.no_app_for_share))
        }
    }

    // ---------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------

    private fun confirmWifiUpdate() {
        val ssid = wifiSsid.text.toString().trim()
        val password = wifiPassword.text.toString()
        if (ssid.isEmpty() || password.isEmpty()) {
            showToast(getString(R.string.wifi_values_required))
            return
        }
        if (ssid.contains(',') || password.contains(',') ||
            ssid.contains('\n') || password.contains('\n')
        ) {
            showToast(getString(R.string.wifi_values_required))
            return
        }

        confirm(
            title = getString(R.string.wifi_confirm_title),
            message = getString(R.string.wifi_confirm_message),
            action = getString(R.string.wifi_apply),
            onConfirm = { applyWifi(ssid, password) },
        )
    }

    private fun applyWifi(ssid: String, password: String) {
        if (!connected) {
            return
        }
        wifiApply.isEnabled = false
        val progress = showProgress(getString(R.string.wifi_applying))
        scope.launch {
            val result = ioResult {
                CoreHolder.require().setWifiCredentials(ssid, password)
            }
            dismissProgress(progress)
            wifiApply.isEnabled = connected
            result.fold(
                onSuccess = {
                    wifiPassword.setText("")
                    cameraRebooting()
                },
                onFailure = {
                    showToast(getString(R.string.wifi_failed, friendlyError(it)))
                },
            )
        }
    }

    private fun syncClock(manual: Boolean) {
        if (!connected) {
            return
        }
        val now = Date()
        val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        if (manual) {
            clockSyncButton.isEnabled = false
            showClockStatus(status = getString(R.string.clock_syncing))
        }
        scope.launch {
            val result = ioResult { CoreHolder.require().syncClock(formatted) }
            if (manual) {
                clockSyncButton.isEnabled = connected
            }
            result.fold(
                onSuccess = {
                    clockSyncedAt = now.time
                    showClockStatus()
                },
                onFailure = {
                    if (manual) {
                        showToast(getString(R.string.sync_failed, friendlyError(it)))
                    }
                },
            )
        }
    }

    private fun showClockStatus(status: String? = null) {
        if (!::clockStatus.isInitialized) {
            return
        }
        if (status != null) {
            clockStatus.text = status
            return
        }
        val synced = clockSyncedAt
        clockStatus.text = if (synced == null) {
            getString(R.string.clock_not_synced)
        } else {
            getString(
                R.string.clock_synced,
                SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(synced)),
            )
        }
    }

    // ---------------------------------------------------------------------
    // Dialogs
    // ---------------------------------------------------------------------

    private fun confirm(
        title: String,
        message: String,
        action: String,
        onConfirm: () -> Unit,
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null)
        dialog.setContentView(view)

        view.findViewById<TextView>(R.id.confirmTitle).text = title
        view.findViewById<TextView>(R.id.confirmMessage).text = message
        view.findViewById<Button>(R.id.confirmAction).apply {
            text = action
            setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }
        view.findViewById<Button>(R.id.confirmCancel).setOnClickListener { dialog.dismiss() }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.9f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun showProgress(message: String): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        view.findViewById<TextView>(R.id.progressMessage).text = message
        dialog.setContentView(view)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.72f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
        return dialog
    }

    private fun dismissProgress(dialog: Dialog) {
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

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

    private fun setCaptureHint(text: String, error: Boolean = false) {
        captureHint.text = text
        captureHint.setTextColor(
            getColor(if (error) R.color.brand else R.color.text_secondary),
        )
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun validBattery(raw: String): String? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in 0..100 }?.toString()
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

            lower.contains("rval=-21") -> getString(R.string.command_rejected)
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
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val REQUEST_STORAGE = 42

        const val MODE_PHOTO = 0
        const val MODE_VIDEO = 1

        const val TAB_LIVE = 0
        const val TAB_GALLERY = 1
        const val TAB_SETTINGS = 2
    }
}
