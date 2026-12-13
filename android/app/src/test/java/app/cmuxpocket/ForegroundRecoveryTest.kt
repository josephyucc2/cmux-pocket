package app.cmuxpocket

import androidx.lifecycle.viewModelScope
import app.cmuxpocket.transport.ConnectionStatus
import app.cmuxpocket.ui.PhoneWidthPhase
import app.cmuxpocket.ui.TerminalViewModel
import app.cmuxpocket.ui.TerminalWidthMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundRecoveryTest {
    private lateinit var server: MockWebServer
    private val connections = AtomicInteger()
    private val live = AtomicInteger()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        server.shutdown()
        Dispatchers.resetMain()
    }

    private val workspaceTree = """
        {"workspaces":[{"id":"ws-main","key":"ws-main","name":"cmux-main","order":0,
          "active_on_host":true,"surfaces":[{"id":"surf-1","type":"terminal","title":"zsh"}]}]}
    """.trimIndent()

    /**
     * One Gateway socket. [answerRpc] lets a case go silent after bootstrap, which is what a
     * socket suspended in the background looks like from the app's side.
     */
    private fun gatewaySocket(
        onBootstrapComplete: () -> Unit = {},
        answerRpc: () -> Boolean = { true },
        onOpenSocket: (WebSocket) -> Unit = {},
        onRpc: (method: String, params: kotlinx.serialization.json.JsonObject) -> Unit = { _, _ -> },
        capabilities: List<String> = emptyList(),
        cmuxBusy: () -> Boolean = { false },
    ): MockResponse {
        var sawWorkspaceList = false
        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                connections.incrementAndGet()
                live.incrementAndGet()
                onOpenSocket(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val request = Json.parseToJsonElement(text).jsonObject
                if (request["type"]?.jsonPrimitive?.content == "auth") {
                    webSocket.send("""{"type":"auth_ok"}""")
                    return
                }
                val id = request["id"] ?: return
                val method = request["method"]?.jsonPrimitive?.content
                val params = request["params"]?.jsonObject ?: buildJsonObject { }
                if (method != null) onRpc(method, params)
                if (!answerRpc()) return
                if (method == "mobile.workspace.list" && cmuxBusy()) {
                    webSocket.send("""{"id":$id,"error":{"message":"cmux tree timed out after 3s"}}""")
                    return
                }
                val result = when (method) {
                    "mobile.host.status" -> buildJsonObject {
                        put("mac_display_name", "cmux Host")
                        put("gateway_version", "0.2.0")
                        put("protocol_version", "2.0.0")
                        put("capabilities", buildJsonArray { capabilities.forEach { add(it) } })
                        put(
                            "cmux_status",
                            buildJsonObject {
                                put("installed", true)
                                put("running", !cmuxBusy())
                                put("can_wake", true)
                            }
                        )
                    }
                    "mobile.workspace.list" -> Json.parseToJsonElement(workspaceTree).jsonObject
                    else -> buildJsonObject { }
                }
                webSocket.send(
                    buildJsonObject {
                        put("id", id)
                        put("result", result)
                    }.toString()
                )
                if (method == "mobile.workspace.list" && !sawWorkspaceList) {
                    sawWorkspaceList = true
                    onBootstrapComplete()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { live.decrementAndGet() }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) { live.decrementAndGet() }
        })
    }

    private fun TerminalViewModel.connectToServer() {
        connect("127.0.0.1", server.port, "test-only-token")
    }

    @Test
    fun chatViewReleasesThePhoneWidthAndTheTerminalAsksAgain() = runBlocking {
        // Columns of each viewport report; null is a clear.
        val reports = java.util.concurrent.CopyOnWriteArrayList<Int?>()
        var socket: WebSocket? = null
        server.enqueue(
            gatewaySocket(
                onOpenSocket = { socket = it },
                onRpc = { method, params ->
                    if (method == "mobile.terminal.viewport") reports += params["viewport_columns"]?.jsonPrimitive?.content?.toInt()
                },
                capabilities = listOf("chat.v1", "terminal.viewport.v1"),
            )
        )
        server.start()
        val model = TerminalViewModel()
        suspend fun waitFor(what: String, ok: () -> Boolean) =
            assertTrue("$what: $reports", kotlinx.coroutines.withTimeoutOrNull(5_000) { while (!ok()) delay(20); true } == true)
        try {
            model.connectToServer()
            withTimeout(8_000) { model.syncPhase.first { it == app.cmuxpocket.ui.AppSyncPhase.READY } }
            socket!!.send("""{"event":"terminal.render_grid","data":{"surface_id":"surf-1","state_seq":1,"columns":120,"rows":40,"full":true}}""")
            waitFor("first frame") { model.activeScreenState.value.columns == 120 }
            model.updatePhoneWidthMetrics("surf-1", TerminalWidthMetrics(400f, 400f, 8f, 20f))
            model.setPhoneWidthEnabled("surf-1", true)
            waitFor("heartbeat on the terminal") { reports.size >= 2 }
            assertEquals(setOf<Int?>(50), reports.toSet())

            model.setChatMode(true)
            waitFor("released") { reports.last() == null && model.phoneWidthStates.value.isEmpty() }
            val sent = reports.size
            model.setPhoneWidthEnabled("surf-1", true)
            delay(2_000) // longer than one heartbeat
            assertEquals("silent in chat", sent, reports.size)

            model.setChatMode(false)
            waitFor("asked again") { reports.size > sent && reports.last() == 50 }
            assertEquals(120, model.phoneWidthStates.value["surf-1"]?.basisColumns)

            // A switch back before the clear is answered must not lose the mode.
            model.setChatMode(true)
            model.setChatMode(false)
            waitFor("asked again after a quick switch") { reports.takeLast(2) == listOf(null, 50) }
            assertTrue(model.phoneWidthStates.value["surf-1"]?.phase != PhoneWidthPhase.FAILED)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    private fun withModel(block: suspend (TerminalViewModel) -> Unit) = runBlocking {
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            block(model)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    private suspend fun TerminalViewModel.awaitReady(timeoutMs: Long = 8_000) =
        withTimeout(timeoutMs) { syncPhase.first { it == app.cmuxpocket.ui.AppSyncPhase.READY } }

    /** 2026-12-08 14:30 in the gateway log: auth succeeded, cmux timed out, the app never tried again. */
    @Test
    fun busyCmuxAfterAReconnectRecoversAndKeepsTheSession() {
        var socket: WebSocket? = null
        server.enqueue(gatewaySocket(onOpenSocket = { socket = it }))
        server.enqueue(gatewaySocket(cmuxBusy = { true }))
        server.enqueue(gatewaySocket())
        withModel { model ->
            model.awaitReady()
            socket!!.close(1000, "gateway restarting")
            withTimeout(8_000) { while (connections.get() < 2) delay(10) }
            withTimeout(8_000) {
                while (connections.get() < 3) { assertEquals("surf-1", model.selectedSurfaceId.value); delay(10) }
            }
            model.awaitReady()
            assertNull(model.reconnect.value)
        }
    }

    @Test
    fun firstSyncAgainstABusyCmuxFillsInLater() {
        var busy = true
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.enqueue(gatewaySocket(cmuxBusy = { busy }, onRpc = { method, _ -> calls += method }))
        withModel { model ->
            model.awaitReady()
            assertTrue(model.workspaces.value.isEmpty())
            calls.clear()
            busy = false
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }
            withTimeout(8_000) { model.connectionReadiness.first { !it.cmuxStopped } }
            val full = listOf("mobile.events.subscribe", "mobile.surface.focus", "mobile.terminal.replay", "mobile.client.visibility")
            withTimeout(8_000) { while (!calls.containsAll(full)) delay(20) }
            assertEquals(1, connections.get())
        }
    }

    @Test
    fun backgroundStillReceivesAgentCompletions() {
        var socket: WebSocket? = null
        server.enqueue(gatewaySocket(onOpenSocket = { socket = it }))
        withModel { model ->
            model.awaitReady()
            model.setChatForeground(false)
            model.onNetworkAction(app.cmuxpocket.ui.NetworkAction.RECONNECT)
            val got = java.util.concurrent.atomic.AtomicBoolean()
            val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
                model.agentSessionCompletions.first(); got.set(true)
            }
            socket!!.send("""{"event":"agent.session.completed","data":{"surface_id":"surf-1","workspace_id":"ws-main"}}""")
            withTimeout(5_000) { while (!got.get()) delay(20) }
            job.cancel()
            assertEquals(1, connections.get())
        }
    }

    @Test
    fun networkChangeReplacesTheSocketAndLeavesOnlyOne() {
        repeat(6) { server.enqueue(gatewaySocket()) }
        withModel { model ->
            model.awaitReady()
            repeat(3) { model.onNetworkAction(app.cmuxpocket.ui.NetworkAction.RECONNECT) }
            model.onAppForegrounded()
            withTimeout(900) { model.connectionStatus.first { it == ConnectionStatus.CONNECTED } }
            model.awaitReady()
            delay(1_500) // longer than the first backoff step
            assertEquals(1, live.get())
        }
    }

    @Test
    fun authenticationTimeoutIsRetried() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(gatewaySocket())
        withModel { model ->
            withTimeout(13_000) { model.connectionStatus.first { it == ConnectionStatus.ERROR } }
            model.awaitReady()
        }
    }

    /** Real gateway on 8097: set E2E_GATEWAY (binary) and E2E_DIR (c.toml, token, fake/ cmux). */
    @Test
    fun realGatewayRestartRecoversAndResumesTheChat() = runBlocking {
        val bin = System.getenv("E2E_GATEWAY")
        org.junit.Assume.assumeTrue(bin != null)
        val dir = java.io.File(System.getenv("E2E_DIR"))
        fun startGateway(): Process = ProcessBuilder(bin, "--config", "$dir/c.toml", "gateway", "run")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(java.io.File(dir, "gw.log"))).start()
        var gateway = startGateway()
        val model = TerminalViewModel()
        fun rows() = model.chat.state.value.rows.toString()
        try {
            model.connect("127.0.0.1", 8097, java.io.File(dir, "token").readText().trim())
            model.awaitReady(20_000)
            model.setChatMode(true)
            withTimeout(10_000) { while ("BEFORE-OUTAGE" !in rows()) delay(50) }
            gateway.destroyForcibly().waitFor()
            java.io.File(dir, "fake/t.jsonl").appendText(
                """{"type":"assistant","uuid":"o1","message":{"role":"assistant","content":[{"type":"text","text":"DURING-OUTAGE"}]}}""" + "\n"
            )
            delay(10_000)
            gateway = startGateway()
            val restarted = System.nanoTime()
            model.awaitReady(30_000)
            withTimeout(10_000) { while ("DURING-OUTAGE" !in rows()) delay(50) }
            println("recovered ${(System.nanoTime() - restarted) / 1_000_000} ms after the gateway came back")
            assertEquals(1, Regex("BEFORE-OUTAGE").findAll(rows()).count())
            assertEquals(1, Regex("DURING-OUTAGE").findAll(rows()).count())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
            gateway.destroyForcibly()
        }
    }

    @Test
    fun healthyForegroundProbeDoesNotReconnect() = runBlocking {
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) {
                model.connectionStatus.first { it == ConnectionStatus.CONNECTED }
            }
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }

            model.onAppForegrounded()
            delay(500)

            assertEquals(1, connections.get())
            assertEquals(ConnectionStatus.CONNECTED, model.connectionStatus.value)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun foregroundProbeReplacesASilentSocket() = runBlocking {
        var silent = false
        server.enqueue(
            gatewaySocket(
                onBootstrapComplete = { silent = true },
                answerRpc = { !silent },
            )
        )
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) {
                model.connectionStatus.first { it == ConnectionStatus.CONNECTED }
            }
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }

            // The socket is dead but its status still says CONNECTED, as after a frozen process.
            model.onAppForegrounded()

            withTimeout(12_000) {
                while (connections.get() < 2) delay(50)
            }
            withTimeout(8_000) {
                model.connectionStatus.first { it == ConnectionStatus.CONNECTED }
            }
            assertEquals(2, connections.get())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun foregroundReconnectsBeforeTheScheduledBackoff() = runBlocking {
        var activeSocket: WebSocket? = null
        server.enqueue(gatewaySocket(onOpenSocket = { activeSocket = it }))
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) {
                model.connectionStatus.first { it == ConnectionStatus.CONNECTED }
            }
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }

            // The Gateway disappears while the app is in the background: the client schedules a
            // 1s retry, which the foreground event must not wait for.
            activeSocket?.close(1000, "gateway stopping")
            withTimeout(8_000) {
                model.connectionStatus.first { it != ConnectionStatus.CONNECTED }
            }

            val startedAt = System.nanoTime()
            model.onAppForegrounded()
            withTimeout(900) {
                model.connectionStatus.first { it == ConnectionStatus.CONNECTED }
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("foreground recovery took ${elapsedMs}ms", elapsedMs < 900)
            assertEquals(2, connections.get())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun reenteringTheSameTargetDoesNotOpenAnotherConnection() = runBlocking {
        server.enqueue(gatewaySocket())
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) { model.connectionStatus.first { it == ConnectionStatus.CONNECTED } }
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }

            model.ensureConnected("127.0.0.1", server.port, "test-only-token")
            delay(400)

            assertEquals(1, connections.get())
            assertEquals(ConnectionStatus.CONNECTED, model.connectionStatus.value)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun manualReconnectStillReplacesTheSocket() = runBlocking {
        server.enqueue(gatewaySocket())
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) { model.connectionStatus.first { it == ConnectionStatus.CONNECTED } }
            model.connect("127.0.0.1", server.port, "test-only-token")
            withTimeout(8_000) {
                while (connections.get() < 2) delay(50)
            }
            assertEquals(2, connections.get())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun recoveredBackgroundDisconnectDoesNotLeaveAFailureNotice() = runBlocking {
        var activeSocket: WebSocket? = null
        server.enqueue(gatewaySocket(onOpenSocket = { activeSocket = it }))
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }
            activeSocket?.close(1000, "gateway stopping")
            withTimeout(8_000) { model.connectionStatus.first { it != ConnectionStatus.CONNECTED } }
            model.onAppForegrounded()
            withTimeout(8_000) { model.connectionStatus.first { it == ConnectionStatus.CONNECTED } }
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }
            delay(200)
            assertNull(model.connectionFailureNotice.value)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun authenticationFailureNamesTheAuthReason() = runBlocking {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                connections.incrementAndGet()
                webSocket.send("""{"type":"auth_error","message":"rejected"}""")
                webSocket.close(1008, "rejected")
            }
        }))
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            val notice = withTimeout(8_000) {
                model.connectionFailureNotice.first { it?.messageRes == R.string.conn_err_auth_rejected }
            }
            assertEquals(R.string.conn_err_auth_rejected, notice?.messageRes)
            assertEquals(1, connections.get())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun replacingTheSocketDoesNotLetTheOldProbeOpenAThirdConnection() = runBlocking {
        var bootstrapped = false
        val probeSeen = java.util.concurrent.atomic.AtomicBoolean(false)
        server.enqueue(
            gatewaySocket(
                onBootstrapComplete = { bootstrapped = true },
                answerRpc = { !bootstrapped },
                onRpc = { method, _ ->
                    if (bootstrapped && method == "diagnostics.stats") probeSeen.set(true)
                },
            )
        )
        server.enqueue(gatewaySocket())
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }
            model.onAppForegrounded()
            withTimeout(8_000) {
                while (!probeSeen.get()) delay(20)
            }
            model.connect("127.0.0.1", server.port, "test-only-token")
            withTimeout(8_000) { model.connectionStatus.first { it == ConnectionStatus.CONNECTED } }
            delay(400)
            assertEquals(2, connections.get())
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun notificationTargetIsFocusedAgainAfterRecovery() = runBlocking {
        var activeSocket: WebSocket? = null
        val recoveryCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.enqueue(gatewaySocket(onOpenSocket = { activeSocket = it }))
        server.enqueue(gatewaySocket(onRpc = { method, params ->
            val surfaceId = params["surface_id"]?.jsonPrimitive?.content
            if (surfaceId != null) recoveryCalls.add("$method:$surfaceId")
        }))
        server.start()
        val model = TerminalViewModel()
        try {
            model.connectToServer()
            withTimeout(8_000) { model.workspaces.first { it.isNotEmpty() } }
            activeSocket?.close(1000, "gateway stopping")
            withTimeout(8_000) { model.connectionStatus.first { it != ConnectionStatus.CONNECTED } }
            model.navigateToSurface("ws-main", "surf-1")
            model.onAppForegrounded()
            withTimeout(8_000) {
                while (
                    !recoveryCalls.contains("mobile.surface.focus:surf-1") ||
                    !recoveryCalls.contains("mobile.terminal.replay:surf-1")
                ) {
                    delay(50)
                }
            }
            assertEquals("surf-1", model.selectedSurfaceId.value)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun chatNavigationWaitsForTheTabThenJumpsToLatest() = runBlocking {
        server.enqueue(gatewaySocket())
        server.start()
        val model = TerminalViewModel()
        try {
            model.navigateToSurface("ws-main", "surf-1", chat = true)
            // Not in the tree yet: nothing is applied until the workspace list arrives.
            assertEquals(0, model.chatJumpToLatest.value)
            model.connectToServer()
            withTimeout(8_000) { model.chatJumpToLatest.first { it == 1 } }
            assertEquals("surf-1", model.selectedSurfaceId.value)
        } finally {
            model.disconnect()
            model.viewModelScope.cancel()
        }
    }

}
