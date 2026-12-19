package app.cmuxpocket.transport

import app.cmuxpocket.engine.NumericTraceHelper
import app.cmuxpocket.protocol.*
import app.cmuxpocket.diagnostics.DiagnosticsManager
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import okhttp3.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    AUTHENTICATING,
    CONNECTED,
    ERROR
}

data class ConnectionEvent(val attempt: Long, val status: ConnectionStatus)

enum class ConnectionFailure {
    NETWORK,
    AUTHENTICATION,
    AUTHENTICATION_TIMEOUT,
    TLS,
    DNS,
}

class CmuxWebSocketClient(
    private val scope: CoroutineScope,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
) : WebSocketListener() {

    private val tag = "CmuxWebSocketClient"

    private val okHttpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var lastInboundNanos = System.nanoTime()
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()

    private val _statusFlow = MutableStateFlow<ConnectionStatus>(ConnectionStatus.DISCONNECTED)
    val statusFlow: StateFlow<ConnectionStatus> = _statusFlow.asStateFlow()

    private var attempt = 0L
    private val _connectionEvents = MutableStateFlow(ConnectionEvent(0, ConnectionStatus.DISCONNECTED))
    /** Like [statusFlow], but two failures in a row differ, so a StateFlow collector cannot miss the second. */
    val connectionEvents: StateFlow<ConnectionEvent> = _connectionEvents.asStateFlow()

    @Synchronized
    private fun setStatus(status: ConnectionStatus) {
        _statusFlow.value = status
        _connectionEvents.value = ConnectionEvent(attempt, status)
    }

    var connectionFailure: ConnectionFailure? = null
        private set

    private val _renderGridEvents = MutableSharedFlow<RenderFrameEnvelope>(extraBufferCapacity = 128)
    val renderGridEvents: SharedFlow<RenderFrameEnvelope> = _renderGridEvents.asSharedFlow()

    private val _workspaceEvents = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
    val workspaceEvents: SharedFlow<JsonObject> = _workspaceEvents.asSharedFlow()
    private val _agentCompletionEvents = MutableSharedFlow<JsonObject>(extraBufferCapacity = 32)
    val agentCompletionEvents: SharedFlow<JsonObject> = _agentCompletionEvents.asSharedFlow()
    private val _needsMeEvents = MutableSharedFlow<JsonObject>(extraBufferCapacity = 8)
    val needsMeEvents: SharedFlow<JsonObject> = _needsMeEvents.asSharedFlow()
    private val _needsMeAlertEvents = MutableSharedFlow<JsonObject>(extraBufferCapacity = 8)
    val needsMeAlertEvents: SharedFlow<JsonObject> = _needsMeAlertEvents.asSharedFlow()

    private val _chatUpdates = MutableSharedFlow<JsonObject>(extraBufferCapacity = 32)
    val chatUpdates: SharedFlow<JsonObject> = _chatUpdates.asSharedFlow()

    private data class InboundMessage(
        val socket: WebSocket,
        val text: String,
        val receivedNanos: Long
    )

    private val inboundChannel = Channel<InboundMessage>(capacity = 128)
    private val traceIdGenerator = AtomicLong(1L)

    init {
        scope.launch(Dispatchers.Default) {
            for (msg in inboundChannel) {
                if (msg.socket !== webSocket) continue
                processInboundMessage(msg.text, msg.receivedNanos)
            }
        }
    }

    private var authToken: String = ""
    private var isAuthCompleted = false
    private var connectionTimeoutJob: Job? = null

    /**
     * Identity this connection uses for viewport reports. It is regenerated per
     * connection so a delayed clear from an old socket cannot release the new
     * socket's report.
     */
    @Volatile
    var viewportClientId: String = newViewportClientId()
        private set

    private fun newViewportClientId(): String = "android-viewport-${UUID.randomUUID()}"

    // Locked with the socket callbacks: an instant failure must not arrive before [webSocket] is
    // assigned, or it is taken for a stale socket's and the attempt hangs until the timeout.
    @Synchronized
    fun connect(url: String, token: String) {
        viewportClientId = newViewportClientId()
        // Validate before publishing CONNECTING so rejected URLs remain disconnected.
        val request = Request.Builder().url(url).build()
        this.authToken = token
        this.isAuthCompleted = false
        connectionFailure = null
        attempt++
        setStatus(ConnectionStatus.CONNECTING)
        Log.i(tag, "Connecting to gateway...")
        DiagnosticsManager.log("WS", "Connecting to $url", listOf(token))

        webSocket = okHttpClient.newWebSocket(request, this)
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = scope.launch {
            delay(10_000)
            if (!isAuthCompleted) {
                val stage = if (_statusFlow.value == ConnectionStatus.AUTHENTICATING) {
                    ConnectionFailure.AUTHENTICATION_TIMEOUT
                } else {
                    ConnectionFailure.NETWORK
                }
                webSocket?.cancel()
                webSocket = null
                connectionFailure = stage
                setStatus(ConnectionStatus.ERROR)
            }
        }
    }

    fun disconnect() {
        Log.i(tag, "Disconnecting...")
        DiagnosticsManager.log("WS", "Disconnecting...")
        webSocket?.close(1000, "Normal Closure")
        releaseSocket()
        setStatus(ConnectionStatus.DISCONNECTED)
    }

    /**
     * Drops the current socket without publishing a status change. Used when the caller is
     * about to publish CONNECTING itself, so the UI never flashes a disconnection it did not
     * experience.
     */
    // Locked and detached before cancelling: otherwise the cancelled socket's onFailure can still
    // pass the identity check and publish a spurious ERROR.
    @Synchronized
    fun discardSocket() {
        val old = webSocket
        releaseSocket()
        old?.cancel()
    }

    /** Clears per-connection bookkeeping; the caller decides whether the socket is closed or cancelled. */
    private fun releaseSocket() {
        connectionTimeoutJob?.cancel()
        webSocket = null
        isAuthCompleted = false
        pendingRequests.forEach { (_, deferred) ->
            deferred.completeExceptionally(Exception("WebSocket disconnected"))
        }
        pendingRequests.clear()
    }

    @Synchronized
    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (this.webSocket !== webSocket) return
        Log.i(tag, "onOpen: WebSocket connection open. Sending auth frame...")
        setStatus(ConnectionStatus.AUTHENTICATING)
        val authReq = AuthRequest(type = "auth", token = authToken, clientId = "android-${UUID.randomUUID()}")
        val authJson = buildJsonObject {
            json.encodeToJsonElement(AuthRequest.serializer(), authReq).jsonObject.forEach { (k, v) -> put(k, v) }
            put("compression", "deflate")
        }.toString()
        webSocket.send(authJson)
        DiagnosticsManager.log("WS", "WebSocket onOpen: sent auth frame", listOf(authToken))
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (this.webSocket !== webSocket) return
        val receivedNanos = System.nanoTime()
        lastInboundNanos = receivedNanos
        runBlocking {
            inboundChannel.send(InboundMessage(webSocket, text, receivedNanos))
        }
    }


    override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
        if (this.webSocket !== webSocket) return
        val receivedNanos = System.nanoTime()
        lastInboundNanos = receivedNanos
        val text = try {
            inflateZlibUtf8(bytes.toByteArray())
        } catch (e: Exception) {
            Log.w(tag, "Dropping undecodable binary frame", e)
            return
        }
        runBlocking {
            inboundChannel.send(InboundMessage(webSocket, text, receivedNanos))
        }
    }

    private suspend fun processInboundMessage(text: String, receivedNanos: Long) {
        try {
            val jsonObject = json.parseToJsonElement(text).jsonObject

            // 1. Handle Auth Response
            if (!isAuthCompleted) {
                val msgType = jsonObject["type"]?.jsonPrimitive?.content
                if (msgType == "auth_ok") {
                    isAuthCompleted = true
                    connectionTimeoutJob?.cancel()
                    Log.i(tag, "Auth success! Changing status to CONNECTED")
                    setStatus(ConnectionStatus.CONNECTED)
                    DiagnosticsManager.log("AUTH", "Authentication success (CONNECTED)")
                    return
                } else if (msgType == "auth_error") {
                    Log.e(tag, "Auth error received from server")
                    connectionTimeoutJob?.cancel()
                    webSocket?.close(1008, "Authentication failed")
                    webSocket = null
                    connectionFailure = ConnectionFailure.AUTHENTICATION
                    setStatus(ConnectionStatus.ERROR)
                    DiagnosticsManager.log("AUTH", "Authentication failed (auth_error)")
                    return
                }
            }

            // 2. Handle Event Push
            val eventName = jsonObject["event"]?.jsonPrimitive?.content
            if (eventName != null) {
                val eventData = jsonObject["data"]
                if (eventName == "terminal.render_grid" && eventData != null) {
                    val frame = json.decodeFromJsonElement(MobileTerminalRenderGridFrame.serializer(), eventData)
                    val decodedNanos = System.nanoTime()
                    val traceId = traceIdGenerator.getAndIncrement()
                    NumericTraceHelper.logReceive(
                        traceId = traceId,
                        surfaceId = frame.surfaceId,
                        stateSeq = frame.stateSeq,
                        full = frame.full,
                        receivedNanos = receivedNanos
                    )
                    NumericTraceHelper.logDecode(
                        traceId = traceId,
                        surfaceId = frame.surfaceId,
                        stateSeq = frame.stateSeq,
                        receivedNanos = receivedNanos,
                        decodedNanos = decodedNanos
                    )
                    val envelope = RenderFrameEnvelope(
                        traceId = traceId,
                        frame = frame,
                        receivedNanos = receivedNanos,
                        decodedNanos = decodedNanos
                    )
                    _renderGridEvents.emit(envelope)
                } else if (eventName == "agent.session.completed" && eventData != null) {
                    _agentCompletionEvents.emit(eventData.jsonObject)
                } else if (eventName == "needsMe.changed" && eventData is JsonObject) {
                    _needsMeEvents.emit(eventData)
                } else if (eventName == "needsMe.alert" && eventData is JsonObject) {
                    _needsMeAlertEvents.emit(eventData)
                } else if (eventName == "chat.update" && eventData != null) {
                    _chatUpdates.emit(eventData.jsonObject)
                } else if ((eventName == "workspace.tree" || eventName == "mobile.sync.delta") && eventData != null) {
                    _workspaceEvents.emit(eventData.jsonObject)
                }
                return
            }

            // 3. Handle RPC Response
            val id = jsonObject["id"]?.jsonPrimitive?.content
            if (id != null) {
                val deferred = pendingRequests.remove(id)
                val result = jsonObject["result"]
                if (result != null) {
                    deferred?.complete(result)
                } else {
                    val error = jsonObject["error"]
                    deferred?.completeExceptionally(Exception("RPC Error: $error"))
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Error handling message", e)
        }
    }

    @Synchronized
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (this.webSocket !== webSocket) return
        Log.e(tag, "onFailure: WebSocket error", t)
        connectionTimeoutJob?.cancel()
        connectionFailure = when (t) {
            is javax.net.ssl.SSLException -> ConnectionFailure.TLS
            is java.net.UnknownHostException -> ConnectionFailure.DNS
            else -> ConnectionFailure.NETWORK
        }
        DiagnosticsManager.log("WS", "WebSocket error: ${t.message}")
        setStatus(ConnectionStatus.ERROR)
        pendingRequests.forEach { (_, deferred) ->
            deferred.completeExceptionally(t)
        }
        pendingRequests.clear()
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (this.webSocket !== webSocket) return
        webSocket.close(code, reason)
    }

    @Synchronized
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (this.webSocket !== webSocket) return
        Log.i(tag, "onClosed: code=$code, reason=$reason")
        connectionTimeoutJob?.cancel()
        pendingRequests.forEach { (_, deferred) ->
            deferred.completeExceptionally(Exception("Gateway disconnected"))
        }
        pendingRequests.clear()
        if (!isAuthCompleted && code == 1008) {
            connectionFailure = ConnectionFailure.AUTHENTICATION
            setStatus(ConnectionStatus.ERROR)
            return
        }
        DiagnosticsManager.log("WS", "WebSocket onClosed code=$code reason=$reason")
        setStatus(ConnectionStatus.DISCONNECTED)
    }

    suspend fun callRpc(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMillis: Long = 5_000,
    ): JsonElement {
        val reqId = UUID.randomUUID().toString()
        val rpcReq = JsonRpcRequest(id = reqId, method = method, params = params)
        val deferred = CompletableDeferred<JsonElement>()
        pendingRequests[reqId] = deferred

        val jsonStr = json.encodeToString(JsonRpcRequest.serializer(), rpcReq)
        Log.d(tag, "callRpc [$method] id=$reqId")
        DiagnosticsManager.log("RPC", "callRpc [$method] id=$reqId")
        val sent = webSocket?.send(jsonStr) ?: false
        if (!sent) {
            pendingRequests.remove(reqId)
            throw Exception("Failed to send RPC request: WebSocket not connected")
        }

        return try {
            withTimeoutOrNull(timeoutMillis) { deferred.await() }
                ?: throw java.io.IOException("Gateway request timed out")
        } finally {
            pendingRequests.remove(reqId)
        }
    }

    /**
     * True when the Gateway sends anything within the timeout. `diagnostics.stats` does not touch cmux,
     * so a slow cmux does not look like a dead socket; an RPC error from an older Gateway counts too.
     */
    suspend fun isAlive(): Boolean {
        val start = System.nanoTime()
        try {
            callRpc("diagnostics.stats")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return lastInboundNanos - start > 0
        }
    }

    suspend fun wakeCmux(background: Boolean = true): WakeCmuxResponse {
        val params = buildJsonObject {
            put("background", background)
        }
        val result = callRpc("mobile.host.wake_cmux", params)
        return json.decodeFromJsonElement(WakeCmuxResponse.serializer(), result)
    }

    suspend fun sendTerminalInput(surfaceId: String, text: String, inputKind: String = "text") {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("text", text)
            put("input_kind", inputKind)
            put("client_id", "android-client")
        }
        callRpc("mobile.terminal.input", params)
    }

    suspend fun scrollTerminal(surfaceId: String, deltaLines: Double, col: Int = 0, row: Int = 0) {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("delta_lines", deltaLines)
            put("col", col)
            put("row", row)
            put("client_id", "android-client")
        }
        callRpc("mobile.terminal.scroll", params)
    }

    suspend fun subscribeEvents(topics: List<String>) {
        val params = buildJsonObject {
            put("topics", buildJsonArray {
                topics.forEach { add(JsonPrimitive(it)) }
            })
            put("stream_id", UUID.randomUUID().toString())
        }
        callRpc("mobile.events.subscribe", params)
    }

    suspend fun createWorkspace(
        name: String? = null,
        initialTerminal: Boolean = true,
        mutationId: String = UUID.randomUUID().toString()
    ): WorkspaceCreateResponse {
        val params = buildJsonObject {
            if (!name.isNullOrBlank()) {
                put("name", name)
            }
            if (initialTerminal) {
                put("initial_surface", buildJsonObject {
                    put("type", "terminal")
                })
            }
            put("mutation_id", mutationId)
        }
        val result = callRpc("mobile.workspace.create", params)
        return json.decodeFromJsonElement(WorkspaceCreateResponse.serializer(), result)
    }

    suspend fun renameWorkspace(
        workspaceKey: String,
        name: String,
        mutationId: String = UUID.randomUUID().toString()
    ): WorkspaceRenameResponse {
        val params = buildJsonObject {
            put("workspace_key", workspaceKey)
            put("workspace_id", workspaceKey)
            put("name", name)
            put("title", name)
            put("mutation_id", mutationId)
        }
        val result = callRpc("mobile.workspace.rename", params)
        return json.decodeFromJsonElement(WorkspaceRenameResponse.serializer(), result)
    }

    suspend fun closeWorkspace(
        workspaceKey: String,
        mutationId: String = UUID.randomUUID().toString()
    ): WorkspaceCloseResponse {
        val params = buildJsonObject {
            put("workspace_key", workspaceKey)
            put("workspace_id", workspaceKey)
            put("mutation_id", mutationId)
        }
        val result = callRpc("mobile.workspace.close", params)
        return json.decodeFromJsonElement(WorkspaceCloseResponse.serializer(), result)
    }

    suspend fun selectWorkspace(workspaceKey: String) {
        val params = buildJsonObject {
            put("workspace_key", workspaceKey)
            put("workspace_id", workspaceKey)
        }
        callRpc("mobile.workspace.select", params)
    }

    suspend fun createSurface(
        workspaceKey: String,
        title: String? = null,
        mutationId: String = UUID.randomUUID().toString(),
        cwd: String? = null,
        launch: String? = null,
        prompt: String? = null,
        account: String? = null
    ): SurfaceCreateResponse {
        val params = buildJsonObject {
            put("workspace_key", workspaceKey)
            put("workspace_id", workspaceKey)
            put("type", "terminal")
            if (title != null) put("title", title)
            if (cwd != null) put("cwd", cwd)
            if (launch != null) put("launch", launch)
            if (prompt != null) put("prompt", prompt)
            if (account != null) put("account", account)
            put("mutation_id", mutationId)
        }
        // The Gateway creates the tab, then refreshes the cmux tree before it replies: up to ~9 s.
        // The default 5 s would report success as a timeout and invite a retry that opens a second tab.
        val result = callRpc("mobile.surface.create", params, timeoutMillis = 15_000)
        return json.decodeFromJsonElement(SurfaceCreateResponse.serializer(), result)
    }

    suspend fun closeSurface(
        surfaceId: String,
        workspaceKey: String? = null,
        mutationId: String = UUID.randomUUID().toString()
    ): SurfaceCloseResponse {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            if (workspaceKey != null) put("workspace_key", workspaceKey)
            put("mutation_id", mutationId)
        }
        val result = callRpc("mobile.surface.close", params)
        return json.decodeFromJsonElement(SurfaceCloseResponse.serializer(), result)
    }

    suspend fun renameSurface(
        surfaceId: String,
        title: String,
        workspaceKey: String? = null,
        mutationId: String = UUID.randomUUID().toString()
    ): SurfaceRenameResponse {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("title", title)
            if (workspaceKey != null) put("workspace_key", workspaceKey)
            put("mutation_id", mutationId)
        }
        val result = callRpc("mobile.surface.rename", params)
        return json.decodeFromJsonElement(SurfaceRenameResponse.serializer(), result)
    }

    suspend fun focusSurface(surfaceId: String?) {
        val params = buildJsonObject {
            if (surfaceId != null) {
                put("surface_id", surfaceId)
            } else {
                put("surface_id", JsonNull)
            }
            put("client_id", "android-client")
        }
        try {
            callRpc("mobile.surface.focus", params)
        } catch (e: Exception) {
            Log.w(tag, "focusSurface failed non-fatally", e)
        }
    }

    /** Tells the gateway what to stream; old gateways answer method-not-found (ignored). */
    suspend fun sendVisibility(visible: Boolean, view: String, surfaceId: String?) {
        val params = buildJsonObject {
            put("visible", visible)
            put("view", view)
            put("surface_id", surfaceId?.let { JsonPrimitive(it) } ?: JsonNull)
        }
        try {
            callRpc("mobile.client.visibility", params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "visibility failed non-fatally", e)
        }
    }

    /**
     * Reports this phone's desired grid. The Gateway turns it into a renewable
     * host report; the response only acknowledges the request, it does not prove
     * the grid changed.
     */
    suspend fun requestViewportReport(
        surfaceId: String,
        columns: Int,
        rows: Int,
        generation: Long,
    ): JsonElement {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("client_id", viewportClientId)
            put("viewport_generation", generation)
            put("viewport_columns", columns)
            put("viewport_rows", rows)
        }
        return callRpc("mobile.terminal.viewport", params, timeoutMillis = 9_000)
    }

    /** Releases this client's report so the host can restore the laptop grid. */
    suspend fun clearViewportReport(surfaceId: String, generation: Long): JsonElement {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("client_id", viewportClientId)
            put("viewport_generation", generation)
            put("clear", true)
        }
        return callRpc("mobile.terminal.viewport", params, timeoutMillis = 9_000)
    }

    suspend fun requestReplay(
        surfaceId: String,
        maxScrollbackRows: Int = 500,
        screenAnchor: String? = "screen"
    ) {
        val params = buildJsonObject {
            put("surface_id", surfaceId)
            put("client_id", "android-client")
            put("max_scrollback_rows", maxScrollbackRows)
            if (screenAnchor != null) {
                put("anchor", screenAnchor)
            }
        }
        try {
            callRpc("mobile.terminal.replay", params)
        } catch (e: Exception) {
            Log.w(tag, "requestReplay failed", e)
        }
    }
}
