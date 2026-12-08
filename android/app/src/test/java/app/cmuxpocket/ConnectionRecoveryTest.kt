package app.cmuxpocket

import androidx.lifecycle.viewModelScope
import app.cmuxpocket.transport.ConnectionStatus
import app.cmuxpocket.ui.AppSyncPhase
import app.cmuxpocket.ui.TerminalViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionRecoveryTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun invalidSavedProfileSurvivesStartupWithoutLosingTheError() = runTest {
        val viewModel = TerminalViewModel()
        try {
            // Startup auto-connect can run before the status collector's first dispatch.
            viewModel.connect("ws://gateway.example.test:8088", 8088, "test-token")
            runCurrent()

            assertTrue(viewModel.statusMessage.value.contains("use wss://"))
            assertEquals(ConnectionStatus.DISCONNECTED, viewModel.connectionStatus.value)
            assertEquals(AppSyncPhase.DISCONNECTED, viewModel.syncPhase.value)

            val error = viewModel.statusMessage.value
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(error, viewModel.statusMessage.value)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun waitUntil(what: String, ok: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!ok()) {
            assertTrue(what, System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /**
     * With an unconfined Main the status collector runs inline on the OkHttp thread, inside the
     * client's @Synchronized setStatus; taking the same lock waits until it has left.
     */
    private fun awaitCollector(viewModel: TerminalViewModel) = synchronized(viewModel.wsClient) {}

    private fun closedPort() = java.net.ServerSocket(0).use { it.localPort }

    /** The collector runs only after the second failure is already in, so it sees ERROR twice in a row. */
    @Test
    fun aSecondFailureRightAfterTheFirstStillSchedulesARetry() {
        val viewModel = TerminalViewModel()
        try {
            viewModel.connect("127.0.0.1", closedPort(), "test-token")
            repeat(2) { n ->
                if (n > 0) viewModel.onAppForegrounded()
                waitUntil("failure ${n + 1}") { viewModel.connectionStatus.value == ConnectionStatus.ERROR }
                dispatcher.scheduler.runCurrent()
                assertTrue("retry after failure ${n + 1}", viewModel.reconnect.value?.retryAtNanos != null)
            }
        } finally {
            viewModel.disconnect()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun watchdogRetriesAnAttemptWhoseOutcomeNeverArrives() {
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher(dispatcher.scheduler))
        val silent = java.net.ServerSocket(0) // accepts, never answers
        val viewModel = TerminalViewModel()
        try {
            viewModel.connect("127.0.0.1", silent.localPort, "test-token")
            viewModel.wsClient.discardSocket() // drops the socket and its timeout without any status
            dispatcher.scheduler.advanceTimeBy(14_000)
            assertEquals(null, viewModel.reconnect.value)
            dispatcher.scheduler.advanceTimeBy(1_500)
            assertTrue(viewModel.reconnect.value?.retryAtNanos != null)
        } finally {
            viewModel.disconnect()
            viewModel.viewModelScope.cancel()
            silent.close()
        }
    }

    @Test
    fun backgroundWaitsFiveMinutesAndIgnoresNetworkEventsUntilForeground() {
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher(dispatcher.scheduler))
        val viewModel = TerminalViewModel()
        fun attempt() = viewModel.wsClient.connectionEvents.value.attempt
        try {
            viewModel.setChatForeground(false)
            viewModel.connect("127.0.0.1", closedPort(), "test-token")
            waitUntil("first failure") { viewModel.reconnect.value?.retryAtNanos != null }
            awaitCollector(viewModel)
            val first = attempt()
            app.cmuxpocket.ui.NetworkAction.values().forEach { viewModel.onNetworkAction(it) }
            dispatcher.scheduler.advanceTimeBy(299_000)
            assertEquals(first, attempt())
            dispatcher.scheduler.advanceTimeBy(1_500)
            assertEquals(first + 1, attempt())
            waitUntil("second failure") { viewModel.reconnect.value?.retryAtNanos != null }
            awaitCollector(viewModel)

            viewModel.setChatForeground(true)
            viewModel.onAppForegrounded()
            assertEquals(first + 2, attempt())
            waitUntil("third failure") { viewModel.reconnect.value?.retryAtNanos != null }
            awaitCollector(viewModel)
            dispatcher.scheduler.advanceTimeBy(1_001) // the backoff started over
            assertEquals(first + 3, attempt())
        } finally {
            viewModel.disconnect()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun keepsRetryingAnUnreachableGateway() {
        // Eager like Dispatchers.Main.immediate, with virtual backoff delays.
        val eager = kotlinx.coroutines.test.UnconfinedTestDispatcher()
        Dispatchers.setMain(eager)
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        val viewModel = TerminalViewModel()
        try {
            viewModel.connect("127.0.0.1", closedPort, "test-token")
            repeat(12) { n ->
                waitUntil("retry after failure ${n + 1}") { viewModel.reconnect.value?.retryAtNanos != null }
                awaitCollector(viewModel)
                eager.scheduler.advanceTimeBy(30_001)
            }
        } finally {
            viewModel.disconnect()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun malformedUrlDoesNotLeaveManualConnectStuckConnecting() = runTest {
        val viewModel = TerminalViewModel()
        try {
            runCurrent()
            viewModel.connect("wss://[", 443, "test-token")
            runCurrent()

            assertEquals(ConnectionStatus.DISCONNECTED, viewModel.connectionStatus.value)
            assertEquals(AppSyncPhase.DISCONNECTED, viewModel.syncPhase.value)
            val error = viewModel.statusMessage.value
            assertTrue(error.isNotBlank())
            assertTrue(error != "Disconnected" && error != "Connecting...")

            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(error, viewModel.statusMessage.value)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
