package app.cmuxpocket.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.protocol.WorkspaceInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun normalizeCwd(raw: String): String? =
    raw.trim().takeIf { it.isNotEmpty() }?.let { if (it.length > 1) it.trimEnd('/').ifEmpty { "/" } else it }

/** Push [folder] onto the recent list: normalized, newest first, no duplicates, capped. */
fun pushRecentFolder(recent: List<String>, folder: String, max: Int = 10): List<String> {
    val f = normalizeCwd(folder) ?: return recent
    return (listOf(f) + recent.mapNotNull(::normalizeCwd)).distinct().take(max)
}

val CLAUDE_ACCOUNTS = listOf("main", "b", "c", "d")

/** One of [CLAUDE_ACCOUNTS]; anything else (null, old value) means the main account. */
fun normalizeClaudeAccount(raw: String?): String = raw?.takeIf { it in CLAUDE_ACCOUNTS } ?: "main"

/** TIMEOUT means the Mac never answered in time: the tab may exist anyway, so a retry can open a second one. */
enum class ClaudeStartErrorKind { NOT_FOUND, NOT_ABSOLUTE, TIMEOUT, NOT_CONNECTED, OTHER }

/** [detail] = path for NOT_FOUND, gateway message for OTHER, else empty. */
data class ClaudeStartError(val kind: ClaudeStartErrorKind, val detail: String = "")

/** Wording (ours or the gateway's) that says "no answer in time" rather than "refused". */
private val NO_ANSWER = listOf(
    "timed out", "timeout", "no response", "no reply", "no answer",
    "did not respond", "didn't respond", "not responding", "unresponsive"
)

/** Pull the gateway "message" out of "RPC Error: {json}" (raw text otherwise) and classify it. */
fun classifyClaudeStartError(raw: String?): ClaudeStartError {
    val text = raw.orEmpty().trim()
    val msg = if (text.startsWith("RPC Error:")) {
        runCatching {
            Json.parseToJsonElement(text.removePrefix("RPC Error:").trim())
                .jsonObject["message"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: text
    } else text
    return when {
        msg.startsWith("Working directory not found:") ->
            ClaudeStartError(ClaudeStartErrorKind.NOT_FOUND, msg.removePrefix("Working directory not found:").trim())
        msg.startsWith("Working directory must be an absolute path") ->
            ClaudeStartError(ClaudeStartErrorKind.NOT_ABSOLUTE)
        NO_ANSWER.any { msg.contains(it, ignoreCase = true) } -> ClaudeStartError(ClaudeStartErrorKind.TIMEOUT)
        msg.contains("not connected", ignoreCase = true) || msg.contains("disconnected", ignoreCase = true) ->
            ClaudeStartError(ClaudeStartErrorKind.NOT_CONNECTED)
        else -> ClaudeStartError(ClaudeStartErrorKind.OTHER, msg)
    }
}

/** Folders to offer: recent, then selected tab, rest of the active workspace, other workspaces. */
fun claudeCwdCandidates(
    workspaces: List<WorkspaceInfo>,
    activeWorkspaceKey: String?,
    selectedSurfaceId: String?,
    recent: List<String> = emptyList()
): List<String> {
    val all = workspaces.flatMap { it.surfaces }
    val selected = all.filter { it.id == selectedSurfaceId }
    val active = workspaces.filter { it.stableKey == activeWorkspaceKey }.flatMap { it.surfaces }
    val rest = workspaces.filter { it.stableKey != activeWorkspaceKey }.flatMap { it.surfaces }
    return (recent + (selected + active + rest).mapNotNull { it.cwd })
        .mapNotNull(::normalizeCwd)
        .distinct()
}

@Composable
fun NewClaudeSessionDialog(
    workspaceName: String,
    candidates: List<String>,
    initialAccount: String,
    onDismissRequest: () -> Unit,
    /** Start the session; [onResult] gets null on success or the raw error message. */
    onConfirm: (cwd: String, prompt: String?, account: String, onResult: (error: String?) -> Unit) -> Unit
) {
    val theme = CmuxTheme.colors
    var cwd by remember { mutableStateOf(candidates.firstOrNull().orEmpty()) }
    var prompt by remember { mutableStateOf("") }
    var account by remember { mutableStateOf(normalizeClaudeAccount(initialAccount)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<ClaudeStartError?>(null) }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = theme.onContainer,
        unfocusedTextColor = theme.onContainer,
        focusedBorderColor = theme.primary,
        unfocusedBorderColor = theme.divider
    )

    AlertDialog(
        onDismissRequest = onDismissRequest,
        containerColor = theme.containerBg,
        titleContentColor = theme.onContainer,
        textContentColor = theme.onContainer,
        title = { Text(stringResource(R.string.dlg_new_claude_title), fontSize = 18.sp) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.dlg_new_claude_desc, workspaceName),
                    fontSize = 13.sp,
                    color = theme.onContainerMuted
                )
                Text(
                    text = stringResource(R.string.dlg_new_claude_account_label),
                    fontSize = 11.sp,
                    color = theme.onContainerMuted
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CLAUDE_ACCOUNTS.forEach { a ->
                        FilterChip(
                            selected = a == account,
                            onClick = { account = a },
                            label = {
                                Text(if (a == "main") stringResource(R.string.dlg_new_claude_account_main) else a)
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                labelColor = theme.onContainer,
                                selectedContainerColor = theme.primary,
                                selectedLabelColor = theme.onPrimary
                            )
                        )
                    }
                }
                OutlinedTextField(
                    value = cwd,
                    onValueChange = { cwd = it; error = null },
                    label = { Text(stringResource(R.string.dlg_new_claude_folder_label)) },
                    placeholder = { Text(stringResource(R.string.dlg_new_claude_folder_placeholder)) },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                if (candidates.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.dlg_new_claude_recent),
                        fontSize = 11.sp,
                        color = theme.onContainerMuted
                    )
                    candidates.forEach { path ->
                        Text(
                            text = path,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (path == cwd.trim()) theme.primary else theme.onContainer,
                            modifier = Modifier.fillMaxWidth().clickable { cwd = path; error = null }.padding(vertical = 6.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it; error = null },
                    label = { Text(stringResource(R.string.dlg_new_claude_prompt_label)) },
                    placeholder = { Text(stringResource(R.string.dlg_new_claude_prompt_placeholder)) },
                    minLines = 3,
                    maxLines = 6,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let { e ->
                    Text(
                        text = when (e.kind) {
                            ClaudeStartErrorKind.NOT_FOUND -> stringResource(R.string.dlg_new_claude_err_not_found, e.detail)
                            ClaudeStartErrorKind.NOT_ABSOLUTE -> stringResource(R.string.dlg_new_claude_err_absolute)
                            ClaudeStartErrorKind.TIMEOUT -> stringResource(R.string.dlg_new_claude_err_timeout)
                            ClaudeStartErrorKind.NOT_CONNECTED -> stringResource(R.string.dlg_new_claude_err_disconnected)
                            ClaudeStartErrorKind.OTHER -> stringResource(R.string.dlg_new_claude_err_other, e.detail)
                        },
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    busy = true
                    error = null
                    onConfirm(cwd.trim(), prompt.trim().ifEmpty { null }, account) { err ->
                        busy = false
                        if (err != null) error = classifyClaudeStartError(err)
                    }
                },
                enabled = cwd.trim().isNotEmpty() && !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = theme.primary,
                    contentColor = theme.onPrimary
                )
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = theme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.dlg_new_claude_starting))
                } else {
                    Text(stringResource(R.string.dlg_new_claude_start))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismissRequest,
                colors = ButtonDefaults.textButtonColors(contentColor = theme.onContainerMuted)
            ) {
                Text(stringResource(R.string.dlg_new_claude_cancel))
            }
        }
    )
}
