package app.cmuxpocket.chat

import android.net.Uri
import app.cmuxpocket.ui.SurfaceAgentStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.UUID

@Serializable
private data class HistoryResult(
    @SerialName("surface_id") val surfaceId: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    val items: List<ChatItem> = emptyList(),
    val cursor: String? = null,
    val reset: Boolean = false,
    val model: String? = null,
    val effort: String? = null,
    @SerialName("default_model") val defaultModel: String? = null,
)

/**
 * A sent prompt not yet seen in the transcript. [sawUser]: a later user message arrived that did not match.
 * [queued]: sent while Claude worked, or unseen for longer than a normal echo takes.
 */
private class Pend(val text: String, var queued: Boolean, var sawUser: Boolean = false)

/** Everything remembered per surface; the UI only ever sees the current one. */
private class SurfaceChat {
    var items: List<ChatItem> = emptyList()
    var cursor: String? = null
    var sessionId: String? = null
    var hasSession = false
    var loaded = false
    var draft = ""
    var attachments: List<ChatAttachment> = emptyList()
    var pending: List<Pend> = emptyList()
    var rows: List<ChatRow> = emptyList()
    var sending = false
    var sendingNow = false
    var awaiting = false
    var prompt: ChatPrompt? = null
    var promptKey: String? = null
    var promptChanged = false
    var answering = false
    /** Monotonic ms of the last answer, while a dialog may still be switching pages. */
    var answeredAt: Long? = null
    var model: String? = null
    var effort: String? = null
    /** From `chat.commands`; null until fetched (or on an old Gateway). */
    var commands: List<SlashCommand>? = null
    /** settings.json "model" of the account (may carry [1m]); transcript ids never do. */
    var defaultModel: String? = null
    /** Key into the model catalogs; null = none for this session's account. */
    var account: String? = null
    // One lock per surface: a long MCP reconnect on one must not block the others.
    val inputMutex = Mutex()
    var stopping = false
    var modelBusy = false
    var modelError: String? = null
    var modelApplied = 0
    var mcp = McpPanel()
    var mode: String? = null
    var unsupportedModes: Set<String> = emptySet()
}

private const val UPLOAD_CHUNK = 1_048_576
private const val UPLOAD_LIMIT = 20L * 1_048_576
private const val MAX_ITEMS = 5_000
private const val READ_CHUNK = 512 * 1024
/** A pending prompt the transcript never echoes recognizably is dropped after this. */
private const val PENDING_TIMEOUT_MS = 5 * 60_000L
private const val ECHO_MS = 2_000L
/** Keep watching the screen this long after an answer: the next page of a dialog may still be drawn. */
private const val ANSWER_GRACE_MS = 15_000L
private const val SEND_NOW_TIMEOUT_MS = 10_000L
/** Claude Code's chat:sendNow chord (2.1.275+), one key per call: cmux pastes longer text and drops control keys. */
private val SEND_NOW_KEYS = listOf("\u0018", "\u0013")

private fun readFully(input: InputStream, buf: ByteArray): Int {
    var n = 0
    while (n < buf.size) {
        val r = input.read(buf, n, buf.size - n)
        if (r < 0) break
        n += r
    }
    return n
}

/** All state is touched on [scope]'s dispatcher only; file IO hops to [io]. */
class ChatController(
    private val scope: CoroutineScope,
    private val callRpc: suspend (method: String, params: JsonObject, timeoutMillis: Long) -> JsonElement,
    updates: Flow<JsonObject>,
    private val openStream: (Uri) -> InputStream?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Monotonic milliseconds; injectable so a test can let the answer grace window expire. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    /** False when the connected Gateway does not announce `file.download.v1`. */
    downloadSupported: () -> Boolean = { true },
) : ChatActions {
    private val json = Json { ignoreUnknownKeys = true }
    private val surfaces = HashMap<String, SurfaceChat>()
    private val uploadJobs = HashMap<String, Job>()
    /** Model catalogs by account (config dir name), shared by its surfaces. */
    private val catalogs = HashMap<String, List<ChatModel>>()
    private var cur: String? = null
    private var status = SurfaceAgentStatus.UNKNOWN
    private var active = false
    private var error: String? = null
    private var loadJob: Job? = null
    private var unwatchJob: Job? = null
    private var promptJob: Job? = null
    private var promptReadJob: Job? = null

    private val _state = MutableStateFlow(ChatUiState())
    override val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private val downloader = ChatDownloader(scope, callRpc, downloadSupported, io)
    override val download: StateFlow<ChatDownload?> get() = downloader.state
    override fun download(path: String, sink: DownloadSink?) = cur?.let { downloader.start(it, path, sink) } ?: false
    /** Files the activity opens the "save as" picker for (Android 8 and 9); answered with [downloadPicked]. */
    val downloadPlaces: Flow<DownloadPlace> get() = downloader.places
    override fun downloadPicked(sink: DownloadSink?) = downloader.picked(sink)
    override fun cancelDownload() = downloader.cancel()
    override fun dismissDownload() = downloader.dismiss()

    init {
        scope.launch {
            updates.collect { obj ->
                val sid = obj["surface_id"]?.jsonPrimitive?.contentOrNull
                if (sid == null || sid != cur) return@collect
                runCatching { json.decodeFromJsonElement(HistoryResult.serializer(), obj) }
                    .onSuccess { applyHistory(sid, it) }
            }
        }
    }

    private fun chatOf(sid: String) = surfaces.getOrPut(sid) { SurfaceChat() }

    fun bind(surfaceId: String?, connected: Boolean, visible: Boolean, status: SurfaceAgentStatus) {
        val changed = surfaceId != cur
        val wasActive = active
        val wasNeeds = this.status == SurfaceAgentStatus.NEEDS_INPUT
        if (changed) {
            cur?.let { clearPrompt(chatOf(it)) }
            cur = surfaceId
        }
        this.status = status
        active = surfaceId != null && connected && visible
        val s = surfaceId?.let { chatOf(it) }
        val needs = status == SurfaceAgentStatus.NEEDS_INPUT
        if (s != null) {
            if (!needs) {
                // A multi-question dialog reads as "working" between its pages, so the agent state
                // alone must not drop the card: let one read of the screen decide.
                if (s.prompt != null || s.awaiting) surfaceId?.let { requestPromptRead(it) } else clearPrompt(s)
            } else if (changed || !wasNeeds) { s.awaiting = true; showPrompt(s, null) }
            prunePending(s)
            refreshRows(s)
        }
        if (!active || changed || !wasActive) { loadJob?.cancel(); loadJob = null }
        // Leaving the chat view: the Gateway stops polling the transcript for this connection.
        if (wasActive && !active && connected) unwatchJob = scope.launch {
            try { callRpc("chat.unwatch", buildJsonObject {}, 5_000) } catch (e: CancellationException) { throw e } catch (e: Exception) {}
        }
        if (!active || changed || !wasActive || needs != wasNeeds) { promptJob?.cancel(); promptJob = null }
        if (active && surfaceId != null) {
            // The unwatch must land before the next chat.history, or it would cancel the new watch.
            if (loadJob == null) {
                loadJob = scope.launch { unwatchJob?.join(); loadLoop(surfaceId) }
                scope.launch { fetchCommands(surfaceId) }
                scope.launch { fetchModels(surfaceId) }
            }
            // [send] can discover a menu before the agent state catches up, so follow either signal.
            if (promptJob == null) promptJob = scope.launch {
                while (true) {
                    if (followsPrompt(chatOf(surfaceId))) readPrompt(surfaceId)
                    delay(2_000)
                }
            }
        }
        publish()
    }

    private fun clearPrompt(s: SurfaceChat) { s.awaiting = false; showPrompt(s, null); s.answering = false }

    /** One screen read so the dialog, not the lagging agent state, decides whether the card stays. */
    private fun requestPromptRead(sid: String) {
        if (promptReadJob?.isActive == true) return
        promptReadJob = scope.launch { readPrompt(sid) }
    }

    /** Whether the screen may still be showing a menu: agent state, a card that is up, or a just-answered dialog. */
    private fun followsPrompt(s: SurfaceChat): Boolean =
        status == SurfaceAgentStatus.NEEDS_INPUT || s.awaiting || s.prompt != null || withinAnswerGrace(s)

    private fun withinAnswerGrace(s: SurfaceChat): Boolean =
        s.answeredAt?.let { now() - it < ANSWER_GRACE_MS } == true

    private fun showPrompt(s: SurfaceChat, prompt: ChatPrompt?, refused: Boolean = false) {
        s.promptKey = promptFoldKey(s.prompt, s.promptKey, prompt, refused)
        if (refused || prompt?.promptId != s.prompt?.promptId) s.promptChanged = refused && prompt != null
        s.prompt = prompt
    }

    private suspend fun loadLoop(sid: String) {
        while (true) {
            try {
                val after = chatOf(sid).cursor
                val r = callRpc("chat.history", buildJsonObject {
                    put("surface_id", sid)
                    if (after != null) put("after", after)
                }, 10_000)
                applyHistory(sid, json.decodeFromJsonElement(HistoryResult.serializer(), r))
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(3_000)
            }
        }
    }

    private fun applyHistory(sid: String, r: HistoryResult) {
        val s = chatOf(sid)
        val sameSession = r.sessionId == s.sessionId
        val oldIds = s.items.mapTo(HashSet()) { it.id }
        val fresh = if (r.reset && !sameSession) r.items else r.items.filter { it.id !in oldIds }
        s.items = mergeChatItems(s.items, r.items, r.reset).takeLast(MAX_ITEMS)
        s.pending = if (r.reset && !sameSession) emptyList() else dropMatched(s.pending, fresh)
        prunePending(s)
        // A new Claude session in the same tab may run under another account.
        if (!sameSession && s.loaded) scope.launch { fetchModels(sid) }
        if (!sameSession) { s.model = null; s.effort = null; s.defaultModel = null; s.mode = null; s.unsupportedModes = emptySet() }
        if (r.model != null) { s.model = r.model; s.effort = r.effort }
        if (r.defaultModel != null) s.defaultModel = r.defaultModel
        s.sessionId = r.sessionId
        s.hasSession = r.sessionId != null
        s.cursor = r.cursor
        s.loaded = true
        refreshRows(s)
        if (sid == cur) publish()
    }

    // Fresh items are new since the last read, so they all arrived after any pending send.
    private fun dropMatched(pending: List<Pend>, fresh: List<ChatItem>): List<Pend> {
        val left = pending.toMutableList()
        for (item in fresh.filter { it.kind == "user" }) {
            val hit = left.indexOfFirst { promptMatches(it.text, item.text.orEmpty()) }
            if (hit >= 0) left.removeAt(hit) else left.forEach { it.sawUser = true }
        }
        return left
    }

    /** Once the agent is idle again after a newer user message, an unmatched prompt was consumed anyway. */
    private fun prunePending(s: SurfaceChat) {
        if (status == SurfaceAgentStatus.IDLE) s.pending = s.pending.filterNot { it.sawUser }
    }

    private fun refreshRows(s: SurfaceChat) {
        s.rows = buildChatRows(s.items, status, s.pending.map { it.text })
    }

    /** Once per opened conversation; an old Gateway has no method, so the fallback list stays. */
    private suspend fun fetchCommands(sid: String) {
        try {
            val list = json.decodeFromJsonElement<List<SlashCommand>>(callRpc("chat.commands", buildJsonObject { put("surface_id", sid) }, 10_000).jsonObject["commands"] ?: return)
            if (list.isEmpty()) return
            chatOf(sid).commands = list
            if (sid == cur) publish()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {}
    }

    /** Only a real catalog is kept; "fallback" drops back to the aliases, an old Gateway (error) changes nothing. */
    private suspend fun fetchModels(sid: String) {
        try {
            val r = callRpc("chat.models", buildJsonObject { put("surface_id", sid) }, 10_000).jsonObject
            when (r["source"]?.jsonPrimitive?.contentOrNull) {
                "fallback" -> chatOf(sid).account = null
                "catalog" -> {
                    val list = json.decodeFromJsonElement<List<ChatModel>>(r["models"] ?: return)
                    val account = r["account"]?.jsonPrimitive?.contentOrNull
                    if (list.isEmpty() || account == null) return
                    catalogs[account] = list
                    chatOf(sid).account = account
                }
                else -> return
            }
            if (sid == cur) publish()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {}
    }

    private fun publish() {
        val sid = cur
        val s = sid?.let { surfaces[it] }
        _state.value = if (sid == null || s == null) ChatUiState(loading = false, error = error) else ChatUiState(
            surfaceId = sid, loading = !s.loaded, hasSession = s.hasSession, status = status, rows = s.rows,
            awaitingChoice = s.awaiting, prompt = s.prompt, promptKey = s.promptKey, promptChanged = s.promptChanged, answering = s.answering, draft = s.draft,
            attachments = s.attachments, sending = s.sending, error = error,
            canSendNow = canSendNow(status, s.awaiting, s.pending.map { it.queued }), sendingNow = s.sendingNow,
            model = s.model, effort = s.effort, defaultModel = s.defaultModel, slashBusy = s.modelBusy || s.mcp.busy, slashCommands = s.commands ?: SLASH_COMMANDS, mode = s.mode, unsupportedModes = s.unsupportedModes,
            modelBusy = s.modelBusy, modelError = s.modelError, modelApplied = s.modelApplied, mcp = s.mcp,
            models = s.account?.let { catalogs[it] },
        )
    }

    private fun fail(message: String) { error = message; publish() }

    private suspend fun readPrompt(sid: String, afterAnswer: Boolean = false, refused: Boolean = false) {
        val s = chatOf(sid)
        var prompt: ChatPrompt? = null
        var ready = false
        try {
            val r = callRpc("chat.prompt", buildJsonObject { put("surface_id", sid) }, 5_000).jsonObject
            (r["prompt"] as? JsonObject)?.let { prompt = json.decodeFromJsonElement(ChatPrompt.serializer(), it) }
            ready = r["input_ready"]?.jsonPrimitive?.booleanOrNull == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed read says nothing about the dialog: keep the card. The Gateway checks every answer anyway.
            prompt = s.prompt; ready = false
        }
        // A read that started before the answer still shows the old menu; it must not re-enable the buttons.
        if (sid != cur || (s.answering && !afterAnswer)) return
        // An agent flagged "needs input" that is really at the normal prompt must not lock the composer.
        // Just after an answer, "no menu and no input box" is usually the screen mid-page: keep waiting.
        s.awaiting = prompt != null || (!ready && (status == SurfaceAgentStatus.NEEDS_INPUT || withinAnswerGrace(s)))
        showPrompt(s, prompt, refused)
        s.answering = false
        if (refused && prompt == null) error = "選單已變動，請再看一次"
        publish()
    }

    override fun setDraft(text: String) {
        val sid = cur ?: return
        chatOf(sid).draft = text
        publish()
    }

    override fun consumeError() { error = null; publish() }

    override fun answer(option: ChatOption) {
        val sid = cur ?: return
        val s = chatOf(sid)
        if (s.answering || !s.awaiting) return
        s.answering = true
        s.promptChanged = false
        s.answeredAt = now()
        val promptId = s.prompt?.promptId
        publish()
        scope.launch {
            var refused = false
            chatOf(sid).inputMutex.withLock {
                try {
                    callRpc("chat.answer", buildJsonObject {
                        put("surface_id", sid); put("key", option.key); if (promptId != null) put("prompt_id", promptId)
                    }, 5_000)
                    delay(500)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    refused = rpcError(e).first == INVALID_PARAMS
                    // A timeout or a lost connection: the key may or may not have reached Claude.
                    if (!refused) fail("沒有收到回應，請確認對話框是否還在")
                }
            }
            readPrompt(sid, afterAnswer = true, refused)
        }
    }

    override fun refreshMode() {
        val sid = cur ?: return
        scope.launch {
            chatOf(sid).inputMutex.withLock {
                chatOf(sid).mode = try {
                    callRpc("chat.mode.get", buildJsonObject { put("surface_id", sid) }, 5_000).jsonObject["mode"]?.jsonPrimitive?.contentOrNull
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            publish()
        }
    }

    override fun setMode(mode: PermissionMode) {
        val sid = cur ?: return
        val s = chatOf(sid)
        if (s.mode == mode.wire) return
        scope.launch {
            chatOf(sid).inputMutex.withLock {
                try {
                    callRpc("chat.mode.set", buildJsonObject { put("surface_id", sid); put("mode", mode.wire) }, 20_000)
                    s.mode = mode.wire
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The cycle may have stopped on another mode; the next refresh reads it.
                    s.mode = null
                    val (code, message) = rpcError(e)
                    if (code == MODE_UNSUPPORTED) s.unsupportedModes += mode.wire
                    fail(message?.takeIf { it.any { c -> c in '\u4e00'..'\u9fff' } } ?: "切換模式失敗，請到終端確認")
                }
            }
            publish()
        }
    }

    private fun gatewayMessage(e: Exception, fallback: String) = rpcError(e).second?.takeIf { it.isNotBlank() } ?: fallback

    override fun setModel(model: String?, effort: String?) {
        val sid = cur ?: return
        val s = chatOf(sid)
        if (s.modelBusy || (model == null && effort == null)) return
        s.modelBusy = true; s.modelError = null
        publish()
        scope.launch {
            try {
                chatOf(sid).inputMutex.withLock {
                    try {
                        val r = callRpc("chat.model.set", buildJsonObject {
                            put("surface_id", sid); if (model != null) put("model", model); if (effort != null) put("effort", effort)
                        }, 45_000).jsonObject // Gateway cap + 15 s (slash.rs timeouts)
                        val (m, eff) = modelSetResult(r, effort)
                        if (m != null) { s.model = m; model?.let { s.defaultModel = it } }
                        if (eff != null) s.effort = eff
                        s.modelApplied++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        s.modelError = gatewayMessage(e, "切換模型失敗")
                    }
                }
            } finally {
                s.modelBusy = false
                publish()
            }
        }
    }

    override fun loadMcp() = mcpRun(emptyList())

    override fun reconnectMcp(names: List<String>) = mcpRun(names)

    /** Reconnects [names] one by one, then reads the list; one run per surface at a time. */
    private fun mcpRun(names: List<String>) {
        val sid = cur ?: return
        val s = chatOf(sid)
        if (s.mcp.busy) return
        s.mcp = s.mcp.copy(busy = true, message = null)
        publish()
        scope.launch {
            try {
                val lines = names.map { name ->
                    chatOf(sid).inputMutex.withLock {
                        try {
                            callRpc("chat.mcp.reconnect", buildJsonObject { put("surface_id", sid); put("name", name) }, 55_000)
                                .jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: name
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            gatewayMessage(e, "重新連線失敗：$name")
                        }
                    }
                }
                val list = chatOf(sid).inputMutex.withLock {
                    try {
                        Result.success(parseMcpServers(callRpc("chat.mcp.list", buildJsonObject { put("surface_id", sid) }, 25_000).jsonObject))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(Exception(gatewayMessage(e, "讀取 MCP 伺服器失敗")))
                    }
                }
                val message = (lines + listOfNotNull(list.exceptionOrNull()?.message)).joinToString("\n").ifEmpty { null }
                s.mcp = McpPanel(loaded = true, servers = list.getOrDefault(emptyList()), message = message)
            } finally {
                s.mcp = s.mcp.copy(busy = false)
                publish()
            }
        }
    }

    override fun stop() {
        val sid = cur ?: return
        val s = chatOf(sid)
        // One Esc per tap run: queued extras would hit the terminal together once the lock frees.
        if (s.stopping) return
        s.stopping = true
        scope.launch {
            try {
                s.inputMutex.withLock {
                    try { sendInput(sid, "\u001b", "key") } catch (e: CancellationException) { throw e } catch (e: Exception) { fail("停止失敗") }
                }
            } finally {
                s.stopping = false
            }
        }
    }

    private suspend fun sendInput(sid: String, text: String, kind: String) {
        callRpc("mobile.terminal.input", buildJsonObject {
            put("surface_id", sid); put("text", text); put("input_kind", kind); put("client_id", "android-client")
        }, 5_000)
    }

    override fun send() {
        val sid = cur ?: return
        if (!_state.value.canSend) return
        val s = chatOf(sid)
        val draft = s.draft
        val sent = s.attachments
        val message = composeMessage(draft, sent.mapNotNull { it.remotePath })
        s.sending = true
        publish()
        scope.launch {
            try {
                chatOf(sid).inputMutex.withLock { deliver(sid, s, draft, sent, message) }
            } finally {
                s.sending = false
                publish()
            }
        }
    }

    // Not Escape: that kills a running command, and once the queue was just taken it aborts the new turn.
    override fun sendNow() {
        val sid = cur ?: return
        val s = chatOf(sid)
        if (s.sendingNow || !_state.value.canSendNow) return
        val waiting = s.pending
        s.sendingNow = true
        publish()
        scope.launch {
            try {
                val pressed = chatOf(sid).inputMutex.withLock { pressSendNow(sid, s, waiting) }
                if (!pressed) return@launch
                var left = SEND_NOW_TIMEOUT_MS
                while (left > 0 && s.pending.any { it in waiting }) { delay(250); left -= 250 }
                // Updates only arrive for the visible surface, so elsewhere "still pending" means nothing.
                if (sid == cur && active && s.pending.any { it in waiting }) fail("Claude 還沒收下訊息，仍在排隊中")
            } finally {
                s.sendingNow = false
                publish()
            }
        }
    }

    private suspend fun pressSendNow(sid: String, s: SurfaceChat, waiting: List<Pend>): Boolean {
        if (!inputReady(sid, s, "訊息仍在排隊中") || s.pending.none { it in waiting }) return false
        try {
            SEND_NOW_KEYS.forEach { sendInput(sid, it, "key") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("立即送出失敗，訊息仍在排隊中")
            return false
        }
        return true
    }

    /** Whether the screen shows the ordinary input box; otherwise tells the user why, ending with [kept]. */
    private suspend fun inputReady(sid: String, s: SurfaceChat, kept: String): Boolean {
        val r = try {
            callRpc("chat.prompt", buildJsonObject { put("surface_id", sid) }, 5_000).jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("無法確認終端狀態，$kept")
            return false
        }
        val prompt = (r["prompt"] as? JsonObject)?.let { json.decodeFromJsonElement(ChatPrompt.serializer(), it) }
        val ready = r["input_ready"]?.jsonPrimitive?.booleanOrNull == true
        // Enter would pick the menu's default option, so never type while a menu may be open.
        if (prompt != null) {
            s.awaiting = true
            showPrompt(s, prompt)
            fail("Claude 正在等你選擇，$kept")
            return false
        }
        // The agent state lags the screen by seconds, so an unreadable screen may be an unparsed menu.
        if (!ready) fail("終端現在不是輸入狀態，$kept，請到終端確認")
        return ready
    }

    private suspend fun deliver(sid: String, s: SurfaceChat, draft: String, sent: List<ChatAttachment>, message: String) {
        if (!inputReady(sid, s, "訊息還沒送出")) return
        try {
            sendInput(sid, message, "text")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail("送出失敗，訊息還在輸入框")
        }
        delay(250)
        var enterFailed = false
        try {
            sendInput(sid, "\r", "key")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            enterFailed = true
        }
        if (s.draft == draft) s.draft = ""
        val sentIds = sent.mapTo(HashSet()) { it.id }
        s.attachments = s.attachments.filterNot { it.id in sentIds }
        if (enterFailed) return fail("文字已送到終端，但沒有按到 Enter，請到終端確認")
        val pend = Pend(message, queued = sid == cur && status == SurfaceAgentStatus.WORKING)
        s.pending = s.pending + pend
        refreshRows(s)
        scope.launch {
            delay(ECHO_MS)
            pend.queued = true
            if (sid == cur) publish()
            delay(PENDING_TIMEOUT_MS - ECHO_MS)
            // A long tool run keeps Claude Code's queue closed; only expire once the agent is idle.
            while (pend in s.pending && sid == cur && status != SurfaceAgentStatus.IDLE) delay(30_000)
            if (pend in s.pending) {
                s.pending = s.pending - pend
                refreshRows(s)
                if (sid == cur) publish()
            }
        }
    }

    override fun attach(name: String, uri: Uri) {
        val sid = cur ?: return
        val s = chatOf(sid)
        val id = UUID.randomUUID().toString()
        s.attachments = s.attachments + ChatAttachment(id, name, uri)
        publish()
        uploadJobs[id] = scope.launch {
            try {
                val stream = withContext(io) { openStream(uri) }
                if (stream == null) { dropAttachment(sid, id); return@launch fail("讀不到檔案：$name") }
                upload(sid, id, name, stream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TooBigException) {
                dropAttachment(sid, id); fail("檔案超過 20 MB")
            } catch (e: Exception) {
                dropAttachment(sid, id); fail("上傳失敗：$name")
            } finally {
                uploadJobs.remove(id)
            }
        }
    }

    private class TooBigException : Exception()

    private fun dropAttachment(sid: String, id: String) {
        val s = chatOf(sid)
        s.attachments = s.attachments.filterNot { it.id == id }
        if (sid == cur) publish()
    }

    /** Streams [input] to the Mac in 1 MB chunks; the first reply's path is passed back to append. */
    internal suspend fun upload(sid: String, id: String, name: String, input: InputStream) {
        var path: String? = null
        var total = 0L
        val buf = ByteArray(UPLOAD_CHUNK)
        input.use {
            while (true) {
                val n = withContext(io) { readFully(it, buf) }
                if (n == 0 && path != null) break
                total += n
                if (total > UPLOAD_LIMIT) throw TooBigException()
                val prev = path
                val data = withContext(io) { Base64.getEncoder().encodeToString(buf.copyOf(n)) }
                val r = callRpc("file.upload", buildJsonObject {
                    put("surface_id", sid); put("name", name); put("data_base64", data)
                    prev?.let { p -> put("path", p) }
                }, 60_000).jsonObject
                path = r["path"]!!.jsonPrimitive.content
                if (n < UPLOAD_CHUNK) break
            }
        }
        val s = chatOf(sid)
        s.attachments = s.attachments.map { if (it.id == id) it.copy(remotePath = path) else it }
        if (sid == cur) publish()
    }

    override fun removeAttachment(id: String) {
        uploadJobs.remove(id)?.cancel()
        val sid = cur ?: return
        dropAttachment(sid, id)
    }

    override suspend fun readFile(path: String, maxPx: Int?): ByteArray? {
        if (!path.startsWith(CHAT_IMAGE_PREFIX)) return readChunks("file.read", "path", path, maxPx)
        val (ref, file) = path.removePrefix(CHAT_IMAGE_PREFIX).split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        // The original file is cheaper to fetch than base64 inside a transcript line, but may be gone.
        // Only file.read can return a server-side thumbnail; chat.image always sends the full image.
        return file.takeIf { it.isNotEmpty() }?.let { readChunks("file.read", "path", it, maxPx) }
            ?: readChunks("chat.image", "ref", ref, null)
    }

    private suspend fun readChunks(method: String, key: String, value: String, maxPx: Int?): ByteArray? {
        val sid = cur ?: return null
        return try {
            val out = ByteArrayOutputStream()
            var size = -1L
            while (true) {
                val r = callRpc(method, buildJsonObject {
                    put("surface_id", sid); put(key, value); put("offset", out.size()); put("length", READ_CHUNK)
                    if (maxPx != null) put("max_px", maxPx)
                }, 30_000).jsonObject
                val sz = r["size"]?.jsonPrimitive?.longOrNull ?: return null
                if (size >= 0 && sz != size) return null
                size = sz
                if (out.size() >= size) break
                val b64 = r["data_base64"]?.jsonPrimitive?.contentOrNull ?: return null
                val data = withContext(io) { Base64.getDecoder().decode(b64) }
                if (data.isEmpty()) return null
                out.write(data)
                if (out.size() >= size) break
            }
            out.toByteArray()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}
