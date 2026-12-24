package app.cmuxpocket

import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo
import app.cmuxpocket.transport.ConnectionStatus
import app.cmuxpocket.ui.*
import app.cmuxpocket.needsme.locateNeedsMeSurface
import app.cmuxpocket.needsme.needsMeKeysToCancel
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import app.cmuxpocket.update.UpdateBanner
import app.cmuxpocket.update.UpdateEnv
import app.cmuxpocket.update.UpdateInstaller
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import app.cmuxpocket.chat.CreateDownloadDocument
import app.cmuxpocket.chat.DocumentSink
import app.cmuxpocket.chat.ui.ChatScreen
import app.cmuxpocket.chat.ui.ModeSwitch

class MainActivity : ComponentActivity() {

    private val viewModel: TerminalViewModel by viewModels()
    private val settingsManager by lazy { SettingsManager(this) }
    private var inPictureInPicture by mutableStateOf(false)
    /**
     * True only while this activity is the ordinary full-screen foreground app.
     *
     * Picture-in-picture and multi-window stay STARTED while the user is in
     * another app, so they must not suppress the completion notification.
     */
    private var normalForeground by mutableStateOf(false)
    /** Set when a completion needed a system notification but could not post one. */
    private var notificationBlock by mutableStateOf<NotificationDelivery?>(null)
    private val postedAlertKeys = mutableSetOf<String>()
    private var floatingWindowEnabled = false
    private var floatingWindowAutoEnter = true
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    // Where a chat download goes on Android 8 and 9. Owned here, not by ChatScreen: that is composed anew when the
    // layout turns or the tab changes, and the answer (with the document the picker already created) would be lost.
    private val createDownloadDocument = registerForActivityResult(CreateDownloadDocument()) { uri ->
        viewModel.chat.downloadPicked(uri?.let { DocumentSink(applicationContext.contentResolver, it) })
    }

    /**
     * Applies the in-app dictionary choice to every resource lookup in this activity. The stored
     * choice is read once in [CmuxPocketApp] so this never touches the keystore on the startup path.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.withAppLanguage(AppLanguageStore.current))
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSystemService(ConnectivityManager::class.java)
            .registerDefaultNetworkCallback(networkCallback, Handler(Looper.getMainLooper()))
        AgentCompletionNotifications.createChannels(this)
        requestNotificationPermissionIfNeeded()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                viewModel.agentSessionCompletions.collect { completion ->
                    // The foreground UI answers completions with a haptic pulse or an in-app
                    // capsule; a system notification on top of that would double the alert.
                    // Picture-in-picture and multi-window stay STARTED while the user is
                    // elsewhere, so they take the system notification path too.
                    if (normalForeground && !settingsManager.notifWhileForeground) return@collect
                    if (!settingsManager.isNotifEnabled(NotifKind.COMPLETION)) return@collect
                    val delivery = AgentCompletionNotifications.show(
                        this@MainActivity,
                        completion,
                        sessionNotificationLabel(completion, viewModel.workspaces.value)
                    )
                    if (delivery != NotificationDelivery.DELIVERED) {
                        notificationBlock = delivery
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                viewModel.needsMeAlerts.collect { alert ->
                    needsMeKeysToCancel(postedAlertKeys, alert.live).forEach {
                        NeedsMeAlertNotifications.cancel(this@MainActivity, it)
                        postedAlertKeys.remove(it)
                    }
                    // The drawer badge already shows these while the app is on screen.
                    if (normalForeground && !settingsManager.notifWhileForeground) return@collect
                    for ((key, item) in alert.fresh) {
                        val kind = needsMeNotifKind(item.category, settingsManager::isNotifEnabled) ?: continue
                        val target = item.surfaceId?.takeIf { item.clickable }
                            ?.let { locateNeedsMeSurface(viewModel.workspaces.value, it) }
                        val delivery = NeedsMeAlertNotifications.show(this@MainActivity, kind, key, item, target)
                        if (delivery == NotificationDelivery.DELIVERED) postedAlertKeys.add(key)
                        else notificationBlock = delivery
                    }
                }
            }
        }
        val updatesDir = java.io.File(cacheDir, "updates")
        val updatePrefs = getSharedPreferences("gateway_update", MODE_PRIVATE)
        UpdateInstaller.onFailure = { viewModel.update.onInstallFailed(it) }
        viewModel.update.env = UpdateEnv(
            updatesDir = updatesDir,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            lastCheckMs = { updatePrefs.getLong("last_check", 0L) },
            setLastCheckMs = { updatePrefs.edit().putLong("last_check", it).apply() },
            // applicationContext: the ViewModel outlives this activity across rotations.
            canInstall = { UpdateInstaller.canInstall(applicationContext) },
            openInstallPermissionSettings = { UpdateInstaller.openPermissionSettings(applicationContext) },
            install = { UpdateInstaller.install(applicationContext, it) },
        )
        viewModel.attachmentReader = { uri -> applicationContext.contentResolver.openInputStream(uri) }
        handleDeepLinkIntent(intent)
        handleNotificationIntent(intent)
        syncFloatingWindowSettings()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                viewModel.activeSurface.collect { updatePictureInPictureParams() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.chat.downloadPlaces.collect { place ->
                    runCatching { createDownloadDocument.launch(place) }.onFailure {
                        viewModel.chat.downloadPicked(null)
                        Toast.makeText(this@MainActivity, R.string.chat_download_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                viewModel.onAppForegrounded()
            }
        })
        setContent {
            CmuxAppRoot(
                viewModel = viewModel,
                isInPictureInPicture = inPictureInPicture,
                isNormalForeground = normalForeground,
                notificationBlock = notificationBlock,
                onEnterFloatingWindow = ::enterFloatingWindow,
                onFloatingWindowSettingsChanged = ::onFloatingWindowSettingsChanged,
                onOpenNotificationSettings = ::openNotificationSettings,
                onDismissNotificationBlock = { notificationBlock = null }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.update.onResumed()
        syncFloatingWindowSettings()
        updatePictureInPictureParams()
        refreshForegroundMode()
        clearResolvedNotificationBlock()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private val tracker = NetworkTracker()

        override fun onAvailable(network: Network) = viewModel.onNetworkAction(tracker.onAvailable(network))

        override fun onLost(network: Network) = viewModel.onNetworkAction(tracker.onLost(network))

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val transports = listOf(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET,
            ).filter { caps.hasTransport(it) }.sumOf { 1 shl it }
            viewModel.onNetworkAction(tracker.onTransports(transports))
        }
    }

    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        super.onDestroy()
    }

    override fun onStart() {
        // Before super: its ON_START observer reconnects, and the backoff depends on being in the foreground.
        viewModel.setChatForeground(true)
        super.onStart()
        // Every return, not once: the system stops the service after its background time limit.
        ContextCompat.startForegroundService(this, Intent(this, ConnectionKeepAliveService::class.java))
        refreshForegroundMode()
    }

    override fun onPause() {
        super.onPause()
        refreshForegroundMode()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        refreshForegroundMode()
    }

    /**
     * Recomputes the routing flag shared by both completion paths: only the
     * ordinary full-screen foreground keeps the in-app feedback.
     */
    private fun refreshForegroundMode() {
        normalForeground = usesInAppCompletionFeedback(
            isStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
            isInPictureInPicture = isInPictureInPictureMode,
            isInMultiWindow = isInMultiWindowMode,
        )
    }

    /** Drops a stale "notifications blocked" banner once delivery works again. */
    private fun clearResolvedNotificationBlock() {
        if (notificationBlock != null && AgentCompletionNotifications.blockedReason(this) == null) {
            notificationBlock = null
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
            .onFailure { Log.w("MainActivity", "Unable to open notification settings", it) }
    }

    override fun onUserLeaveHint() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            floatingWindowEnabled && floatingWindowAutoEnter
        ) {
            enterFloatingWindow()
        }
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        val recoverConnection = shouldRecoverConnectionOnPictureInPictureExit(
            wasInPictureInPicture = inPictureInPicture,
            isInPictureInPicture = isInPictureInPictureMode,
        )
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPictureInPicture = isInPictureInPictureMode
        refreshForegroundMode()
        // Dismissing the floating window also ends picture-in-picture, but the activity is already stopped.
        if (recoverConnection && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.onAppForegrounded()
    }

    private fun syncFloatingWindowSettings() {
        floatingWindowEnabled = settingsManager.floatingWindowEnabled
        floatingWindowAutoEnter = settingsManager.floatingWindowAutoEnter
    }

    private fun onFloatingWindowSettingsChanged() {
        syncFloatingWindowSettings()
        updatePictureInPictureParams()
    }

    private fun enterFloatingWindow() {
        if (isInPictureInPictureMode) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (viewModel.activeSurface.value == null) {
            Toast.makeText(this, getString(R.string.floating_window_no_surface), Toast.LENGTH_SHORT).show()
            return
        }
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        try {
            enterPictureInPictureMode(buildPictureInPictureParams())
        } catch (error: IllegalStateException) {
            Log.w("MainActivity", "Unable to enter picture-in-picture", error)
        }
    }

    private fun buildPictureInPictureParams(): PictureInPictureParams {
        val ratio = settingsManager.pipAspectRatio
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(
                floatingWindowEnabled &&
                    floatingWindowAutoEnter &&
                    viewModel.activeSurface.value != null
            )
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updatePictureInPictureParams() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        runCatching { setPictureInPictureParams(buildPictureInPictureParams()) }
            .onFailure { Log.w("MainActivity", "Unable to update picture-in-picture params", it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
        handleDeepLinkIntent(intent)
    }

    /**
     * A backgrounded phone must not keep the shared terminal narrow. The report
     * is cleared explicitly; if the process dies first, the Gateway stops
     * renewing and cmux expires the report on its own.
     */
    override fun onStop() {
        viewModel.releaseAllPhoneWidths()
        viewModel.setChatForeground(false)
        super.onStop()
        refreshForegroundMode()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val surfaceId = intent?.getStringExtra(AgentCompletionNotifications.extraSurfaceId) ?: return
        val workspaceId = intent.getStringExtra(AgentCompletionNotifications.extraWorkspaceId)
        android.util.Log.d("CmuxPocket", "Notification tap → workspace=$workspaceId surface=$surfaceId")
        viewModel.navigateToSurface(workspaceId, surfaceId, chat = true)
        intent.removeExtra(AgentCompletionNotifications.extraSurfaceId)
        intent.removeExtra(AgentCompletionNotifications.extraWorkspaceId)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme?.equals("cmux-pocket", ignoreCase = true) == true) {
            viewModel.setPendingImportUri(uri.toString())
            intent.data = null
        }
    }
}

@Composable
fun CmuxAppRoot(
    viewModel: TerminalViewModel,
    isInPictureInPicture: Boolean,
    isNormalForeground: Boolean,
    notificationBlock: NotificationDelivery?,
    onEnterFloatingWindow: () -> Unit,
    onFloatingWindowSettingsChanged: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onDismissNotificationBlock: () -> Unit
) {
    val context = LocalContext.current
    val settingsManager = remember { CmuxPocketApp.settingsManager }
    val pendingImportUri by viewModel.pendingImportUri.collectAsState()
    var importPayload by remember { mutableStateOf<CmuxImportPayload?>(null) }
    var importErrorMessage by remember { mutableStateOf<String?>(null) }
    var showQrScanner by remember { mutableStateOf(false) }
    // First launch only: Settings → Connection reopens the same screen on demand.
    var showOnboarding by rememberSaveable { mutableStateOf(settingsManager.shouldShowOnboarding) }

    LaunchedEffect(pendingImportUri) {
        val rawUri = pendingImportUri
        if (rawUri != null) {
            try {
                importPayload = CmuxImportUri.parse(rawUri)
                importErrorMessage = null
            } catch (e: Exception) {
                importPayload = null
                importErrorMessage = e.message ?: context.getString(R.string.main_invalid_config_link)
            }
        }
    }

    var themeMode by remember { mutableStateOf(settingsManager.themeMode) }
    var selectedThemeHex by remember { mutableStateOf(settingsManager.terminalBgTheme) }
    var hostInput by remember { mutableStateOf(settingsManager.host) }
    var portInput by remember { mutableStateOf(settingsManager.port.toString()) }
    var tokenInput by remember { mutableStateOf(settingsManager.token) }
    var fontSizeSp by remember { mutableStateOf(settingsManager.fontSizeSp) }
    var floatingWindowEnabled by remember { mutableStateOf(settingsManager.floatingWindowEnabled) }
    var keepScreenOn by remember { mutableStateOf(settingsManager.keepScreenOn) }
    val view = LocalView.current
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    CmuxAppTheme(themeMode = themeMode) {
        if (isInPictureInPicture) {
            FloatingTerminalView(
                viewModel = viewModel,
                themeHex = selectedThemeHex,
                fontSizeSp = settingsManager.pipFontSizeSp,
                adaptTerminal = settingsManager.pipAdaptTerminal
            )
            return@CmuxAppTheme
        }
        if (showOnboarding) {
            OnboardingScreen(
                onScanQrClick = { showQrScanner = true },
                onSkip = {
                    settingsManager.onboardingCompleted = true
                    showOnboarding = false
                }
            )
        } else {
            CmuxApp(
                viewModel = viewModel,
                settingsManager = settingsManager,
                hostInput = hostInput,
                portInput = portInput,
                tokenInput = tokenInput,
                fontSizeSp = fontSizeSp,
                selectedThemeHex = selectedThemeHex,
                themeMode = themeMode,
                floatingWindowEnabled = floatingWindowEnabled,
                keepScreenOn = keepScreenOn,
                onKeepScreenOnChange = {
                    keepScreenOn = it
                    settingsManager.keepScreenOn = it
                },
                isNormalForeground = isNormalForeground,
                notificationBlock = notificationBlock,
                onEnterFloatingWindow = onEnterFloatingWindow,
                onFloatingWindowSettingsChanged = {
                    floatingWindowEnabled = settingsManager.floatingWindowEnabled
                    onFloatingWindowSettingsChanged()
                },
                onOpenNotificationSettings = onOpenNotificationSettings,
                onDismissNotificationBlock = onDismissNotificationBlock,
                onScanQrClick = { showQrScanner = true },
                onOpenOnboarding = { showOnboarding = true },

                onHostChange = {
                    hostInput = it
                    settingsManager.host = it
                },
                onPortChange = {
                    portInput = it
                    settingsManager.port = it.toIntOrNull() ?: 8088
                },
                onTokenChange = {
                    tokenInput = it
                    settingsManager.token = it
                },
                onFontSizeChange = {
                    fontSizeSp = it
                    settingsManager.fontSizeSp = it
                },
                onThemeHexChange = {
                    selectedThemeHex = it
                    settingsManager.terminalBgTheme = it
                },
                onThemeModeChange = {
                    themeMode = it
                    settingsManager.themeMode = it
                },
            )
        }

        importPayload?.let { payload ->
            ImportPreviewDialog(
                payload = payload,
                settingsManager = settingsManager,
                onDismiss = {
                    importPayload = null
                    viewModel.clearPendingImportUri()
                },
                onImportConfirmed = { profile, connectImmediately ->
                    val wasOnboarding = showOnboarding
                    settingsManager.upsertProfile(profile)
                    settingsManager.activeProfileId = profile.id
                    hostInput = profile.host
                    portInput = profile.port.toString()
                    tokenInput = profile.token
                    settingsManager.host = profile.host
                    settingsManager.port = profile.port
                    settingsManager.token = profile.token
                    importPayload = null
                    viewModel.clearPendingImportUri()
                    // Pairing through the guide is the success it waits for, whether the scan
                    // started from the guide itself or from Settings.
                    settingsManager.onboardingCompleted = true
                    showOnboarding = false
                    // The terminal screen connects on its own when it replaces the guide.
                    if (connectImmediately && !wasOnboarding) {
                        viewModel.connect(profile.host, profile.port, profile.token)
                    }
                }
            )
        }

        importErrorMessage?.let { errMsg ->
            ImportErrorDialog(
                errorMessage = errMsg,
                onDismiss = {
                    importErrorMessage = null
                    viewModel.clearPendingImportUri()
                }
            )
        }

        if (showQrScanner) {
            QrScannerDialog(
                onDismiss = { showQrScanner = false },
                onQrCodeDetected = { qrText ->
                    showQrScanner = false
                    viewModel.setPendingImportUri(qrText)
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CmuxApp(
    viewModel: TerminalViewModel,
    settingsManager: SettingsManager,
    hostInput: String,
    portInput: String,
    tokenInput: String,
    fontSizeSp: Float,
    selectedThemeHex: String,
    themeMode: ThemeMode,
    floatingWindowEnabled: Boolean,
    keepScreenOn: Boolean,
    onKeepScreenOnChange: (Boolean) -> Unit,
    isNormalForeground: Boolean,
    notificationBlock: NotificationDelivery?,
    onEnterFloatingWindow: () -> Unit,
    onFloatingWindowSettingsChanged: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onDismissNotificationBlock: () -> Unit,

    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    onThemeHexChange: (String) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onScanQrClick: () -> Unit = {},
    onOpenOnboarding: () -> Unit = {},
) {
    val theme = CmuxTheme.colors
    val status by viewModel.connectionStatus.collectAsState(initial = ConnectionStatus.DISCONNECTED)
    val statusMsg by viewModel.statusMessage.collectAsState()
    val connectionReadiness by viewModel.connectionReadiness.collectAsState()
    val wakeState by viewModel.wakeState.collectAsState()
    val refreshingHostStatus by viewModel.hostStatusRefreshing.collectAsState()
    val workspaces by viewModel.workspaces.collectAsState()
    val activeWorkspace by viewModel.activeWorkspace.collectAsState()
    val activeSurfaces by viewModel.activeSurfaces.collectAsState()
    val selectedSurfaceId by viewModel.selectedSurfaceId.collectAsState()
    val phoneWidthStates by viewModel.phoneWidthStates.collectAsState()
    val gatewayCapabilities by viewModel.gatewayCapabilities.collectAsState()
    val activePhoneWidth = selectedSurfaceId?.let { phoneWidthStates[it] }
    val surfaceLaunchSupported by viewModel.surfaceLaunchSupported.collectAsState()
    val viewportResizeSupported = gatewayCapabilities.contains("terminal.viewport.v1")
    val onPhoneWidthMetrics: (String, TerminalWidthMetrics?, Boolean) -> Unit = { sid, metrics, paused ->
        if (sid.isNotEmpty()) viewModel.updatePhoneWidthMetrics(sid, metrics, paused)
    }
    val onPhoneWidthModeChange: (String, Boolean) -> Unit = { sid, enabled ->
        if (sid.isNotEmpty()) viewModel.setPhoneWidthEnabled(sid, enabled)
    }
    var defaultPhoneWidthMode by remember { mutableStateOf(settingsManager.defaultPhoneWidthMode) }
    LaunchedEffect(defaultPhoneWidthMode) {
        viewModel.setDefaultPhoneWidthMode(defaultPhoneWidthMode)
    }
    var accessoryKeys by remember { mutableStateOf(settingsManager.accessoryKeys) }


    val displaySurfaceId = selectedSurfaceId.orEmpty()
    val displayPort = portInput.toIntOrNull() ?: 8088
    val terminalDisplayState = remember(hostInput, displayPort, displaySurfaceId) {
        mutableStateOf(settingsManager.terminalDisplay(hostInput, displayPort, displaySurfaceId, fontSizeSp))
    }
    var terminalDisplay by terminalDisplayState
    // Persist the first view too, so changing another terminal's size does not change this one.
    LaunchedEffect(hostInput, displayPort, displaySurfaceId, terminalDisplay) {
        kotlinx.coroutines.delay(200)
        settingsManager.saveTerminalDisplay(hostInput, displayPort, displaySurfaceId, terminalDisplay)
    }
    DisposableEffect(hostInput, displayPort, displaySurfaceId) {
        onDispose {
            settingsManager.saveTerminalDisplay(hostInput, displayPort, displaySurfaceId, terminalDisplayState.value)
        }
    }
    val changeTerminalDisplay: (TerminalDisplayPreference) -> Unit = { terminalDisplay = it.normalized() }


    var isSidebarExpanded by remember { mutableStateOf(false) }
    var showSessionSurfaceDrawer by remember { mutableStateOf(false) }
    var showNewClaudeDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var showKeyboardPanel by remember { mutableStateOf(false) }
    var commandPhrases by remember { mutableStateOf(settingsManager.commandPhrases) }
    var isPhraseBarExpanded by rememberSaveable { mutableStateOf(false) }
    var showCommandPhrasesSheet by rememberSaveable { mutableStateOf(false) }
    var showPhraseEditorDialog by rememberSaveable { mutableStateOf(false) }
    var editingPhraseId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCloseSurface by remember { mutableStateOf<SurfaceInfo?>(null) }
    var pendingCloseWorkspace by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var renamingWorkspace by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var renamingSurface by remember { mutableStateOf<SurfaceInfo?>(null) }

    fun requestCloseSurface(surfaceId: String) {
        val surface = activeSurfaces.firstOrNull { it.id == surfaceId } ?: return
        val isActive = surface.id == selectedSurfaceId
        val isRunning = surface.agentStatus().isBusy
        if (isActive || isRunning) {
            pendingCloseSurface = surface
        } else {
            viewModel.closeSurface(surfaceId)
        }
    }

    fun requestCloseWorkspace(workspaceKey: String) {
        val ws = workspaces.firstOrNull { it.stableKey == workspaceKey } ?: return
        val isActive = ws.stableKey == activeWorkspace?.stableKey
        if (isActive) {
            pendingCloseWorkspace = ws
        } else {
            viewModel.closeWorkspace(workspaceKey)
        }
    }
    var terminalInputView by remember { mutableStateOf<TerminalInputView?>(null) }
    val context = LocalContext.current
    val chatSupported by viewModel.chatSupported.collectAsState()
    val chatMode by viewModel.chatMode.collectAsState()
    val chatActive = chatSupported && chatMode
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Typing must reach the composer in chat and never leak into the terminal; switching either way drops the keyboard.
    LaunchedEffect(chatActive) {
        terminalInputView?.clearInputTarget()
        focusManager.clearFocus()
        keyboard?.hide()
    }
    val chatTitle = (activeSurfaces.firstOrNull { it.id == selectedSurfaceId } ?: activeSurfaces.firstOrNull())?.displayTitle.orEmpty()
    // Sheet state lives here, not on the capability, so a short disconnect does not close it.
    var showUsage by remember { mutableStateOf(false) }
    if (showUsage) {
        app.cmuxpocket.usage.UsageSheet(
            connected = status == ConnectionStatus.CONNECTED,
            fetch = { fresh -> viewModel.usageAccounts(fresh) },
            onDismiss = { showUsage = false },
        )
    }
    val artifacts by viewModel.artifacts.collectAsState()
    var showArtifacts by remember { mutableStateOf(false) }
    if (showArtifacts) {
        val artifactsError by viewModel.artifactsError.collectAsState()
        app.cmuxpocket.artifacts.ArtifactsSheet(
            state = artifacts,
            error = artifactsError,
            connected = status == ConnectionStatus.CONNECTED,
            load = viewModel::loadArtifacts,
            onPin = { a ->
                viewModel.pinArtifact(a.url, !a.pinned, a.title) { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
            },
            onDismiss = { showArtifacts = false },
        )
    }
    val needsMe by viewModel.needsMe.collectAsState()
    val needsMeOn = gatewayCapabilities.contains("needs_me.v1")
    val chatJumpKey by viewModel.chatJumpToLatest.collectAsState()
    // Swipe is portrait-only: landscape already lists the tabs in its sidebar.
    val chatScreen: @Composable (portrait: Boolean) -> Unit = { portrait ->
        ChatScreen(
            actions = viewModel.chat,
            title = chatTitle,
            connected = status == ConnectionStatus.CONNECTED,
            onOpenDrawer = { showSessionSurfaceDrawer = true },
            onShowTerminal = { viewModel.setChatMode(false) },
            onOpenUsage = if (gatewayCapabilities.contains("usage.v1")) ({ showUsage = true }) else null,
            needsMeBadge = if (needsMeOn) app.cmuxpocket.needsme.needsMeBadge(needsMe) else null,
            swipePrevTitle = if (portrait) swipeTarget(activeSurfaces, selectedSurfaceId, -1)?.displayTitle else null,
            swipeNextTitle = if (portrait) swipeTarget(activeSurfaces, selectedSurfaceId, 1)?.displayTitle else null,
            onSwipeTab = { step ->
                swipeTarget(activeSurfaces, selectedSurfaceId, step)?.let {
                    viewModel.selectSurface(it.id)
                    viewModel.setChatMode(true)
                }
            },
            quickSwitch = {
                quickSwitchMenu(if (needsMeOn) needsMe else null, settingsManager.recentTabKeys, workspaces, selectedSurfaceId, System.currentTimeMillis())
            },
            onQuickSwitch = { viewModel.navigateToSurface(it.workspaceId, it.surfaceId, chat = true) },
            scrollToBottomKey = chatJumpKey,
        )
    }

    // Completion feedback for the foreground: a pulse for the session on screen, a capsule for
    // every other one. While the app is backgrounded MainActivity posts a system notification
    // instead, so the two paths never alert the same event twice.
    var completionQueue by remember { mutableStateOf<List<SessionCompletionNotice>>(emptyList()) }
    val activeCompletion = completionQueue.firstOrNull()
    val lifecycleOwner = LocalLifecycleOwner.current

    // IME text is bound to the tab that opened the keyboard: drop the target when the
    // user switches tabs or backgrounds the app so a late commit cannot land elsewhere.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                terminalInputView?.clearInputTarget()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selectedSurfaceId) {
        terminalInputView?.clearInputTarget()
    }
    // Visit history for the hamburger quick menu; keyed on the tab itself, so it records once the tab is in the tree.
    val selectedNavKey = activeSurfaces.firstOrNull { it.id == selectedSurfaceId }?.navKey
    LaunchedEffect(selectedNavKey) {
        selectedNavKey?.let { settingsManager.recentTabKeys = recordVisit(settingsManager.recentTabKeys, it) }
    }
    val currentSurfaces by rememberUpdatedState(activeSurfaces)
    val currentWorkspaces by rememberUpdatedState(workspaces)
    val currentSelectedSurfaceId by rememberUpdatedState(selectedSurfaceId)
    val currentNormalForeground by rememberUpdatedState(isNormalForeground)
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.agentSessionCompletions.collect { completion ->
                // Picture-in-picture and multi-window are still STARTED, but the
                // system notification is the alert there; keep the capsule for
                // the ordinary foreground so one event never alerts twice.
                if (!currentNormalForeground) return@collect
                if (isCurrentSession(completion, currentSelectedSurfaceId, currentSurfaces)) {
                    if (settingsManager.vibrateOnSessionComplete && !completion.contentUpdate) {
                        SessionCompletionFeedback.vibrate(context)
                    }
                } else {
                    val notice = sessionCompletionNotice(completion, currentWorkspaces)
                    completionQueue = completionQueue.filterNot { it.surfaceId == notice.surfaceId } + notice
                }
            }
        }
    }
    val activeCompletionKey = activeCompletion?.key
    LaunchedEffect(activeCompletionKey) {
        if (activeCompletionKey == null) return@LaunchedEffect
        kotlinx.coroutines.delay(6000)
        completionQueue = completionQueue.drop(1)
    }
    val openCompletion: (SessionCompletionNotice) -> Unit = { notice ->
        viewModel.navigateToSurface(notice.workspaceId, notice.surfaceId, chat = true)
        completionQueue = completionQueue.filterNot { it.key == notice.key }
    }

    // Stable callbacks for the accessory bar: it sits inside the scope that recomposes on every
    // rendered terminal frame, so lambdas allocated per composition would drag all 14 keys
    // through recomposition on each frame.
    val accessorySendKey: (String) -> Unit = remember { { key ->
        viewModel.sendInput(key, TerminalInputKind.KEY)
    } }
    val accessoryOpenKeyboardPanel: () -> Unit = remember { { showKeyboardPanel = true } }
    val accessoryOpenSettings: () -> Unit = remember { { showSettingsDialog = true } }
    val settingsOnDismiss: () -> Unit = remember { { showSettingsDialog = false } }
    val settingsOnClearScrollback: () -> Unit = remember { { viewModel.clearScrollback() } }
    val settingsOnConnect: () -> Unit = remember(hostInput, portInput, tokenInput) {
        { viewModel.connect(hostInput, portInput.toIntOrNull() ?: 8088, tokenInput) }
    }
    val currentOnFontSizeChange by rememberUpdatedState(onFontSizeChange)
    val currentTerminalDisplay by rememberUpdatedState(terminalDisplay)
    val settingsOnFontSizeChange: (Float) -> Unit = remember {
        { size ->
            currentOnFontSizeChange(size)
            changeTerminalDisplay(currentTerminalDisplay.copy(fontSizeSp = size, fitWidth = false, panX = 0f, panY = null))
        }
    }
    val latestCommandPhrases by rememberUpdatedState(commandPhrases)
    val sendCommandPhrase: (String, Boolean) -> Unit = remember(viewModel) {
        { content, autoEnter -> viewModel.sendCommandPhrase(content, autoEnter) }
    }
    val saveCommandPhrase: (CommandPhrase) -> Unit = remember(settingsManager) {
        { phrase ->
            val next = upsertCommandPhrase(latestCommandPhrases, phrase)
            commandPhrases = next
            settingsManager.commandPhrases = next
        }
    }
    val removeCommandPhrase: (String) -> Unit = remember(settingsManager) {
        { id ->
            val next = deleteCommandPhrase(latestCommandPhrases, id)
            commandPhrases = next
            settingsManager.commandPhrases = next
        }
    }
    val reorderCommandPhrase: (String, Int) -> Unit = remember(settingsManager) {
        { id, delta ->
            val next = moveCommandPhrase(latestCommandPhrases, id, delta)
            commandPhrases = next
            settingsManager.commandPhrases = next
        }
    }
    val openAddCommandPhrase: () -> Unit = remember {
        {
            editingPhraseId = null
            showPhraseEditorDialog = true
        }
    }
    val openEditCommandPhrase: (CommandPhrase) -> Unit = remember {
        { phrase ->
            editingPhraseId = phrase.id
            showPhraseEditorDialog = true
        }
    }
    val openCommandPhrasesSheet: () -> Unit = remember {
        { showCommandPhrasesSheet = true }
    }
    val phraseBarExpandedChange: (Boolean) -> Unit = remember {
        { expanded -> isPhraseBarExpanded = expanded }
    }

    // Auto connect once per target. Re-entering this page (picture-in-picture exit, activity
    // recreation) must not tear down a socket the ViewModel is already keeping.
    LaunchedEffect(Unit) {
        viewModel.ensureConnected(hostInput, portInput.toIntOrNull() ?: 8088, tokenInput)
    }

    val connectionFailure by viewModel.connectionFailureNotice.collectAsState()
    LaunchedEffect(connectionFailure) {
        val notice = connectionFailure ?: return@LaunchedEffect
        if (notice.epoch <= viewModel.acknowledgedConnectionFailureEpoch) return@LaunchedEffect
        val text = notice.message ?: notice.messageRes?.let { context.getString(it) } ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.acknowledgeConnectionFailure(notice.epoch)
    }

    // Orientation is derived from the real window size rather than LocalConfiguration: the
    // activity handles configuration changes itself, so a rotation must not depend on the
    // configuration CompositionLocal being refreshed.
    BoxWithConstraints(modifier = Modifier.fillMaxSize().imePadding()) {
        val isLandscape = maxWidth > maxHeight
        if (isLandscape) {
            // LANDSCAPE LAYOUT: Collapsible Left Sidebar + Full Height Terminal Stage
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(theme.background)
                    .statusBarsPadding()
            ) {
                LandscapeSidebar(
                    workspaces = workspaces,
                    activeWorkspace = activeWorkspace,
                    activeSurfaces = activeSurfaces,
                    selectedSurfaceId = selectedSurfaceId,
                    connectionStatus = status,
                    isExpanded = isSidebarExpanded,
                    onToggleExpand = { isSidebarExpanded = !isSidebarExpanded },
                    onSelectWorkspace = { key -> viewModel.selectWorkspace(key) },
                    onSelectSurface = { id -> viewModel.selectSurface(id) },
                    onCloseSurface = { id -> requestCloseSurface(id) },
                    onNewWorkspace = { viewModel.createWorkspace() },
                    onNewSurface = { viewModel.createSurface(activeWorkspace?.stableKey) },
                    onRenameWorkspace = { ws -> renamingWorkspace = ws },
                    onCloseWorkspace = { key -> requestCloseWorkspace(key) },
                    onRenameSurface = { surf -> renamingSurface = surf },
                    onSettingsClick = { showSettingsDialog = true },
                    onFloatingWindowClick = if (floatingWindowEnabled) onEnterFloatingWindow else null,
                    pinnedArtifacts = artifacts?.pinnedItems.orEmpty(),
                    onOpenArtifacts = { showArtifacts = true },
                    onOpenArtifact = { url -> app.cmuxpocket.artifacts.openArtifact(context, url) },
                )
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    ConnectionReadinessNotice(
                        readiness = connectionReadiness,
                        onOpenSettings = { showSettingsDialog = true },
                        modifier = Modifier.statusBarsPadding()
                    )
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                      if (chatActive) {
                        chatScreen(false)
                      } else {
                        TerminalStage(
                            surfaces = activeSurfaces,
                            screenStateFlow = viewModel.activeScreenState,
                            connectionStatus = status,
                            connectionReadiness = connectionReadiness,
                            wakeState = wakeState,
                            onWakeCmux = viewModel::wakeCmux,
                            displayPreference = terminalDisplay,
                            onDisplayPreferenceChange = changeTerminalDisplay,
                            themeHex = selectedThemeHex,
                            onTapCanvas = {
                                terminalInputView?.requestKeyboard(viewModel.selectedSurfaceId.value)
                            },
                            onTerminalScroll = viewModel::scrollTerminal,
                            onNewSurfaceClick = { viewModel.createSurface(activeWorkspace?.stableKey) },
                            onSendKey = { key -> viewModel.sendInput(key, TerminalInputKind.KEY) },
                            onClearScreen = { viewModel.clearScrollback() },
                            renderEnabled = !showSettingsDialog,
                            phoneWidth = activePhoneWidth,
                            viewportResizeSupported = viewportResizeSupported,
                            onPhoneWidthModeChange = onPhoneWidthModeChange,
                            onPhoneWidthMetrics = onPhoneWidthMetrics,
                            commandPhrases = commandPhrases,
                            isPhraseBarExpanded = isPhraseBarExpanded,
                            onPhraseBarExpandedChange = phraseBarExpandedChange,
                            onSendCommandPhrase = sendCommandPhrase,
                            onAddCommandPhraseClick = openAddCommandPhrase,
                            onEditCommandPhraseClick = openEditCommandPhrase,
                            onDeleteCommandPhrase = removeCommandPhrase,
                            onMoveCommandPhrase = reorderCommandPhrase,
                            onOpenCommandPhrasesSheet = openCommandPhrasesSheet,
                        )

                        // D2 breadcrumb pill: same entry point in landscape
                        PillWithModeSwitch(
                            chatSupported = chatSupported,
                            onChat = { viewModel.setChatMode(true) },
                            modifier = Modifier.align(Alignment.TopCenter),
                        ) { pillModifier ->
                            FloatingIslandPill(
                                connectionStatus = status,
                                activeWorkspace = activeWorkspace,
                                activeSurface = activeSurfaces.firstOrNull { it.id == selectedSurfaceId } ?: activeSurfaces.firstOrNull(),
                                surfaceCount = activeSurfaces.size,
                                onClick = { showSessionSurfaceDrawer = true },
                                modifier = pillModifier
                            )
                        }
                      }

                        SessionCompletionBannerHost(
                            notice = activeCompletion,
                            extraCount = (completionQueue.size - 1).coerceAtLeast(0),
                            onOpen = openCompletion,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(top = if (chatActive) 64.dp else 52.dp)
                        )

                        NotificationBlockedBanner(
                            delivery = notificationBlock,
                            onOpenSettings = onOpenNotificationSettings,
                            onDismiss = onDismissNotificationBlock,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(top = if (chatActive) 112.dp else 100.dp)
                        )
                    }

                    if (!chatActive) AccessoryKeyboardBar(
                        onSendKey = accessorySendKey,
                        onOpenKeyboardPanel = accessoryOpenKeyboardPanel,
                        keys = accessoryKeys,
                        onFloatingWindowClick = if (floatingWindowEnabled) onEnterFloatingWindow else null,
                        onSettingsClick = accessoryOpenSettings
                    )
                }
            }
        } else if (chatActive) {
            // Settings cover the chat in this same window and follow the app theme.
            if (!showSettingsDialog) app.cmuxpocket.ui.DarkSystemBars(app.cmuxpocket.chat.ui.ChatColors.bg)
            Box(Modifier.fillMaxSize().background(theme.background)) {
                chatScreen(true)
                SessionCompletionBannerHost(
                    notice = activeCompletion,
                    extraCount = (completionQueue.size - 1).coerceAtLeast(0),
                    onOpen = openCompletion,
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp)
                )
                NotificationBlockedBanner(
                    delivery = notificationBlock,
                    onOpenSettings = onOpenNotificationSettings,
                    onDismiss = onDismissNotificationBlock,
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 112.dp)
                )
            }
        } else {
            // PORTRAIT LAYOUT: Proposal C (Terminal Pure · 极致沉浸悬浮岛)
            // 0dp fixed top bar consumption: terminal canvas 直接贴顶
            Scaffold(
                bottomBar = {
                        AccessoryKeyboardBar(
                            onSendKey = accessorySendKey,
                            onOpenKeyboardPanel = accessoryOpenKeyboardPanel,
                            keys = accessoryKeys,
                            onFloatingWindowClick = if (floatingWindowEnabled) onEnterFloatingWindow else null,
                            onSettingsClick = accessoryOpenSettings
                        )
                },
                containerColor = theme.background
            ) { paddingValues ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                ) {
                    // Full Viewport Terminal Stage
                    TerminalStage(
                        surfaces = activeSurfaces,
                        screenStateFlow = viewModel.activeScreenState,
                        connectionStatus = status,
                        connectionReadiness = connectionReadiness,
                        wakeState = wakeState,
                        onWakeCmux = viewModel::wakeCmux,
                        displayPreference = terminalDisplay,
                        onDisplayPreferenceChange = changeTerminalDisplay,
                        themeHex = selectedThemeHex,
                        onTapCanvas = {
                            terminalInputView?.requestKeyboard(viewModel.selectedSurfaceId.value)
                        },
                        onTerminalScroll = viewModel::scrollTerminal,
                        onNewSurfaceClick = { viewModel.createSurface(activeWorkspace?.stableKey) },
                        onSendKey = { key -> viewModel.sendInput(key, TerminalInputKind.KEY) },
                        onClearScreen = { viewModel.clearScrollback() },
                        renderEnabled = !showSettingsDialog,
                        phoneWidth = activePhoneWidth,
                        viewportResizeSupported = viewportResizeSupported,
                        onPhoneWidthModeChange = onPhoneWidthModeChange,
                        onPhoneWidthMetrics = onPhoneWidthMetrics,
                        commandPhrases = commandPhrases,
                        isPhraseBarExpanded = isPhraseBarExpanded,
                        onPhraseBarExpandedChange = phraseBarExpandedChange,
                        onSendCommandPhrase = sendCommandPhrase,
                        onAddCommandPhraseClick = openAddCommandPhrase,
                        onEditCommandPhraseClick = openEditCommandPhrase,
                        onDeleteCommandPhrase = removeCommandPhrase,
                        onMoveCommandPhrase = reorderCommandPhrase,
                        onOpenCommandPhrasesSheet = openCommandPhrasesSheet,
                    )

                    // Minimalist frosted Floating Island Pill overlaid at top center
                    PillWithModeSwitch(
                        chatSupported = chatSupported,
                        onChat = { viewModel.setChatMode(true) },
                        modifier = Modifier.align(Alignment.TopCenter),
                    ) { pillModifier ->
                        FloatingIslandPill(
                            connectionStatus = status,
                            activeWorkspace = activeWorkspace,
                            activeSurface = activeSurfaces.firstOrNull { it.id == selectedSurfaceId } ?: activeSurfaces.firstOrNull(),
                            surfaceCount = activeSurfaces.size,
                            onClick = { showSessionSurfaceDrawer = true },
                            modifier = pillModifier
                        )
                    }

                    SessionCompletionBannerHost(
                        notice = activeCompletion,
                        extraCount = (completionQueue.size - 1).coerceAtLeast(0),
                        onOpen = openCompletion,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 52.dp)
                    )

                    NotificationBlockedBanner(
                        delivery = notificationBlock,
                        onOpenSettings = onOpenNotificationSettings,
                        onDismiss = onDismissNotificationBlock,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 100.dp)
                    )
                }
            }
        }

        val reconnect by viewModel.reconnect.collectAsState()
        ReconnectStrip(
            state = reconnect,
            onRetry = viewModel::retryNow,
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 56.dp)
        )

        UpdateBanner(
            manager = viewModel.update,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = (if (chatActive) 64 else 52).dp + (if (activeCompletion != null || reconnect != null) 48.dp else 0.dp))
        )

        // Single, stable root-level TerminalImeBridge instance
        TerminalImeBridge(
            onSendText = { surfaceId, text ->
                viewModel.sendInputToSurface(surfaceId, text, TerminalInputKind.TEXT)
            },
            onDelete = { surfaceId ->
                viewModel.sendInputToSurface(surfaceId, "\u007f", TerminalInputKind.KEY)
            },
            onEnter = { surfaceId ->
                viewModel.sendInputToSurface(surfaceId, "\n", TerminalInputKind.KEY)
            },
            onViewReady = { terminalInputView = it },
            modifier = Modifier.size(1.dp)
        )

        // Shared Sheets & Dialogs
        if (showKeyboardPanel) {
            ComputerKeyboardPanel(
                onSendKey = { key -> viewModel.sendInput(key, TerminalInputKind.KEY) },
                onDismissRequest = { showKeyboardPanel = false },
                isLandscape = isLandscape
            )
        }

        if (showCommandPhrasesSheet) {
            CommandPhrasesSheet(
                phrases = commandPhrases,
                isLandscape = isLandscape,
                onSendPhrase = sendCommandPhrase,
                onAddPhraseClick = openAddCommandPhrase,
                onEditPhraseClick = openEditCommandPhrase,
                onDeletePhrase = removeCommandPhrase,
                onMovePhrase = reorderCommandPhrase,
                onDismissRequest = { showCommandPhrasesSheet = false }
            )
        }

        if (showPhraseEditorDialog) {
            val initialPhrase = editingPhraseId?.let { id ->
                commandPhrases.firstOrNull { it.id == id }
            }
            CommandPhraseEditorDialog(
                initialPhrase = initialPhrase,
                onDismissRequest = {
                    showPhraseEditorDialog = false
                    editingPhraseId = null
                },
                onConfirm = { saved ->
                    saveCommandPhrase(saved)
                    showPhraseEditorDialog = false
                    editingPhraseId = null
                }
            )
        }

        if (showNewClaudeDialog) {
            NewClaudeSessionDialog(
                workspaceName = activeWorkspace?.name.orEmpty(),
                candidates = claudeCwdCandidates(workspaces, activeWorkspace?.stableKey, selectedSurfaceId, settingsManager.recentClaudeFolders),
                initialAccount = normalizeClaudeAccount(settingsManager.lastClaudeAccount),
                onDismissRequest = { showNewClaudeDialog = false },
                onConfirm = { cwd, prompt, account, onResult ->
                    // null for the main account so an older gateway sees the same request as before.
                    viewModel.createSurface(
                        activeWorkspace?.stableKey, cwd = cwd, launchClaude = true, prompt = prompt,
                        account = account.takeIf { it != "main" }
                    ) { err ->
                        if (err == null) {
                            settingsManager.recentClaudeFolders = pushRecentFolder(settingsManager.recentClaudeFolders, cwd)
                            settingsManager.lastClaudeAccount = account
                            showNewClaudeDialog = false
                        } else onResult(err)
                    }
                }
            )
        }

        if (showSessionSurfaceDrawer) {
            var pinnedTabKeys by remember { mutableStateOf(settingsManager.pinnedTabKeys) }
            SessionSurfaceDrawer(
                workspaces = workspaces,
                activeWorkspace = activeWorkspace,
                surfaces = activeSurfaces,
                selectedSurfaceId = selectedSurfaceId,
                hostLabel = hostInput,
                onSelectSurface = { surfaceId -> viewModel.selectSurface(surfaceId) },
                onCloseSurface = { surfaceId -> requestCloseSurface(surfaceId) },
                onNewSurfaceClick = { viewModel.createSurface(activeWorkspace?.stableKey) },
                onNewClaudeClick = if (surfaceLaunchSupported) ({ showNewClaudeDialog = true }) else null,
                onSelectWorkspace = { key -> viewModel.selectWorkspace(key) },
                onNewWorkspaceClick = { viewModel.createWorkspace() },
                onRenameSurface = { surf -> renamingSurface = surf },
                onRenameWorkspace = { ws -> renamingWorkspace = ws },
                onCloseWorkspace = { key -> requestCloseWorkspace(key) },
                onSettingsClick = { showSettingsDialog = true },
                needsMe = if (needsMeOn) needsMe else null,
                onOpenNeedsMeItem = { item ->
                    val hit = item.surfaceId?.let { app.cmuxpocket.needsme.locateNeedsMeSurface(workspaces, it) }
                    if (hit != null) {
                        viewModel.navigateToSurface(hit.first, hit.second, chat = true)
                    } else {
                        Toast.makeText(context, "cmux 裡找不到這個分頁", Toast.LENGTH_SHORT).show()
                    }
                },
                pinnedArtifacts = artifacts?.pinnedItems.orEmpty(),
                onOpenArtifacts = { showArtifacts = true },
                onOpenArtifact = { url -> app.cmuxpocket.artifacts.openArtifact(context, url) },
                onDismissRequest = { showSessionSurfaceDrawer = false },
                pinnedKeys = pinnedTabKeys,
                onTogglePin = { surface ->
                    pinnedTabKeys = togglePin(pinnedTabKeys, surface.navKey)
                    settingsManager.pinnedTabKeys = pinnedTabKeys
                },
                onOpenTab = { workspaceId, surfaceId -> viewModel.navigateToSurface(workspaceId, surfaceId) },
            )
        }



        pendingCloseSurface?.let { surface ->
            val running = surface.agentStatus().isBusy
            AlertDialog(
                onDismissRequest = { pendingCloseSurface = null },
                title = { Text(stringResource(R.string.main_close_tab_title)) },
                text = {
                    Text(
                        if (running) {
                            stringResource(R.string.main_close_tab_running, surface.displayTitle)
                        } else {
                            stringResource(R.string.main_close_active_tab_desc, surface.displayTitle)
                        }
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val id = surface.id
                            pendingCloseSurface = null
                            viewModel.closeSurface(id)
                        }
                    ) {
                        Text(stringResource(R.string.main_close))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingCloseSurface = null }) {
                        Text(stringResource(R.string.main_cancel))
                    }
                }
            )
        }

        pendingCloseWorkspace?.let { ws ->
            AlertDialog(
                onDismissRequest = { pendingCloseWorkspace = null },
                title = { Text(stringResource(R.string.main_close_active_workspace_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.main_close_active_workspace_desc,
                            ws.name,
                            ws.surfaces.size
                        )
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val key = ws.stableKey
                            pendingCloseWorkspace = null
                            viewModel.closeWorkspace(key)
                        }
                    ) {
                        Text(stringResource(R.string.main_delete))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingCloseWorkspace = null }) {
                        Text(stringResource(R.string.main_cancel))
                    }
                }
            )
        }

        renamingWorkspace?.let { ws ->
            RenameWorkspaceDialog(
                initialName = ws.name,
                onDismissRequest = { renamingWorkspace = null },
                onConfirm = { newName ->
                    renamingWorkspace = null
                    viewModel.renameWorkspace(ws.stableKey, newName)
                }
            )
        }

        renamingSurface?.let { surf ->
            RenameSurfaceDialog(
                initialTitle = surf.displayTitle,
                onDismissRequest = { renamingSurface = null },
                onConfirm = { newTitle ->
                    renamingSurface = null
                    viewModel.renameSurface(surf.id, newTitle)
                }
            )
        }

        // Full-screen settings page (never a floating overlay over the terminal).
        if (showSettingsDialog) {
            BackHandler(onBack = settingsOnDismiss)
            SettingsScreen(
                updateManager = viewModel.update,
                hostInput = hostInput,
                portInput = portInput,
                tokenInput = tokenInput,
                fontSizeSp = terminalDisplay.fontSizeSp,
                selectedThemeHex = selectedThemeHex,
                themeMode = themeMode,
                connectionStatus = status,
                connectionReadiness = connectionReadiness,
                settingsManager = settingsManager,


                onHostChange = onHostChange,
                onPortChange = onPortChange,
                onTokenChange = onTokenChange,
                onFontSizeChange = settingsOnFontSizeChange,
                onThemeChange = onThemeHexChange,
                onThemeModeChange = onThemeModeChange,
                onConnectClick = settingsOnConnect,
                onScanQrClick = onScanQrClick,
                onOpenOnboarding = {
                    showSettingsDialog = false
                    onOpenOnboarding()
                },
                onClearScrollback = settingsOnClearScrollback,
                onRecheckGatewayVersion = viewModel::refreshHostStatus,
                isRefreshingGatewayVersion = refreshingHostStatus,
                onFloatingWindowSettingsChanged = onFloatingWindowSettingsChanged,
                onDismissRequest = settingsOnDismiss,
                defaultPhoneWidthMode = defaultPhoneWidthMode,
                onDefaultPhoneWidthModeChange = { enabled ->
                    defaultPhoneWidthMode = enabled
                    settingsManager.defaultPhoneWidthMode = enabled
                },
                keepScreenOn = keepScreenOn,
                onKeepScreenOnChange = onKeepScreenOnChange,
                accessoryKeys = accessoryKeys,
                onAccessoryKeysChange = { updated ->
                    accessoryKeys = updated
                    settingsManager.accessoryKeys = updated
                },
                onResetAccessoryKeys = {
                    accessoryKeys = settingsManager.resetAccessoryKeys()
                },
            )
        }
    }

}

/**
 * The terminal's top pill. With chat available the "Chat | Terminal" switch shares its row: the
 * pill centres in the remaining width. Without chat the layout is exactly the old pill-only one.
 */
@Composable
private fun PillWithModeSwitch(
    chatSupported: Boolean,
    onChat: () -> Unit,
    modifier: Modifier,
    pill: @Composable (Modifier) -> Unit,
) {
    if (!chatSupported) {
        pill(modifier.statusBarsPadding().padding(top = 8.dp))
        return
    }
    Row(
        modifier.fillMaxWidth().statusBarsPadding().padding(top = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { pill(Modifier) }
        ModeSwitch(chatSelected = false, onSelect = { if (it) onChat() })
    }
}
