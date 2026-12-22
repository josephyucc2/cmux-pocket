package app.cmuxpocket.chat

import android.net.Uri
import app.cmuxpocket.ui.SurfaceAgentStatus
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One transcript event as the Gateway sends it (`chat.history` / `chat.update`). */
@Serializable
data class ChatItem(
    val id: String,
    /** `user`, `text`, `thinking`, `narration`, `tool`, `tool_result` or `compactSummary`; anything else is ignored. */
    val kind: String,
    val text: String? = null,
    val seconds: Int? = null,
    @SerialName("tool_id") val toolId: String? = null,
    val name: String? = null,
    val summary: String? = null,
    val input: String? = null,
    val ok: Boolean = true,
    /** Line count of the untruncated tool result. */
    val lines: Int = 0,
    /** Images pasted into a user prompt. */
    val images: List<ChatImageRef> = emptyList(),
    /** ISO-8601 time of the transcript line; only sent with `compactSummary`. */
    val timestamp: String? = null,
    /** Edit / MultiEdit / Write only, from Gateways that compute it; [input] is then just the file path. */
    val diff: ChatDiff? = null,
)

/**
 * A tool's line diff: each of [lines] starts with ' ' (unchanged), '-' (removed), '+' (added), or is "@"
 * for unchanged lines left out. [add] / [del] count the whole diff; [more] lines were cut.
 */
@Serializable
data class ChatDiff(val add: Int = 0, val del: Int = 0, val lines: List<String> = emptyList(), val more: Int = 0)

/** An image inside the transcript ([ref] for `chat.image`) and the file it came from, when known. */
@Serializable
data class ChatImageRef(val ref: String, val path: String? = null)

@Serializable
data class ChatOption(val key: String, val label: String)

@Serializable
data class ChatPrompt(
    @SerialName("prompt_id") val promptId: String,
    val question: String,
    /** The dialog's title and content (command, tool call, URL, diff) the answer approves. */
    val body: String = "",
    val options: List<ChatOption>,
)

enum class ChatToolState { DONE, FAILED, RUNNING, WAITING, STOPPED }

data class ChatTool(
    val id: String,
    val name: String,
    val summary: String,
    val input: String,
    val state: ChatToolState,
    val result: String? = null,
    val resultLines: Int = 0,
    val diff: ChatDiff? = null,
)

/** One visible row of the conversation, oldest first in [ChatUiState.rows]. */
sealed interface ChatRow {
    val key: String

    data class User(
        override val key: String,
        val text: String,
        val pending: Boolean = false,
        /** Attached images: file paths, or [chatImagePath]s for images inside the transcript. */
        val files: List<String> = emptyList(),
    ) : ChatRow
    data class Assistant(override val key: String, val markdown: String, val files: List<String>) : ChatRow
    data class Thinking(override val key: String, val seconds: Int?, val text: String) : ChatRow
    /** Claude Code's progress summary between tool runs ("… · summary" in the terminal); always visible. */
    data class Narration(override val key: String, val markdown: String) : ChatRow
    /** The summary Claude Code continues from after a compaction; [timestamp] is ISO-8601. */
    data class Summary(override val key: String, val markdown: String, val timestamp: String?) : ChatRow
    /** One tool, or a merged run of consecutive tools. */
    data class Tools(override val key: String, val tools: List<ChatTool>, val files: List<String>) : ChatRow
}

data class ChatAttachment(
    val id: String,
    val name: String,
    val uri: Uri,
    /** Absolute path on the Mac once uploaded; null while uploading. */
    val remotePath: String? = null,
)

data class ChatUiState(
    val surfaceId: String? = null,
    val loading: Boolean = true,
    /** False when the surface has no Claude session. */
    val hasSession: Boolean = false,
    val status: SurfaceAgentStatus = SurfaceAgentStatus.UNKNOWN,
    val rows: List<ChatRow> = emptyList(),
    /** True while the user must answer a menu: show the card, disable the composer. */
    val awaitingChoice: Boolean = false,
    /** Parsed menu; null while [awaitingChoice] means "could not read it, use the terminal". */
    val prompt: ChatPrompt? = null,
    /** Key for the card's fold and scroll state, see [promptFoldKey]. */
    val promptKey: String? = null,
    /** The last answer was refused because the dialog had changed; [prompt] is what is on screen now. */
    val promptChanged: Boolean = false,
    /** An answer was sent; option buttons stay disabled until the next menu read. */
    val answering: Boolean = false,
    val draft: String = "",
    val attachments: List<ChatAttachment> = emptyList(),
    val sending: Boolean = false,
    /** Messages wait in Claude Code's queue while it works: offer "send now". */
    val canSendNow: Boolean = false,
    /** "Send now" was pressed and the queue has not been taken yet. */
    val sendingNow: Boolean = false,
    /** Model id and effort of Claude's newest reply; null before the first one. */
    val model: String? = null,
    val effort: String? = null,
    /** Gateway name of the permission mode (see [PermissionMode]); null when it could not be read. */
    val mode: String? = null,
    /** Commands for the "/" menu: the Gateway's list, or the built-in fallback. */
    val slashCommands: List<SlashCommand> = SLASH_COMMANDS,
    /** Modes this session turned out not to offer. */
    val unsupportedModes: Set<String> = emptySet(),
    /** `chat.model.set` is running for this surface; the model sheet shows progress and cannot resend. */
    val modelBusy: Boolean = false,
    /** The Gateway's message from the last failed `chat.model.set`. */
    val modelError: String? = null,
    /** Counts successful `chat.model.set`s, so an open sheet knows its apply went through. */
    val modelApplied: Int = 0,
    val mcp: McpPanel = McpPanel(),
    /** The account's model catalog from `chat.models`; null = no catalog, the sheet shows the aliases ([MODEL_OPTIONS]). */
    val models: List<ChatModel>? = null,
    /** The account's default model setting (e.g. `opus[1m]`); null = unknown. */
    val defaultModel: String? = null,
    /** A model or MCP call holds the input lock: sends and stops wait for it. */
    val slashBusy: Boolean = false,
    /** One-shot message for a toast; clear with [ChatActions.consumeError]. */
    val error: String? = null,
) {
    val canSend: Boolean
        get() = !awaitingChoice && !sending && (draft.isNotBlank() || attachments.isNotEmpty()) &&
            attachments.all { it.remotePath != null }
}

enum class PermissionMode(val wire: String) { MANUAL("manual"), ACCEPT_EDITS("accept_edits"), PLAN("plan"), AUTO("auto") }

/** Everything the chat screens may ask for. Drafts and attachments are kept per surface. */
interface ChatActions {
    val state: StateFlow<ChatUiState>
    fun setDraft(text: String)
    fun send()
    /** Makes Claude Code take every queued message now; it cannot pick a single one. */
    fun sendNow()
    /** Sends Escape to the surface. */
    fun stop()
    fun answer(option: ChatOption)
    fun attach(name: String, uri: Uri)
    fun removeAttachment(id: String)
    fun consumeError()
    /** Reads the permission mode off the terminal into [ChatUiState.mode]. */
    fun refreshMode()
    fun setMode(mode: PermissionMode)
    /** `chat.model.set` with only what changed (null = keep); runs to the end even if the sheet closes. */
    fun setModel(model: String?, effort: String?)
    /** `chat.mcp.list` into [ChatUiState.mcp]. */
    fun loadMcp()
    /** `chat.mcp.reconnect` for each name, then lists again. */
    fun reconnectMcp(names: List<String>)
    /** Reads a file from the Mac; null when it is missing, refused or the connection failed.
     *  [maxPx] asks the gateway for a JPEG thumbnail (old gateways ignore it and send the original). */
    suspend fun readFile(path: String, maxPx: Int? = null): ByteArray?
    /** The download shown above the composer; null when there is none. */
    val download: StateFlow<ChatDownload?>
    /**
     * Saves a file from the Mac (any type, up to 100 MB) or a pasted image of the conversation shown now through
     * [sink]. Without a sink (Android 8 and 9) the activity is asked to let the user pick the place once the file's
     * name is known, and the download waits for [downloadPicked]. False while another download waits, runs or is cleaning up.
     */
    fun download(path: String, sink: DownloadSink? = null): Boolean
    /** The place the user picked for the waiting download, null when they backed out; one nobody waits for is removed. */
    fun downloadPicked(sink: DownloadSink?)
    fun cancelDownload()
    /** Clears a finished or failed download. */
    fun dismissDownload()
}
