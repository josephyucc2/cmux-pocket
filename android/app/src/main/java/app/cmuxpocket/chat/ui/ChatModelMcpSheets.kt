package app.cmuxpocket.chat.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.*
import kotlinx.coroutines.launch

private val MODEL_NAMES = listOf("opus" to "Opus", "sonnet" to "Sonnet", "haiku" to "Haiku", "fable" to "Fable")
private val EFFORT_NAMES = listOf("low" to "Low", "medium" to "Medium", "high" to "High", "xhigh" to "xHigh", "max" to "Max")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun close() { scope.launch { sheet.hide() }.invokeOnCompletion { onDismiss() } }
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = sheet,
        shape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp), containerColor = ChatColors.bg, contentColor = ChatColors.ink,
        dragHandle = { Box(Modifier.padding(top = 5.dp).size(36.dp, 5.dp).clip(CircleShape).background(ChatColors.chip)) },
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 24.dp)) { content(::close) }
    }
}

@Composable
private fun PillButton(@StringRes label: Int, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 40.dp).clip(CircleShape).background(if (enabled) ChatColors.blue else ChatColors.chip)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 18.dp),
        Alignment.Center,
    ) { Text(stringResource(label), color = if (enabled) ChatColors.bg else ChatColors.ink3, fontSize = 15.sp, fontWeight = FontWeight.Medium) }
}

/** Opens from the model capsule in the composer. */
@Composable
internal fun ChatModelSheet(state: ChatUiState, actions: ChatActions, onDismiss: () -> Unit) {
    var model by remember { mutableStateOf(modelAlias(state.model)) }
    var effort by remember { mutableStateOf(state.effort?.takeIf { e -> EFFORT_NAMES.any { it.first == e } }) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Sheet(onDismiss) { close ->
        SheetHeader(ChatIcons.Close, stringResource(R.string.chat_close), stringResource(R.string.chat_model_title), null) { close() }
        Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MODEL_NAMES.forEach { (alias, name) ->
                val on = alias == model
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).background(ChatColors.composer)
                        .selectable(selected = on, enabled = !busy, role = Role.RadioButton) { model = alias }.padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, Modifier.weight(1f), color = if (on) ChatColors.blue else ChatColors.ink, fontSize = 16.sp, fontWeight = if (on) FontWeight.Medium else null)
                    if (on) Icon(ChatIcons.Check, null, tint = ChatColors.blue, modifier = Modifier.size(20.dp))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ChatColors.composer).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            EFFORT_NAMES.forEach { (value, name) ->
                val on = value == effort
                Box(
                    Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(9.dp)).background(if (on) ChatColors.chip else Color.Transparent)
                        .selectable(selected = on, enabled = !busy, role = Role.RadioButton) { effort = value },
                    Alignment.Center,
                ) { Text(name, color = if (on) ChatColors.ink else ChatColors.ink2, fontSize = 12.sp, maxLines = 1) }
            }
        }
        Spacer(Modifier.height(14.dp))
        error?.let { Text(it, color = ChatColors.amber, fontSize = 14.sp, modifier = Modifier.padding(bottom = 10.dp)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton(R.string.chat_model_apply, enabled = !busy && model != null) {
                busy = true; error = null
                scope.launch {
                    val err = actions.setModel(model!!, effort)
                    busy = false
                    if (err == null) close() else error = err
                }
            }
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = ChatColors.blue, trackColor = ChatColors.composerLine, strokeWidth = 2.dp)
        }
    }
}

private fun mcpStatus(status: String): Pair<Int, Color> = when (status) {
    "connected" -> R.string.chat_mcp_connected to ChatColors.ok
    "failed" -> R.string.chat_mcp_failed to ChatColors.red
    "needs_auth" -> R.string.chat_mcp_needs_auth to ChatColors.amber
    "disabled" -> R.string.chat_mcp_disabled to ChatColors.ink3
    else -> R.string.chat_mcp_pending to ChatColors.blue
}

/** Opens from the ⋮ menu of the chat top bar. */
@Composable
internal fun ChatMcpSheet(actions: ChatActions, onDismiss: () -> Unit) {
    var servers by remember { mutableStateOf<List<McpServer>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun reload() {
        busy = true
        actions.mcpList().onSuccess { servers = it }.onFailure { servers = emptyList(); message = it.message }
        busy = false
    }
    LaunchedEffect(Unit) { reload() }
    fun reconnect(names: List<String>) {
        busy = true; message = null
        scope.launch {
            val lines = names.map { actions.mcpReconnect(it).first }
            reload()
            message = lines.joinToString("\n")
        }
    }
    Sheet(onDismiss) { close ->
        SheetHeader(ChatIcons.Close, stringResource(R.string.chat_close), stringResource(R.string.chat_mcp_title), null) { close() }
        val failed = servers.filter { it.status == "failed" }.map { it.name }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ChatColors.blue, trackColor = ChatColors.composerLine)
        if (failed.isNotEmpty()) PillButton(R.string.chat_mcp_reconnect_failed, !busy, Modifier.padding(vertical = 8.dp)) { reconnect(failed) }
        message?.let { Text(it, color = ChatColors.ink2, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp)) }
        if (!busy && servers.isEmpty() && message == null) Text(stringResource(R.string.chat_mcp_empty), color = ChatColors.ink3, fontSize = 14.sp)
        Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            servers.forEach { s ->
                val (label, color) = mcpStatus(s.status)
                Row(Modifier.fillMaxWidth().background(ChatColors.composer).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, color = ChatColors.ink, fontSize = 16.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).background(color, CircleShape))
                            Text(stringResource(label), Modifier.padding(start = 6.dp), color = ChatColors.ink2, fontSize = 14.sp)
                        }
                        if (s.detail.isNotEmpty()) Text(s.detail, color = ChatColors.ink3, fontSize = 13.sp)
                    }
                    if (mcpCanReconnect(s.status)) PillButton(R.string.chat_mcp_reconnect, !busy) { reconnect(listOf(s.name)) }
                }
            }
        }
    }
}
