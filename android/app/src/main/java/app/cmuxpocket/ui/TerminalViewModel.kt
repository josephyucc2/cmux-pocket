package app.cmuxpocket.ui

import android.net.Uri
import app.cmuxpocket.R
import app.cmuxpocket.needsme.NeedsMeAlert
import app.cmuxpocket.needsme.parseNeedsMeAlert
import app.cmuxpocket.chat.ChatController
import app.cmuxpocket.chat.defaultChatMode
import app.cmuxpocket.engine.*
import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.AgentSessionCompleted
import app.cmuxpocket.protocol.GatewayHostStatus
import app.cmuxpocket.protocol.WorkspaceInfo
import app.cmuxpocket.protocol.WorkspaceListResponse
import app.cmuxpocket.protocol.WorkspaceSelection
import app.cmuxpocket.transport.CmuxWebSocketClient
import app.cmuxpocket.transport.ConnectionStatus
import app.cmuxpocket.transport.ConnectionFailure
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

enum class AppSyncPhase {
    DISCONNECTED,
    CONNECTING,
    AUTHENTICATING,
    SYNCING,
    READY
}

/** Distinguishes literal text from an intentional control key press. */
enum class TerminalInputKind {
    TEXT,
    KEY;

    val wire: String
        get() = name.lowercase()
}

/** Progress of a remote cmux launch requested from the terminal stage. */
enum class CmuxWakeState {
    IDLE,
    WAKING,
    SYNCING,
    FAILED
}

class TerminalViewModel : ViewModel() {

    private val tag = "TerminalViewModel"
    val sessionStore = SurfaceSessionStore()
    val mutationTracker = MutationTracker()
    val wsClient = CmuxWebSocketClient(viewModelScope)
    private val json = Json { ignoreUnknownKeys = true }

    val connectionStatus: StateFlow<ConnectionStatus> = wsClient.statusFlow

    private val _syncPhase = MutableStateFlow(AppSyncPhase.DISCONNECTED)
    val syncPhase: StateFlow<AppSyncPhase> = _syncPhase.asStateFlow()

    private val _statusMessage = MutableStateFlow<String>("Ready to connect")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _connectionReadiness = MutableStateFlow(ConnectionReadiness())
    val connectionReadiness: StateFlow<ConnectionReadiness> = _connectionReadiness.asStateFlow()

    private val _connectionFailureNotice = MutableStateFlow<ConnectionFailureNotice?>(null)
    val connectionFailureNotice: StateFlow<ConnectionFailureNotice?> = _connectionFailureNotice.asStateFlow()
    var acknowledgedConnectionFailureEpoch: Long = 0L
        private set
    private var failureNoticeEpoch = 0L
    private var announcedFailureRes: Int? = null
    private var reachedConnected = false

    private val _wakeState = MutableStateFlow(CmuxWakeState.IDLE)
    val wakeState: StateFlow<CmuxWakeState> = _wakeState.asStateFlow()

    private val _hostStatusRefreshing = MutableStateFlow(false)
    val hostStatusRefreshing: StateFlow<Boolean> = _hostStatusRefreshing.asStateFlow()
    private var wakeTimeoutJob: Job? = null

    private val _pendingImportUri = MutableStateFlow<String?>(null)
    val pendingImportUri: StateFlow<String?> = _pendingImportUri.asStateFlow()

    fun setPendingImportUri(uri: String?) {
        _pendingImportUri.value = uri
    }

    fun clearPendingImportUri() {
        _pendingImportUri.value = null
    }
    private val _workspaces = MutableStateFlow<List<WorkspaceInfo>>(emptyList())
    private val _agentSessionCompletions = MutableSharedFlow<AgentSessionCompleted>(extraBufferCapacity = 32)
    val agentSessionCompletions: SharedFlow<AgentSessionCompleted> = _agentSessionCompletions.asSharedFlow()
    private val _needsMeAlerts = MutableSharedFlow<NeedsMeAlert>(extraBufferCapacity = 8)
    val needsMeAlerts: SharedFlow<NeedsMeAlert> = _needsMeAlerts.asSharedFlow()
    val workspaces: StateFlow<List<WorkspaceInfo>> = _workspaces.asStateFlow()

    private val _selectedWorkspaceKey = MutableStateFlow<String?>(null)
    val selectedWorkspaceKey: StateFlow<String?> = _selectedWorkspaceKey.asStateFlow()

    private val _selectedSurfaceId = MutableStateFlow<String?>(null)
    val selectedSurfaceId: StateFlow<String?> = _selectedSurfaceId.asStateFlow()

    private val _activeScreenState = MutableStateFlow(TerminalScreenState())
    val activeScreenState: StateFlow<TerminalScreenState> = _activeScreenState.asStateFlow()

    val activeWorkspace: StateFlow<WorkspaceInfo?> = combine(_workspaces, _selectedWorkspaceKey) { list, key ->
        list.firstOrNull { it.stableKey == key } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeSurfaces: StateFlow<List<SurfaceInfo>> = activeWorkspace.map { ws ->
        ws?.surfaces ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeSurface: StateFlow<SurfaceInfo?> = combine(activeSurfaces, _selectedSurfaceId) { surfaces, surfId ->
        surfaces.firstOrNull { it.id == surfId } ?: surfaces.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _phoneWidthStates = MutableStateFlow<Map<String, PhoneWidthState>>(emptyMap())
    val phoneWidthStates: StateFlow<Map<String, PhoneWidthState>> = _phoneWidthStates.asStateFlow()

    private val _gatewayCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val gatewayCapabilities: StateFlow<Set<String>> = _gatewayCapabilities.asStateFlow()
    /**
     * The connection ([connectionGeneration]) whose Gateway sent the list above: an old Gateway's empty list is an
     * answer, the empty set before it is not. Every new socket or lost connection makes it unknown again at once.
     */
    private var capabilitiesGeneration = -1L
    val surfaceLaunchSupported: StateFlow<Boolean> = _gatewayCapabilities.map { "surface.launch.v1" in it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private val _needsMe = MutableStateFlow<app.cmuxpocket.needsme.NeedsMeState?>(null)
    val needsMe: StateFlow<app.cmuxpocket.needsme.NeedsMeState?> = _needsMe.asStateFlow()
    private val _artifacts = MutableStateFlow<app.cmuxpocket.artifacts.ArtifactsState?>(null)
    val artifacts: StateFlow<app.cmuxpocket.artifacts.ArtifactsState?> = _artifacts.asStateFlow()
    private val _artifactsError = MutableStateFlow<String?>(null)
    val artifactsError: StateFlow<String?> = _artifactsError.asStateFlow()
    private val artifactsMutex = Mutex()


    /** Last authoritative geometry observed while this client pinned nothing. */
    private val macBasis = mutableMapOf<String, Pair<Int, Int>>()
    /** Surfaces whose report may exist on the host even if the last RPC failed. */
    private val reportedSurfaces = mutableSetOf<String>()
    private val widthRenewalJobs = mutableMapOf<String, Job>()
    /** Frames received before this deadline may still show the phone grid. */
    private val macBasisInvalidUntil = mutableMapOf<String, Long>()
    private val widthMetrics = mutableMapOf<String, TerminalWidthMetrics>()
    private val widthRequestJobs = mutableMapOf<String, Job>()
    private val widthConfirmedAtNanos = mutableMapOf<String, Long>()
    private var lastViewportGeneration = 0L
    /** Surface whose phone width was released because the chat covers it, with its state at that time. */
    private var chatPausedWidth: Pair<String, PhoneWidthState>? = null
    /** Layout for newly opened terminals; set from Settings, never a live switch. */
    private var defaultPhoneWidthMode = false
    private val defaultAppliedSurfaces = mutableSetOf<String>()

    private var currentScreenCollectorJob: Job? = null
    private var currentBootstrapJob: Job? = null
    private var scrollDeliveryJob: Job? = null
    private var pendingScrollSurfaceId: String? = null
    private var pendingScrollLines = 0.0
    private val awaitingReplaySurfaces = ConcurrentHashMap<String, Boolean>()
    private var connectionGeneration: Long = 0
    private data class ConnectionTarget(
        val host: String,
        val port: Int,
        val token: String
    )

    private var lastConnectionTarget: ConnectionTarget? = null
    private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null
    private var reconnectAttempt = 0
    private val _reconnect = MutableStateFlow<ReconnectState?>(null)
    val reconnect: StateFlow<ReconnectState?> = _reconnect.asStateFlow()
    private var foregroundProbeJob: Job? = null
    private var manualDisconnect = true
    private var connectionValidationError: String? = null
    private var pendingNotificationWorkspaceId: String? = null
    private var pendingNotificationSurfaceId: String? = null
    private var pendingNotificationChat = false

    // Bumped when a tap (notification, capsule) opens a tab in chat: the chat list jumps to the newest message.
    private val _chatJumpToLatest = MutableStateFlow(0)
    val chatJumpToLatest: StateFlow<Int> = _chatJumpToLatest.asStateFlow()
    private val phraseSendMutex = Mutex()

    /** Set by MainActivity so chat attachments can be read through its content resolver. */
    var attachmentReader: (Uri) -> java.io.InputStream? = { null }

    val chat = ChatController(
        scope = viewModelScope,
        callRpc = { method, params, timeout -> wsClient.callRpc(method, params, timeout) },
        updates = wsClient.chatUpdates,
        openStream = { uri -> attachmentReader(uri) },
        // Not known yet (reconnecting, or disconnected) is not "outdated": the request itself then fails.
        downloadSupported = { capabilitiesGeneration != connectionGeneration || "file.download.v1" in _gatewayCapabilities.value },
    )

    val update = app.cmuxpocket.update.UpdateManager(
        scope = viewModelScope,
        callRpc = { method, params, timeout -> wsClient.callRpc(method, params, timeout) },
    )

    // Capabilities are cleared on disconnect; keep the last known answer so the screen does not flip.
    private val _chatSupported = MutableStateFlow(false)
    val chatSupported: StateFlow<Boolean> = _chatSupported.asStateFlow()
    private val chatModes = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val chatForeground = MutableStateFlow(true)

    val chatMode: StateFlow<Boolean> = combine(_selectedSurfaceId, chatModes, _chatSupported) { sid, modes, supported ->
        supported && sid != null && modes[sid] == true
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setChatMode(enabled: Boolean) {
        val sid = _selectedSurfaceId.value ?: return
        chatModes.update { it + (sid to enabled) }
    }

    fun setChatForeground(foreground: Boolean) { chatForeground.value = foreground }

    private val visibility = combine(chatForeground, chatMode, _selectedSurfaceId) { fg, mode, sid -> clientVisibility(fg, mode, sid) }
        .distinctUntilChanged()

    private fun currentVisibility() = clientVisibility(chatForeground.value, chatMode.value, _selectedSurfaceId.value)

    private fun findSurface(workspaces: List<WorkspaceInfo>, sid: String?): SurfaceInfo? =
        sid?.let { id -> workspaces.asSequence().flatMap { it.surfaces }.firstOrNull { it.id == id } }

    init {
        viewModelScope.launch {
            _gatewayCapabilities.collect { caps -> if (caps.isNotEmpty()) _chatSupported.value = "chat.v1" in caps }
        }
        viewModelScope.launch {
            combine(_selectedSurfaceId, _workspaces) { sid, ws -> sid to findSurface(ws, sid) }.collect { (sid, surface) ->
                // Memoize only a true default. The Gateway lists surfaces before cmux's agent lifecycle is merged,
                // so a first look can miss agent_kind; staying unmemoized lets a later update open chat, while an
                // explicit setChatMode choice is memoized as before and keeps winning.
                if (sid != null && surface != null && sid !in chatModes.value && defaultChatMode(surface)) {
                    chatModes.update { it + (sid to true) }
                }
            }
        }
        viewModelScope.launch {
            val status = combine(_workspaces, _selectedSurfaceId) { ws, sid ->
                findSurface(ws, sid)?.agentStatus() ?: SurfaceAgentStatus.UNKNOWN
            }.distinctUntilChanged()
            combine(_selectedSurfaceId, _syncPhase, chatMode, chatForeground, status) { sid, phase, mode, fg, st ->
                chat.bind(sid, phase == AppSyncPhase.READY, mode && fg, st)
            }.collect {}
        }
        viewModelScope.launch {
            visibility.collect { v ->
                if (chatPausedWidth?.first != v.surfaceId) chatPausedWidth = null
                if (v.view == "chat") pausePhoneWidthForChat() else resumePhoneWidthAfterChat()
            }
        }
        viewModelScope.launch {
            visibility.collect { v ->
                if (_syncPhase.value == AppSyncPhase.READY) wsClient.sendVisibility(v.visible, v.view, v.surfaceId)
            }
        }
    }

    init {
        // 1. Collect RenderGrid delta/full frames, validate consistency and route
        viewModelScope.launch {
            wsClient.renderGridEvents.collect { envelope ->
                val frame = envelope.frame
                val result = sessionStore.routeFrame(envelope)
                when (result) {
                    FrameApplyResult.BASELINE_APPLIED -> {
                        // Baseline successfully restored -> release recovery barrier single-flight lock
                        awaitingReplaySurfaces.remove(frame.surfaceId)
                        if (frame.surfaceId == _selectedSurfaceId.value) {
                            sessionStore.getSession(frame.surfaceId)?.let { session ->
                                _activeScreenState.value = session.engine.screenState.value
                            }
                        }
                    }
                    FrameApplyResult.DELTA_APPLIED -> {
                        if (frame.surfaceId == _selectedSurfaceId.value) {
                            sessionStore.getSession(frame.surfaceId)?.let { session ->
                                _activeScreenState.value = session.engine.screenState.value
                            }
                        }
                    }
                    FrameApplyResult.DUPLICATE -> {
                        Log.d(tag, "Dropped duplicate frame for ${frame.surfaceId}, seq=${frame.stateSeq}")
                    }
                    FrameApplyResult.NEED_REPLAY -> {
                        Log.w(tag, "Gap, epoch mismatch, or history jump on ${frame.surfaceId}, requesting single-flight replay")
                        if (frame.surfaceId == _selectedSurfaceId.value) {
                            sessionStore.getSession(frame.surfaceId)?.let { session ->
                                _activeScreenState.value = session.engine.screenState.value
                            }
                        }
                        requestSingleFlightReplay(frame.surfaceId)
                    }
                }
                if (result == FrameApplyResult.BASELINE_APPLIED) {
                    onAuthoritativeFrame(
                        surfaceId = frame.surfaceId,
                        columns = frame.columns,
                        rows = frame.rows,
                        receivedAtNanos = envelope.receivedNanos,
                    )
                }
            }
        }

        viewModelScope.launch {
            wsClient.workspaceEvents.collect { data ->
                val decision = mutationTracker.handleWorkspaceEvent(data, connectionGeneration, json)
                when (decision) {
                    is MutationEventDecision.ApplyFullWorkspaces -> {
                        updateWorkspaces(decision.workspaces)
                    }
                    is MutationEventDecision.SuppressReload -> {
                        Log.d(tag, "Suppressed duplicate reload for matching action: ${decision.actionType}")
                    }
                    is MutationEventDecision.TriggerReload -> {
                        Log.d(tag, "Triggering workspace reload: reason=${decision.reason.name}")
                        reloadWorkspaces()
                    }
                }
            }
        }

        viewModelScope.launch { wsClient.needsMeEvents.collect { applyNeedsMe(it) } }
        viewModelScope.launch {
            wsClient.needsMeAlertEvents.collect { data -> parseNeedsMeAlert(data)?.let { _needsMeAlerts.emit(it) } }
        }

        viewModelScope.launch {
            wsClient.agentCompletionEvents.collect { data ->
                runCatching {
                    json.decodeFromJsonElement(AgentSessionCompleted.serializer(), data)
                }.onSuccess { completion ->
                    _agentSessionCompletions.emit(completion)
                }.onFailure { error ->
                    Log.w(tag, "Ignoring malformed agent completion event", error)
                }
            }
        }

        // 2. Watch connection status & advance lifecycle phases
        viewModelScope.launch {
            wsClient.connectionEvents.collect { (_, status) ->
                when (status) {
                    ConnectionStatus.CONNECTING -> {
                        _connectionReadiness.value = _connectionReadiness.value.copy(
                            step = ConnectionStep.NETWORK,
                            started = true,
                            problem = null,
                        )
                        _syncPhase.value = AppSyncPhase.CONNECTING
                        _statusMessage.value = "Connecting..."
                    }
                    ConnectionStatus.AUTHENTICATING -> {
                        _connectionReadiness.value = _connectionReadiness.value.copy(
                            step = ConnectionStep.AUTHENTICATION,
                            started = true,
                            problem = null,
                        )
                        _syncPhase.value = AppSyncPhase.AUTHENTICATING
                        _statusMessage.value = "Authenticating..."
                    }
                    ConnectionStatus.CONNECTED -> {
                        reachedConnected = true
                        update.onConnected()
                        announcedFailureRes = null
                        clearConnectionFailureNotice()
                        reconnectJob?.cancel()
                        reconnectJob = null
                        _syncPhase.value = AppSyncPhase.SYNCING
                        _statusMessage.value = "Syncing workspaces..."
                        connectionGeneration++
                        awaitingReplaySurfaces.clear()
                        mutationTracker.reset(connectionGeneration)
                        subscribeAndBootstrap(connectionGeneration)
                    }
                    ConnectionStatus.ERROR -> {
                        currentBootstrapJob?.cancel()
                        connectionGeneration++
                        val authFailed = wsClient.connectionFailure == ConnectionFailure.AUTHENTICATION
                        val authTimedOut = wsClient.connectionFailure == ConnectionFailure.AUTHENTICATION_TIMEOUT
                        _connectionReadiness.value = _connectionReadiness.value.copy(
                            step = if (authFailed || authTimedOut) ConnectionStep.AUTHENTICATION else ConnectionStep.NETWORK,
                            started = true,
                            problem = when (wsClient.connectionFailure) {
                                ConnectionFailure.AUTHENTICATION -> "Gateway rejected the token"
                                ConnectionFailure.AUTHENTICATION_TIMEOUT -> "Gateway did not answer authentication"
                                ConnectionFailure.TLS -> "Could not establish a trusted HTTPS connection"
                                ConnectionFailure.DNS -> "Gateway hostname could not be resolved"
                                else -> "Cannot reach the Gateway"
                            },
                            problemRes = when (wsClient.connectionFailure) {
                                ConnectionFailure.AUTHENTICATION -> R.string.conn_err_auth_rejected
                                ConnectionFailure.AUTHENTICATION_TIMEOUT -> R.string.conn_err_auth_timeout
                                ConnectionFailure.TLS -> R.string.conn_err_tls
                                ConnectionFailure.DNS -> R.string.conn_err_dns
                                else -> R.string.conn_err_unreachable
                            },
                        )
                        _syncPhase.value = AppSyncPhase.DISCONNECTED
                        _statusMessage.value = _connectionReadiness.value.summary
                        awaitingReplaySurfaces.clear()
                        mutationTracker.clear()
                        handleConnectionLost()
                        val failureRes = _connectionReadiness.value.problemRes ?: R.string.conn_err_unreachable
                        if (authFailed || !reachedConnected) {
                            publishConnectionFailure(failureRes)
                        }
                        scheduleReconnect(authRejected = authFailed)
                    }
                    ConnectionStatus.DISCONNECTED -> {
                        currentBootstrapJob?.cancel()
                        connectionGeneration++
                        if (connectionValidationError != null || _connectionReadiness.value.started) {
                            _connectionReadiness.value = _connectionReadiness.value.copy(
                                problem = connectionValidationError ?: "Gateway disconnected",
                                problemRes = if (connectionValidationError != null) null else R.string.conn_err_disconnected,
                            )
                        }
                        _syncPhase.value = AppSyncPhase.DISCONNECTED
                        _statusMessage.value = connectionValidationError ?: "Disconnected"
                        awaitingReplaySurfaces.clear()
                        mutationTracker.clear()
                        handleConnectionLost()
                        scheduleReconnect()
                    }
                }
            }
        }

        // 3. React to selected surface changes
        viewModelScope.launch {
            _selectedSurfaceId.collect { surfaceId ->
                currentScreenCollectorJob?.cancel()
                if (surfaceId != null) {
                    val session = sessionStore.getOrCreateSession(surfaceId)
                    _activeScreenState.value = session.engine.screenState.value
                    currentScreenCollectorJob = viewModelScope.launch {
                        session.engine.screenState.collect { state ->
                            _activeScreenState.value = state
                        }
                    }
                } else {
                    _activeScreenState.value = TerminalScreenState()
                }
            }
        }
    }

    private fun requestSingleFlightReplay(surfaceId: String) {
        if (awaitingReplaySurfaces.putIfAbsent(surfaceId, true) == null) {
            sessionStore.getSession(surfaceId)?.engine?.markAwaitingReplay()
            viewModelScope.launch {
                try {
                    wsClient.requestReplay(surfaceId)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to request replay for $surfaceId", e)
                    awaitingReplaySurfaces.remove(surfaceId)
                }
            }
        }
    }

    /**
     * Auto-connect entry. Re-entering the terminal page with the same target must not tear down
     * a live socket or a retry that is already in flight. [connect] remains the manual reconnect
     * and the config-switch path.
     */
    fun ensureConnected(host: String = "127.0.0.1", port: Int = 8088, token: String = "") {
        val target = ConnectionTarget(host, port, token)
        if (lastConnectionTarget == target && retainsCurrentAttempt()) return
        connect(host, port, token)
    }

    fun connect(host: String = "127.0.0.1", port: Int = 8088, token: String = "") {
        abandonForegroundProbe()
        manualDisconnect = true
        connectionValidationError = null
        reconnectJob?.cancel()
        reconnectJob = null
        announcedFailureRes = null
        clearConnectionFailureNotice()
        wsClient.disconnect()
        _connectionReadiness.value = ConnectionReadiness()
        _wakeState.value = CmuxWakeState.IDLE
        wakeTimeoutJob?.cancel()
        lastConnectionTarget = ConnectionTarget(host, port, token)
        reconnectAttempt = 0
        _reconnect.value = null
        manualDisconnect = false
        connectTarget(lastConnectionTarget!!)
    }

    private fun retainsCurrentAttempt(): Boolean {
        return when (wsClient.statusFlow.value) {
            ConnectionStatus.CONNECTED,
            ConnectionStatus.CONNECTING,
            ConnectionStatus.AUTHENTICATING -> true
            ConnectionStatus.ERROR,
            ConnectionStatus.DISCONNECTED -> reconnectJob?.isActive == true && !manualDisconnect
        }
    }

    private fun connectTarget(target: ConnectionTarget) {
        try {
            val url = ConnectionEndpoint.websocketUrl(target.host, target.port)
            _statusMessage.value = "Connecting to gateway..."
            wsClient.connect(url, target.token)
            // Last resort for an attempt whose outcome never arrives; a retry already pending is left alone.
            watchdogJob?.cancel()
            watchdogJob = viewModelScope.launch {
                delay(CONNECT_WATCHDOG_MS)
                if (wsClient.statusFlow.value != ConnectionStatus.CONNECTED) scheduleReconnect()
            }
        } catch (e: IllegalArgumentException) {
            manualDisconnect = true
            _reconnect.value = null
            connectionValidationError = e.message ?: "Invalid connection endpoint"
            wsClient.disconnect()
            _syncPhase.value = AppSyncPhase.DISCONNECTED
            _statusMessage.value = connectionValidationError!!
            _connectionReadiness.value = ConnectionReadiness(started = true, problem = connectionValidationError)
            publishConnectionFailure(message = connectionValidationError!!)
        }
    }

    /** Never gives up. Any later event finds the pending retry and leaves it alone. */
    private fun scheduleReconnect(authRejected: Boolean = false) {
        val target = lastConnectionTarget ?: return
        if (manualDisconnect || reconnectJob?.isActive == true) return
        if (authRejected) reconnectAttempt = ReconnectPolicy.slowestAttempt
        val delayMs = ReconnectPolicy.delayMillis(reconnectAttempt++, chatForeground.value)
        _reconnect.value = ReconnectState(System.nanoTime() + delayMs * 1_000_000, authRejected)
        _statusMessage.value = "Disconnected. Retrying in ${delayMs / 1_000}s..."
        reconnectJob = viewModelScope.launch {
            delay(delayMs)
            // Cleared first: a failure of the new attempt must be able to schedule the next one.
            reconnectJob = null
            replaceSocket(target)
        }
    }

    /**
     * Called when the activity returns to the foreground. A backgrounded process can keep a dead
     * socket behind a stale CONNECTED status, and a retry scheduled while backgrounded can still
     * be waiting for its backoff delay. Probe the live socket and recover
     * immediately instead of leaving the terminal on a stale screen.
     */
    fun onAppForegrounded() {
        fetchNeedsMe()
        fetchArtifacts() // pins can change from the web client and are not pushed
        if (wsClient.statusFlow.value == ConnectionStatus.CONNECTED) update.autoCheck()
        val target = lastConnectionTarget ?: return
        if (manualDisconnect) return
        when (wsClient.statusFlow.value) {
            // A pending retry on a live socket means the sync after connecting failed.
            ConnectionStatus.CONNECTED ->
                if (reconnectJob?.isActive == true) reconnectNow(target) else verifyConnectionAfterForeground(target)
            // The attempt ends by itself within 10 s; only make sure the next one follows quickly.
            ConnectionStatus.CONNECTING, ConnectionStatus.AUTHENTICATING -> reconnectAttempt = 0
            else -> reconnectNow(target)
        }
    }

    /** In the background a network change must not wake the radio; returning to the app reconnects. */
    fun onNetworkAction(action: NetworkAction) {
        if (!chatForeground.value) return
        when (action) {
            NetworkAction.NONE -> Unit
            NetworkAction.PROBE -> onAppForegrounded()
            NetworkAction.RECONNECT -> retryNow()
        }
    }

    /** Drops whatever is there and connects immediately, with the backoff starting over. */
    fun retryNow() {
        lastConnectionTarget?.let { reconnectNow(it) }
    }

    /** Gateway `usage.accounts`; the gateway serialises runs and allows ~25 s each. */
    suspend fun usageAccounts(fresh: Boolean): kotlinx.serialization.json.JsonElement =
        wsClient.callRpc(
            "usage.accounts",
            if (fresh) JsonObject(mapOf("fresh" to kotlinx.serialization.json.JsonPrimitive(true))) else JsonObject(emptyMap()),
            60_000,
        )

    private fun applyNeedsMe(root: kotlinx.serialization.json.JsonElement) {
        val parsed = app.cmuxpocket.needsme.parseNeedsMe(root)
        if (parsed == null) Log.w(tag, "Ignoring malformed needsMe payload") else _needsMe.value = parsed
    }

    /** One-shot fetch; the gateway pushes `needsMe.changed` only while visible, so no polling. */
    fun fetchNeedsMe() {
        if ("needs_me.v1" !in _gatewayCapabilities.value || wsClient.statusFlow.value != ConnectionStatus.CONNECTED) return
        viewModelScope.launch {
            try {
                applyNeedsMe(wsClient.callRpc("needsMe.get", JsonObject(emptyMap()), 10_000))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "needsMe.get failed", e)
            }
        }
    }

    /** One `artifacts.list` at a time, so an older answer never lands after the re-list that follows a pin. */
    suspend fun loadArtifacts() = artifactsMutex.withLock {
        if (wsClient.statusFlow.value != ConnectionStatus.CONNECTED) return@withLock
        try {
            val parsed = app.cmuxpocket.artifacts.parseArtifacts(wsClient.callRpc("artifacts.list", JsonObject(emptyMap()), 10_000))
            if (parsed != null) _artifacts.value = parsed
            _artifactsError.value = if (parsed == null) app.cmuxpocket.artifacts.artifactsErrorText(null) else null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(tag, "artifacts.list failed", e)
            _artifactsError.value = app.cmuxpocket.artifacts.artifactsErrorText(e.message)
        }
    }

    fun fetchArtifacts() {
        viewModelScope.launch { loadArtifacts() }
    }

    fun pinArtifact(url: String, pinned: Boolean, title: String, onError: (String) -> Unit) {
        viewModelScope.launch {
            try {
                wsClient.callRpc(
                    "artifacts.pin",
                    JsonObject(
                        mapOf(
                            "url" to kotlinx.serialization.json.JsonPrimitive(url),
                            "pinned" to kotlinx.serialization.json.JsonPrimitive(pinned),
                            "title" to kotlinx.serialization.json.JsonPrimitive(title),
                        ),
                    ),
                    10_000,
                )
                loadArtifacts()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "artifacts.pin failed", e)
                onError(app.cmuxpocket.artifacts.artifactsErrorText(e.message))
            }
        }
    }

    private fun verifyConnectionAfterForeground(target: ConnectionTarget) {
        if (foregroundProbeJob?.isActive == true) return
        val generation = connectionGeneration
        foregroundProbeJob = viewModelScope.launch {
            if (wsClient.isAlive()) return@launch
            Log.i(tag, "Liveness probe failed; reconnecting")
            if (probeFailureShouldReconnect(
                    probeGeneration = generation,
                    currentGeneration = connectionGeneration,
                    manualDisconnect = manualDisconnect,
                    sameTarget = lastConnectionTarget == target,
                    status = wsClient.statusFlow.value,
                )
            ) {
                reconnectNow(target)
            }
        }
    }

    /** Replaces a stale attempt with a fresh connection now, instead of waiting out a backoff. */
    private fun reconnectNow(target: ConnectionTarget) {
        if (manualDisconnect || lastConnectionTarget != target) return
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
        replaceSocket(target)
    }

    private fun replaceSocket(target: ConnectionTarget) {
        if (manualDisconnect || lastConnectionTarget != target) return
        connectionGeneration++
        abandonForegroundProbe()
        _reconnect.value = ReconnectState(retryAtNanos = null)
        wsClient.discardSocket()
        connectTarget(target)
    }

    private fun abandonForegroundProbe() {
        foregroundProbeJob?.cancel()
        foregroundProbeJob = null
    }


    fun scrollTerminal(deltaLines: Double) {
        val surfaceId = _selectedSurfaceId.value ?: return
        if (deltaLines == 0.0) return
        if (pendingScrollSurfaceId != surfaceId) {
            pendingScrollSurfaceId = surfaceId
            pendingScrollLines = 0.0
        }
        pendingScrollLines += deltaLines
        if (scrollDeliveryJob?.isActive == true) return

        scrollDeliveryJob = viewModelScope.launch {
            while (pendingScrollLines != 0.0) {
                val targetSurfaceId = pendingScrollSurfaceId ?: break
                val lines = pendingScrollLines
                pendingScrollLines = 0.0
                try {
                    wsClient.scrollTerminal(targetSurfaceId, lines)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to scroll surface $targetSurfaceId", e)
                }
            }
        }
    }

    fun wakeCmux() {
        if (_wakeState.value == CmuxWakeState.WAKING || _wakeState.value == CmuxWakeState.SYNCING) return
        val host = _connectionReadiness.value.hostStatus ?: return
        if (!host.cmuxInstalled || !host.canWake) return

        _wakeState.value = CmuxWakeState.WAKING
        _statusMessage.value = "Waking cmux on Mac..."
        viewModelScope.launch {
            try {
                wsClient.wakeCmux()
                // A workspace sync can arrive before this coroutine resumes; the
                // tree collector already settled the state in that case.
                if (_wakeState.value != CmuxWakeState.WAKING) return@launch
                _wakeState.value = CmuxWakeState.SYNCING
                _statusMessage.value = "Waiting for cmux to start..."
                wakeTimeoutJob?.cancel()
                wakeTimeoutJob = viewModelScope.launch {
                    delay(WAKE_TIMEOUT_MS)
                    if (_wakeState.value == CmuxWakeState.WAKING || _wakeState.value == CmuxWakeState.SYNCING) {
                        _wakeState.value = CmuxWakeState.FAILED
                        _statusMessage.value = "cmux did not respond; retry from the wake card"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(tag, "Failed to wake cmux", e)
                _wakeState.value = CmuxWakeState.FAILED
                _statusMessage.value = "Failed to wake cmux: ${e.message}"
            }
        }
    }

    /** Re-reads `mobile.host.status` without reconnecting (version card and upgrade guide). */
    fun refreshHostStatus() {
        if (_hostStatusRefreshing.value) return
        val generation = connectionGeneration
        viewModelScope.launch {
            _hostStatusRefreshing.value = true
            try {
                val statusJson = wsClient.callRpc("mobile.host.status") as? JsonObject ?: return@launch
                if (generation != connectionGeneration) return@launch
                val status = decodeHostStatus(statusJson)
                // Host capabilities can change when cmux starts without reconnecting.
                _gatewayCapabilities.value = status.capabilities.toSet()
                capabilitiesGeneration = generation
                _connectionReadiness.value = _connectionReadiness.value.copy(
                    hostStatus = status,
                )
                _selectedSurfaceId.value?.let { maybeApplyDefaultPhoneWidth(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "Failed to refresh host status", e)
                _statusMessage.value = "Unable to read Gateway version: ${e.message}"
            } finally {
                _hostStatusRefreshing.value = false
            }
        }
    }

    fun disconnect() {
        abandonForegroundProbe()
        manualDisconnect = true
        connectionValidationError = null
        lastConnectionTarget = null
        reconnectAttempt = 0
        _reconnect.value = null
        reconnectJob?.cancel()
        reconnectJob = null
        wakeTimeoutJob?.cancel()
        _wakeState.value = CmuxWakeState.IDLE
        clearConnectionFailureNotice()
        wsClient.disconnect()
        awaitingReplaySurfaces.clear()
        mutationTracker.clear()
        handleConnectionLost()
    }

    private suspend fun refreshWorkspacesInternal(generation: Long = connectionGeneration): List<WorkspaceInfo>? {
        return try {
            val wsElement = wsClient.callRpc("mobile.workspace.list")
            if (generation == connectionGeneration) {
                val listResp = json.decodeFromJsonElement(WorkspaceListResponse.serializer(), wsElement)
                updateWorkspaces(listResp.workspaces)
                listResp.workspaces
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to refresh workspaces", e)
            null
        }
    }

    fun reloadWorkspaces() {
        val gen = connectionGeneration
        viewModelScope.launch {
            refreshWorkspacesInternal(gen)
        }
    }

    private fun subscribeAndBootstrap(generation: Long) {
        currentBootstrapJob?.cancel()
        currentBootstrapJob = viewModelScope.launch {
            var handshakeStatus: GatewayHostStatus? = null
            try {
                val handshake = verifyGatewayConnection(
                    // The Gateway runs up to two cmux commands per answer, 3 s each.
                    callRpc = { method -> wsClient.callRpc(method, timeoutMillis = 10_000) },
                    subscribe = {
                        wsClient.subscribeEvents(listOf("terminal.render_grid", "mobile.sync.delta", "workspace.tree", "agent.session.completed", "needsMe.changed", "needsMe.alert"))
                    },
                    onStep = { step ->
                        _connectionReadiness.value = _connectionReadiness.value.copy(
                            step = step,
                            started = true,
                            problem = null,
                        )
                    },
                    onHostStatus = { status ->
                        handshakeStatus = status
                        _connectionReadiness.value = _connectionReadiness.value.copy(hostStatus = status)
                    },
                    onCapabilities = { capabilities ->
                        if (generation == connectionGeneration) {
                            _gatewayCapabilities.value = capabilities
                            capabilitiesGeneration = generation
                        }
                    },
                )
                if (generation == connectionGeneration) {
                    updateWorkspaces(handshake.workspaces, syncReconciledFocus = false)
                    _selectedSurfaceId.value?.let { surfaceId ->
                        wsClient.focusSurface(surfaceId)
                        requestSingleFlightReplay(surfaceId)
                    }
                    _syncPhase.value = AppSyncPhase.READY
                    reconnectAttempt = 0
                    _reconnect.value = null
                    // Gateway state is per-connection (defaults visible/terminal): always re-send, after READY so
                    // a change made during sync (dropped by the READY-gated collector) is not lost.
                    currentVisibility()
                        .let { wsClient.sendVisibility(it.visible, it.view, it.surfaceId) }
                    _statusMessage.value = "Ready"
                    fetchNeedsMe()
                    fetchArtifacts()
                    _connectionReadiness.value = ConnectionReadiness(
                        step = ConnectionStep.READY,
                        started = true,
                        workspaceCount = handshake.workspaces.size,
                        terminalCount = handshake.workspaces.sumOf { ws -> ws.surfaces.count { it.type == "terminal" } },
                        hostStatus = handshake.hostStatus,
                    )
                    Log.i(tag, "Bootstrap complete for generation $generation! Total workspaces=${handshake.workspaces.size}")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (generation == connectionGeneration) {
                    Log.e(tag, "Failed in bootstrap", e)
                    val host = handshakeStatus ?: _connectionReadiness.value.hostStatus
                    // A busy cmux also reports "not running": keep the open session and retry before believing it.
                    val believeStopped = _workspaces.value.isEmpty() || reconnectAttempt >= 2
                    if (host != null && host.cmuxInstalled && !host.cmuxRunning && believeStopped) {
                        // The Gateway is healthy; a stopped cmux app is a recoverable
                        // state with its own wake card, not a red connection failure.
                        updateWorkspaces(emptyList(), syncReconciledFocus = false)
                        _syncPhase.value = AppSyncPhase.READY
                        _statusMessage.value = "Mac online · cmux not running"
                        _connectionReadiness.value = _connectionReadiness.value.copy(
                            step = ConnectionStep.READY,
                            started = true,
                            problem = null,
                            workspaceCount = 0,
                            terminalCount = 0,
                            hostStatus = host,
                        )
                        reconnectAttempt = 0
                        _reconnect.value = null
                        // The Gateway only pushes a tree that changed, so a cmux that was merely busy is never announced.
                        while (generation == connectionGeneration && _workspaces.value.isEmpty()) {
                            delay(CMUX_STOPPED_POLL_MS)
                            chatForeground.first { it }
                            try {
                                wsClient.callRpc("mobile.workspace.list", timeoutMillis = 10_000)
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.d(tag, "cmux still unavailable", e)
                            }
                        }
                        // The failed handshake may have skipped subscribe / focus / replay / visibility: run all of it.
                        if (generation == connectionGeneration) subscribeAndBootstrap(generation)
                    } else {
                        _syncPhase.value = AppSyncPhase.DISCONNECTED
                        _statusMessage.value = "Bootstrap failed: ${e.message}"
                        _connectionReadiness.value = _connectionReadiness.value.failed(
                            message = when (_connectionReadiness.value.step) {
                                ConnectionStep.WORKSPACES -> "Gateway connected, but cmux workspaces are unavailable"
                                ConnectionStep.GATEWAY -> "Gateway did not complete the readiness handshake"
                                else -> "Workspace synchronization failed"
                            },
                            resId = when (_connectionReadiness.value.step) {
                                ConnectionStep.WORKSPACES -> R.string.conn_err_workspaces_unavailable
                                ConnectionStep.GATEWAY -> R.string.conn_err_handshake_incomplete
                                else -> R.string.conn_err_sync_failed
                            }
                        )
                        // The socket is fine, so nothing else would ever try again.
                        scheduleReconnect()
                    }
                }
            }
        }
    }

    fun updateWorkspaces(list: List<WorkspaceInfo>, syncReconciledFocus: Boolean = true) {
        val prevSurfaceId = _selectedSurfaceId.value
        _workspaces.value = list
        if (_wakeState.value != CmuxWakeState.IDLE) {
            wakeTimeoutJob?.cancel()
            _wakeState.value = CmuxWakeState.IDLE
            refreshHostStatus()
        }
        if (_connectionReadiness.value.step == ConnectionStep.READY) {
            _connectionReadiness.value = _connectionReadiness.value.copy(
                workspaceCount = list.size,
                terminalCount = list.sumOf { ws -> ws.surfaces.count { it.type == "terminal" } },
            )
        }
        if (list.isNotEmpty() && _connectionReadiness.value.cmuxStopped) {
            // cmux came back without another bootstrap; refresh the reported host state.
            refreshHostStatus()
        }
        list.forEach { ws ->
            sessionStore.syncFromSurfaces(ws.surfaces, ws.stableKey)
        }
        val (newWorkspaceKey, newSurfaceId) = WorkspaceSelection.reconcile(
            workspaces = _workspaces.value,
            selectedWorkspaceKey = _selectedWorkspaceKey.value,
            selectedSurfaceId = _selectedSurfaceId.value,
        )
        _selectedWorkspaceKey.value = newWorkspaceKey
        _selectedSurfaceId.value = newSurfaceId
        val navigationApplied = applyPendingNotificationNavigation()

        // When enabled, sync focus to gateway whenever selection changes (including null -> new and old -> null/new).
        // A pending notification tap already dispatched its own focus, and the reconciled surface is the
        // wrong target once that tap moved the selection — syncing it would fight the tap.
        if (syncReconciledFocus && !navigationApplied && prevSurfaceId != _selectedSurfaceId.value) {
            val targetSurfaceId = _selectedSurfaceId.value
            prevSurfaceId?.let { releasePhoneWidth(it) }
            viewModelScope.launch {
                try {
                    wsClient.focusSurface(targetSurfaceId)
                    if (targetSurfaceId != null) {
                        requestSingleFlightReplay(targetSurfaceId)
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to update focus on selection reconciliation", e)
                }
            }
        }
    }

    /**
     * User-initiated workspace selection (dispatches focus and sync).
     */
    fun selectWorkspace(workspaceKey: String) {
        _selectedWorkspaceKey.value = workspaceKey
        val ws = _workspaces.value.firstOrNull { it.stableKey == workspaceKey }
        val firstSurface = ws?.surfaces?.firstOrNull { it.id == _selectedSurfaceId.value }
            ?: ws?.surfaces?.firstOrNull { it.type == "terminal" }
            ?: ws?.surfaces?.firstOrNull()
        userSelectSurface(firstSurface?.id)
    }

    /**
     * User-initiated surface selection (dispatches remote focus & single-flight replay).
     */
    fun selectSurface(surfaceId: String?) {
        userSelectSurface(surfaceId)
    }

    /** [chat] opens the tab in chat mode, applied when the tab is found (it may not be in the tree yet). */
    fun navigateToSurface(workspaceId: String?, surfaceId: String, chat: Boolean = false) {
        pendingNotificationWorkspaceId = workspaceId
        pendingNotificationSurfaceId = surfaceId
        pendingNotificationChat = chat
        Log.d(tag, "Pending navigation: workspace=$workspaceId surface=$surfaceId workspaces=${_workspaces.value.size}")
        applyPendingNotificationNavigation()
    }

    private fun applyPendingNotificationNavigation(): Boolean {
        val surfaceId = pendingNotificationSurfaceId ?: return false
        val workspace = WorkspaceSelection.locateSurface(
            workspaces = _workspaces.value,
            workspaceId = pendingNotificationWorkspaceId,
            surfaceId = surfaceId,
        ) ?: run {
            Log.d(tag, "Pending navigation waits for surface $surfaceId")
            return false
        }
        Log.d(tag, "Applying pending navigation: ${workspace.stableKey} / $surfaceId")
        pendingNotificationWorkspaceId = null
        pendingNotificationSurfaceId = null
        _selectedWorkspaceKey.value = workspace.stableKey
        userSelectSurface(surfaceId)
        if (pendingNotificationChat) {
            pendingNotificationChat = false
            chatModes.update { it + (surfaceId to true) }
            _chatJumpToLatest.update { it + 1 }
        }
        return true
    }

    private fun userSelectSurface(surfaceId: String?) {
        val previousSurfaceId = _selectedSurfaceId.value
        if (previousSurfaceId != null && previousSurfaceId != surfaceId) {
            releasePhoneWidth(previousSurfaceId)
        }
        if (surfaceId == null) {
            _selectedSurfaceId.value = null
            viewModelScope.launch {
                try {
                    wsClient.focusSurface(null)
                } catch (e: Exception) {
                    Log.w(tag, "focusSurface null error", e)
                }
            }
            return
        }
        _selectedSurfaceId.value = surfaceId
        maybeApplyDefaultPhoneWidth(surfaceId)
        viewModelScope.launch {
            try {
                wsClient.focusSurface(surfaceId)
                requestSingleFlightReplay(surfaceId)
            } catch (e: Exception) {
                Log.w(tag, "focusSurface error", e)
            }
        }
    }

    fun createWorkspace(name: String? = null, initialTerminal: Boolean = true) {
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "workspace_created")
        viewModelScope.launch {
            try {
                _statusMessage.value = "Creating workspace..."
                val resp = wsClient.createWorkspace(name, initialTerminal, mutationId)
                mutationTracker.onRpcSuccess(mutationId, gen)
                refreshWorkspacesInternal(gen)
                resp.workspace?.let { newWs ->
                    selectWorkspace(newWs.stableKey)
                }
                _statusMessage.value = "Workspace created"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to create workspace", e)
                _statusMessage.value = "Failed to create workspace: ${e.message}"
            }
        }
    }

    fun renameWorkspace(workspaceKey: String, newName: String) {
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "workspace_renamed")
        viewModelScope.launch {
            try {
                _statusMessage.value = "Renaming workspace..."
                wsClient.renameWorkspace(workspaceKey, newName, mutationId)
                mutationTracker.onRpcSuccess(mutationId, gen)
                refreshWorkspacesInternal(gen)
                _statusMessage.value = "Workspace renamed"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to rename workspace", e)
                _statusMessage.value = "Failed to rename workspace: ${e.message}"
            }
        }
    }

    fun closeWorkspace(workspaceKey: String) {
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "workspace_closed")
        viewModelScope.launch {
            try {
                _statusMessage.value = "Closing workspace..."
                wsClient.closeWorkspace(workspaceKey, mutationId)
                mutationTracker.onRpcSuccess(mutationId, gen)
                refreshWorkspacesInternal(gen)
                _statusMessage.value = "Workspace closed"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to close workspace", e)
                _statusMessage.value = "Failed to close workspace: ${e.message}"
            }
        }
    }

    fun createSurface(
        workspaceKey: String? = _selectedWorkspaceKey.value,
        title: String? = null,
        cwd: String? = null,
        launchClaude: Boolean = false,
        prompt: String? = null,
        /** "b" / "c" / "d" picks claude-b/c/d; null = main account. Only sent with [launchClaude]. */
        account: String? = null,
        /** Called once on the main thread: null on success, the exception message on failure. */
        onResult: ((error: String?) -> Unit)? = null
    ) {
        val targetKey = workspaceKey ?: run { onResult?.invoke("No workspace selected"); return }
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "surface_created")
        viewModelScope.launch {
            var created = false
            try {
                _statusMessage.value = if (launchClaude) "Starting Claude..." else "Creating terminal tab..."
                val resp = wsClient.createSurface(
                    targetKey, title, mutationId, cwd, if (launchClaude) "claude" else null, prompt,
                    if (launchClaude) account else null
                )
                mutationTracker.onRpcSuccess(mutationId, gen)
                // The tab exists now; a later refresh/focus error must not invite a retry (a second tab).
                created = true
                onResult?.invoke(null)
                val newSurf = resp.surface
                val newSurfaceId = newSurf?.id
                val newWorkspaceKey = newSurf?.workspaceKey?.ifEmpty { targetKey } ?: targetKey

                if (newSurfaceId != null) {
                    // Before selecting: Claude has not reported yet, so the init collector would leave the new tab on the terminal.
                    if (launchClaude) chatModes.update { it + (newSurfaceId to true) }
                    _selectedWorkspaceKey.value = newWorkspaceKey
                    _selectedSurfaceId.value = newSurfaceId
                }
                refreshWorkspacesInternal(gen)
                if (newSurfaceId != null) {
                    _selectedWorkspaceKey.value = newWorkspaceKey
                    _selectedSurfaceId.value = newSurfaceId
                    try {
                        wsClient.focusSurface(newSurfaceId)
                        requestSingleFlightReplay(newSurfaceId)
                    } catch (e: Exception) {
                        Log.w(tag, "focusSurface error", e)
                    }
                }
                _statusMessage.value = if (launchClaude) "Claude tab created" else "Terminal tab created"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to create surface", e)
                _statusMessage.value = if (launchClaude) "Failed to start Claude: ${e.message}" else "Failed to create terminal tab: ${e.message}"
                if (!created) onResult?.invoke(e.message ?: e.toString())
            }
        }
    }

    fun closeSurface(surfaceId: String) {
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "surface_closed")
        viewModelScope.launch {
            try {
                _statusMessage.value = "Closing tab..."
                wsClient.closeSurface(surfaceId, _selectedWorkspaceKey.value, mutationId)
                mutationTracker.onRpcSuccess(mutationId, gen)
                releasePhoneWidth(surfaceId)
                sessionStore.removeSession(surfaceId)
                refreshWorkspacesInternal(gen)
                _statusMessage.value = "Tab closed"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to close surface", e)
                _statusMessage.value = "Failed to close tab: ${e.message}"
            }
        }
    }

    fun renameSurface(surfaceId: String, newTitle: String) {
        val gen = connectionGeneration
        val mutationId = java.util.UUID.randomUUID().toString()
        mutationTracker.registerTicket(mutationId, gen, "surface_renamed")
        viewModelScope.launch {
            try {
                _statusMessage.value = "Renaming tab..."
                wsClient.renameSurface(surfaceId, newTitle, _selectedWorkspaceKey.value, mutationId)
                mutationTracker.onRpcSuccess(mutationId, gen)
                sessionStore.getSession(surfaceId)?.title = newTitle
                refreshWorkspacesInternal(gen)
                _statusMessage.value = "Tab renamed"
            } catch (e: Exception) {
                mutationTracker.onRpcFailure(mutationId, gen)
                Log.e(tag, "Failed to rename surface", e)
                _statusMessage.value = "Failed to rename tab: ${e.message}"
            }
        }
    }

    fun sendInput(text: String, kind: TerminalInputKind = TerminalInputKind.TEXT) {
        sendInputToSurface(_selectedSurfaceId.value, text, kind)
    }

    /**
     * Sends input to the surface that owned the keyboard.
     *
     * A non-null [surfaceId] that is no longer selected is dropped so composed
     * IME text can never land in a tab the user switched away from.
     */
    fun sendInputToSurface(
        surfaceId: String?,
        text: String,
        kind: TerminalInputKind = TerminalInputKind.TEXT
    ) {
        val selected = _selectedSurfaceId.value
        if (surfaceId != null && surfaceId != selected) return
        val target = surfaceId ?: selected ?: return
        viewModelScope.launch {
            try {
                wsClient.sendTerminalInput(target, text, kind.wire)
            } catch (e: Exception) {
                Log.e(tag, "Failed to send input to surface $target", e)
            }
        }
    }

    /**
     * Sends a saved command phrase to the currently selected surface.
     *
     * Text and optional Enter keystroke execute sequentially inside one mutex-guarded
     * coroutine so rapid taps or bracketed paste on the host never interleave `TEXT`
     * and `\r` `KEY`.
     */
    fun sendCommandPhrase(content: String, autoEnter: Boolean) {
        if (content.isEmpty()) return
        val target = _selectedSurfaceId.value ?: return
        viewModelScope.launch {
            phraseSendMutex.withLock {
                try {
                    wsClient.sendTerminalInput(target, content, TerminalInputKind.TEXT.wire)
                    if (autoEnter) {
                        wsClient.sendTerminalInput(target, "\r", TerminalInputKind.KEY.wire)
                    }
                } catch (e: Exception) {
                    Log.e(tag, "Failed to send command phrase to surface $target", e)
                }
            }
        }
    }

    fun clearScrollback(surfaceId: String? = null) {
        sessionStore.clearScrollback(surfaceId)
        val activeId = _selectedSurfaceId.value
        if (surfaceId == null || surfaceId == activeId) {
            activeId?.let { id ->
                sessionStore.getSession(id)?.let { session ->
                    _activeScreenState.value = session.engine.screenState.value
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Phone-width terminal layout
    // ------------------------------------------------------------------

    /**
     * Enables or releases this client's viewport report for one surface.
     *
     * Enabling is explicit per surface and never restored silently: switching
     * surfaces, backgrounding the app, losing the connection or turning the
     * mode off releases the report so the host can return to the laptop grid.
     * The one exception is the chat view: it only pauses the mode (see [pausePhoneWidthForChat]).
     */
    fun setPhoneWidthEnabled(surfaceId: String, enabled: Boolean) {
        if (enabled && currentVisibility().view == "chat") return
        if (surfaceId.isNotBlank()) defaultAppliedSurfaces.add(surfaceId)
        if (!enabled) {
            releasePhoneWidth(surfaceId)
            return
        }
        if (surfaceId.isBlank()) return
        val current = _phoneWidthStates.value[surfaceId]
        if (current?.enabled == true) return
        // A clear is in flight. Let it settle instead of racing it with a new
        // report; the UI disables this action while restoring.
        if (current?.phase == PhoneWidthPhase.RESTORING) return
        if (!viewportResizeSupported()) {
            setPhoneWidthState(
                surfaceId,
                PhoneWidthState(phase = PhoneWidthPhase.UNSUPPORTED, notice = PhoneWidthNotice.UNSUPPORTED)
            )
            return
        }
        val baseline = baselineFor(surfaceId)
        if (baseline == null) {
            setPhoneWidthState(
                surfaceId,
                PhoneWidthState(phase = PhoneWidthPhase.FAILED, notice = PhoneWidthNotice.NO_BASELINE)
            )
            return
        }
        // Without real font/canvas metrics a request would be a guess (or the
        // computer's own grid), so refuse instead of pretending to adapt.
        val target = computePhoneWidthTarget(widthMetrics[surfaceId], baseline.second)
        if (target == null) {
            setPhoneWidthState(
                surfaceId,
                PhoneWidthState(phase = PhoneWidthPhase.FAILED, notice = PhoneWidthNotice.NO_BASELINE)
            )
            return
        }
        val state = PhoneWidthState(
            phase = PhoneWidthPhase.REQUESTING,
            basisColumns = baseline.first,
            basisRows = baseline.second,
            targetColumns = target.first,
            targetRows = target.second,
        )
        setPhoneWidthState(surfaceId, state)
        sendPhoneWidthReport(surfaceId, target.first, target.second, force = true)
    }

    /** Releases every surface's report (app backgrounded, connection ending). */
    fun releaseAllPhoneWidths() {
        val states = _phoneWidthStates.value
        val surfaces = (states.keys + reportedSurfaces).toSet()
        surfaces.forEach { releasePhoneWidth(it) }
    }

    /** The chat does not show the grid: stop the heartbeat and give the Mac its width back. */
    private fun pausePhoneWidthForChat() {
        val sid = _selectedSurfaceId.value
        val state = _phoneWidthStates.value[sid]
        if (sid != null && state?.enabled == true) chatPausedWidth = sid to state
        releaseAllPhoneWidths()
    }

    /** Back on the terminal: ask for the phone width again, once the release has settled. */
    private fun resumePhoneWidthAfterChat() {
        val (sid, paused) = chatPausedWidth ?: return
        val v = currentVisibility()
        if (!v.visible || v.view == "chat" || v.surfaceId != sid || widthMetrics[sid] == null) return
        if (_phoneWidthStates.value[sid]?.phase == PhoneWidthPhase.RESTORING) return
        chatPausedWidth = null
        // No frames arrive during the chat, so the screen on hand still has the phone's own columns.
        if (paused.basisColumns != null && paused.basisRows != null && sid !in macBasis) {
            macBasis[sid] = paused.basisColumns to paused.basisRows
        }
        setPhoneWidthEnabled(sid, true)
    }

    /** Font size or canvas size changed; refit after the gesture settles. */
    fun updatePhoneWidthMetrics(
        surfaceId: String,
        metrics: TerminalWidthMetrics?,
        autoRefitPaused: Boolean = false,
    ) {
        if (metrics == null) {
            widthMetrics.remove(surfaceId)
        } else {
            widthMetrics[surfaceId] = metrics
        }
        resumePhoneWidthAfterChat()
        maybeApplyDefaultPhoneWidth(surfaceId)
        val state = _phoneWidthStates.value[surfaceId] ?: return
        if (!state.enabled || metrics == null || autoRefitPaused) return
        val target = computePhoneWidthTarget(metrics, state.basisRows ?: state.basisColumns) ?: return
        if (target.first == state.targetColumns && target.second == state.targetRows) return
        setPhoneWidthState(
            surfaceId,
            state.copy(targetColumns = target.first, targetRows = target.second)
        )
        schedulePhoneWidthReport(surfaceId, target.first, target.second)
    }

    /** Applies the Settings default once per surface and connection. */
    fun setDefaultPhoneWidthMode(enabled: Boolean) {
        defaultPhoneWidthMode = enabled
        if (!enabled) defaultAppliedSurfaces.clear()
    }

    private fun maybeApplyDefaultPhoneWidth(surfaceId: String) {
        if (surfaceId.isBlank()) return
        val state = _phoneWidthStates.value[surfaceId]
        if (defaultPhoneWidthMode && state != null) {
            // Already explicitly chosen (or restoring): never override it.
            defaultAppliedSurfaces.add(surfaceId)
            return
        }
        val apply = shouldApplyDefaultPhoneWidth(
            defaultEnabled = defaultPhoneWidthMode,
            supported = viewportResizeSupported(),
            alreadyApplied = surfaceId in defaultAppliedSurfaces,
            hasState = state != null,
            hasMetrics = widthMetrics[surfaceId] != null,
            hasBaseline = baselineFor(surfaceId) != null,
        )
        if (apply) setPhoneWidthEnabled(surfaceId, true)
    }

    private fun viewportResizeSupported(): Boolean =
        _gatewayCapabilities.value.contains("terminal.viewport.v1")

    private fun baselineFor(surfaceId: String): Pair<Int, Int>? =
        macBasis[surfaceId]
            ?: _activeScreenState.value
                .takeIf { it.surfaceId == surfaceId && it.columns > 0 && it.rows > 0 }
                ?.let { it.columns to it.rows }

    private fun onAuthoritativeFrame(
        surfaceId: String,
        columns: Int,
        rows: Int,
        receivedAtNanos: Long,
    ) {
        if (columns <= 0 || rows <= 0) return
        val state = _phoneWidthStates.value[surfaceId]
        if (state == null || (!state.enabled && state.phase != PhoneWidthPhase.RESTORING)) {
            // Frames right after a release can still carry the narrowed grid;
            // only later full baselines are trustworthy as the computer basis.
            val invalidUntil = macBasisInvalidUntil[surfaceId] ?: 0L
            if (receivedAtNanos >= invalidUntil) {
                macBasis[surfaceId] = columns to rows
                macBasisInvalidUntil.remove(surfaceId)
            }
            return
        }
        if (!state.enabled) return
        val confirmedAfter = widthConfirmedAtNanos[surfaceId] ?: 0L
        val updated = phoneWidthStateWithFrame(
            state = state,
            columns = columns,
            rows = rows,
            receivedAtNanos = receivedAtNanos,
            confirmedAfterNanos = confirmedAfter,
        )
        if (updated != state) {
            setPhoneWidthState(surfaceId, updated)
        }
    }

    private fun schedulePhoneWidthReport(surfaceId: String, columns: Int, rows: Int) {
        widthRequestJobs.remove(surfaceId)?.cancel()
        widthRequestJobs[surfaceId] = viewModelScope.launch {
            // A pinch emits one font change per sample; only the last target is
            // worth a resize, so the debounce doubles as gesture coalescing.
            delay(PHONE_WIDTH_DEBOUNCE_MS)
            sendPhoneWidthReport(surfaceId, columns, rows)
        }
    }

    private fun sendPhoneWidthReport(
        surfaceId: String,
        columns: Int,
        rows: Int,
        force: Boolean = false,
    ) {
        val state = _phoneWidthStates.value[surfaceId] ?: return
        if (!state.enabled) return
        val targetColumns = columns.coerceIn(PHONE_WIDTH_MIN_COLUMNS, PHONE_WIDTH_MAX_COLUMNS)
        val targetRows = rows.coerceIn(PHONE_WIDTH_MIN_ROWS, PHONE_WIDTH_MAX_ROWS)
        if (!force &&
            state.phase == PhoneWidthPhase.ACTIVE &&
            state.effectiveColumns == targetColumns &&
            state.effectiveRows == targetRows
        ) {
            return
        }
        // From here on the report may have reached the Gateway even if the RPC
        // times out; release must still attempt a clear.
        reportedSurfaces.add(surfaceId)
        val generation = nextViewportGeneration()
        widthConfirmedAtNanos.remove(surfaceId)
        setPhoneWidthState(
            surfaceId,
            state.copy(
                phase = PhoneWidthPhase.REQUESTING,
                targetColumns = targetColumns,
                targetRows = targetRows,
                generation = generation,
                notice = PhoneWidthNotice.NONE,
            )
        )
        viewModelScope.launch {
            try {
                wsClient.requestViewportReport(surfaceId, targetColumns, targetRows, generation)
                widthConfirmedAtNanos[surfaceId] = System.nanoTime()
                val confirmed = _phoneWidthStates.value[surfaceId]
                if (confirmed?.enabled == true && confirmed.generation == generation) {
                    startPhoneWidthRenewal(surfaceId, targetColumns, targetRows, generation)
                }
                delay(PHONE_WIDTH_CONFIRM_GRACE_MS)
                val latest = _phoneWidthStates.value[surfaceId] ?: return@launch
                if (latest.generation != generation || latest.phase != PhoneWidthPhase.REQUESTING) {
                    return@launch
                }
                // No matching baseline arrived in the grace window. The host
                // still owns the grid; report what it actually shows instead of
                // claiming the requested size.
                val screen = _activeScreenState.value
                if (screen.surfaceId == surfaceId && screen.columns > 0) {
                    setPhoneWidthState(
                        surfaceId,
                        latest.copy(
                            phase = PhoneWidthPhase.ACTIVE,
                            effectiveColumns = screen.columns,
                            effectiveRows = screen.rows,
                        )
                    )
                } else {
                    setPhoneWidthState(
                        surfaceId,
                        latest.copy(phase = PhoneWidthPhase.FAILED, notice = PhoneWidthNotice.REQUEST_FAILED)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "Viewport report failed for $surfaceId", e)
                // Stop heartbeats: if the report did land, letting it lapse
                // restores the Mac grid instead of pinning it indefinitely.
                widthRenewalJobs.remove(surfaceId)?.cancel()
                val latest = _phoneWidthStates.value[surfaceId]
                if (latest != null && latest.generation == generation) {
                    setPhoneWidthState(
                        surfaceId,
                        latest.copy(phase = PhoneWidthPhase.FAILED, notice = PhoneWidthNotice.REQUEST_FAILED)
                    )
                }
            }
        }
    }

    /**
     * Renews an active report so the Gateway can tell a live phone from a
     * blackholed one. The Gateway stops renewing after a few missed beats and
     * lets the host TTL restore the Mac grid.
     */
    private fun startPhoneWidthRenewal(
        surfaceId: String,
        columns: Int,
        rows: Int,
        generation: Long,
    ) {
        widthRenewalJobs.remove(surfaceId)?.cancel()
        widthRenewalJobs[surfaceId] = viewModelScope.launch {
            while (isActive) {
                delay(PHONE_WIDTH_RENEW_INTERVAL_MS)
                chatForeground.first { it } // no heartbeat timer work while backgrounded
                val state = _phoneWidthStates.value[surfaceId] ?: break
                if (!state.enabled || state.generation != generation) break
                try {
                    wsClient.requestViewportReport(surfaceId, columns, rows, generation)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(tag, "Viewport heartbeat failed for $surfaceId", e)
                    widthRenewalJobs.remove(surfaceId)?.cancel()
                    val latest = _phoneWidthStates.value[surfaceId]
                    if (latest != null && latest.enabled && latest.generation == generation) {
                        setPhoneWidthState(
                            surfaceId,
                            latest.copy(phase = PhoneWidthPhase.FAILED, notice = PhoneWidthNotice.REQUEST_FAILED)
                        )
                    }
                    break
                }
            }
        }
    }

    private fun releasePhoneWidth(surfaceId: String) {
        widthRequestJobs.remove(surfaceId)?.cancel()
        widthRenewalJobs.remove(surfaceId)?.cancel()
        val state = _phoneWidthStates.value[surfaceId]
        if (!phoneWidthNeedsClear(state, reportedSurfaces.contains(surfaceId))) {
            setPhoneWidthState(surfaceId, PhoneWidthState())
            return
        }
        val generation = nextViewportGeneration()
        setPhoneWidthState(
            surfaceId,
            (state ?: PhoneWidthState()).copy(
                phase = PhoneWidthPhase.RESTORING,
                generation = generation,
            )
        )
        viewModelScope.launch {
            val cleared = runCatching {
                val response = wsClient.clearViewportReport(surfaceId, generation) as? JsonObject
                response?.get("cleared")?.jsonPrimitive?.booleanOrNull ?: true
            }.getOrElse {
                Log.w(tag, "Viewport clear failed for $surfaceId", it)
                false
            }
            // A newer enable/report owns the surface now; this response must
            // not erase its state or its lease.
            val latest = _phoneWidthStates.value[surfaceId] ?: return@launch
            val settled = settlePhoneWidthClear(latest, generation, cleared) ?: return@launch
            if (cleared) {
                reportedSurfaces.remove(surfaceId)
                macBasis.remove(surfaceId)
                macBasisInvalidUntil[surfaceId] = System.nanoTime() + MAC_BASIS_INVALIDATE_NANOS
            }
            setPhoneWidthState(surfaceId, settled)
            resumePhoneWidthAfterChat()
        }
    }

    private fun handleConnectionLost() {
        widthRequestJobs.values.forEach { it.cancel() }
        widthRequestJobs.clear()
        widthRenewalJobs.values.forEach { it.cancel() }
        widthRenewalJobs.clear()
        widthConfirmedAtNanos.clear()
        // The canvas metrics are local and survive a reconnect; keeping them
        // lets the mode be re-enabled without waiting for a layout change.
        reportedSurfaces.clear()
        chatPausedWidth = null
        defaultAppliedSurfaces.clear()
        macBasis.clear()
        macBasisInvalidUntil.clear()
        _gatewayCapabilities.value = emptySet()
        capabilitiesGeneration = -1
        _needsMe.value = null
        _artifacts.value = null
        _artifactsError.value = null
        _phoneWidthStates.value = emptyMap()
    }

    private fun nextViewportGeneration(): Long {
        lastViewportGeneration = maxOf(System.currentTimeMillis(), lastViewportGeneration + 1)
        return lastViewportGeneration
    }

    private fun setPhoneWidthState(surfaceId: String, state: PhoneWidthState) {
        val next = _phoneWidthStates.value.toMutableMap()
        if (state.phase == PhoneWidthPhase.OFF && state.notice == PhoneWidthNotice.NONE) {
            next.remove(surfaceId)
        } else {
            next[surfaceId] = state
        }
        _phoneWidthStates.value = next
    }

    fun acknowledgeConnectionFailure(epoch: Long) {
        if (epoch > acknowledgedConnectionFailureEpoch) {
            acknowledgedConnectionFailureEpoch = epoch
        }
    }

    private fun clearConnectionFailureNotice() {
        _connectionFailureNotice.value = null
    }

    private fun publishConnectionFailure(messageRes: Int) {
        if (announcedFailureRes == messageRes && _connectionFailureNotice.value?.messageRes == messageRes) return
        announcedFailureRes = messageRes
        failureNoticeEpoch++
        _connectionFailureNotice.value = ConnectionFailureNotice(epoch = failureNoticeEpoch, messageRes = messageRes)
    }

    private fun publishConnectionFailure(message: String) {
        announcedFailureRes = null
        failureNoticeEpoch++
        _connectionFailureNotice.value = ConnectionFailureNotice(epoch = failureNoticeEpoch, message = message)
    }

    private companion object {
        const val CMUX_STOPPED_POLL_MS = 5_000L
        const val CONNECT_WATCHDOG_MS = 15_000L
        const val PHONE_WIDTH_DEBOUNCE_MS = 300L
        const val PHONE_WIDTH_CONFIRM_GRACE_MS = 1_200L
        const val MAC_BASIS_INVALIDATE_NANOS = 700_000_000L
        const val PHONE_WIDTH_RENEW_INTERVAL_MS = 1_500L
    }
}

/** A connection failure the user should see once. Cleared when the socket recovers. */
data class ConnectionFailureNotice(
    val epoch: Long,
    val messageRes: Int? = null,
    val message: String? = null,
)

/** How long the wake card waits for the Gateway's `workspace.tree` sync. */
private const val WAKE_TIMEOUT_MS = 15_000L
