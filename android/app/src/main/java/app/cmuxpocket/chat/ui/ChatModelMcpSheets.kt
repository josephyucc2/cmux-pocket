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

/** Opens from the model capsule in the composer. The call runs in the controller: closing the sheet does not stop it. */
@Composable
internal fun ChatModelSheet(state: ChatUiState, actions: ChatActions, onDismiss: () -> Unit) {
    val current = currentModelOption(state.model, state.defaultModel)
    var model by remember { mutableStateOf(current) }
    var effort by remember { mutableStateOf(state.effort?.takeIf { e -> EFFORT_NAMES.any { it.first == e } }) }
    // The modelApplied count when this sheet's apply was sent; null before that.
    var sentAt by remember { mutableStateOf<Int?>(null) }
    val busy = state.modelBusy
    Sheet(onDismiss) { close ->
        LaunchedEffect(state.modelApplied) { if (sentAt?.let { state.modelApplied > it } == true) close() }
        SheetHeader(ChatIcons.Close, stringResource(R.string.chat_close), stringResource(R.string.chat_model_title), null) { close() }
        Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MODEL_OPTIONS.forEach { alias ->
                val on = alias == model
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).background(ChatColors.composer)
                        .selectable(selected = on, enabled = !busy, role = Role.RadioButton) { model = alias }.padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(modelOptionLabel(alias), Modifier.weight(1f), color = if (on) ChatColors.blue else ChatColors.ink, fontSize = 16.sp, fontWeight = if (on) FontWeight.Medium else null)
                    if (on) Icon(ChatIcons.Check, null, tint = ChatColors.blue, modifier = Modifier.size(20.dp))
                }
            }
        }
        if (current == null && modelAlias(state.model)?.removeSuffix("[1m]") in listOf("opus", "sonnet")) {
            Text(stringResource(R.string.chat_model_1m_unknown), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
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
        if (sentAt != null && !busy) state.modelError?.let { Text(it, color = ChatColors.amber, fontSize = 14.sp, modifier = Modifier.padding(bottom = 10.dp)) }
        // Only what changed is sent: re-sending the same model would drop a 1M default or ask to re-read the history.
        val newModel = model.takeIf { it != current }
        val newEffort = effort.takeIf { it != state.effort }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton(R.string.chat_model_apply, enabled = !busy && (newModel != null || newEffort != null)) {
                sentAt = state.modelApplied
                actions.setModel(newModel, newEffort)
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

/** Opens from the ⋮ menu of the chat top bar; calls run in the controller and land in [ChatUiState.mcp]. */
@Composable
internal fun ChatMcpSheet(state: ChatUiState, actions: ChatActions, onDismiss: () -> Unit) {
    val panel = state.mcp
    val busy = panel.busy
    LaunchedEffect(Unit) { actions.loadMcp() }
    Sheet(onDismiss) { close ->
        SheetHeader(ChatIcons.Close, stringResource(R.string.chat_close), stringResource(R.string.chat_mcp_title), null) { close() }
        val failed = panel.servers.filter { it.status == "failed" }.map { it.name }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ChatColors.blue, trackColor = ChatColors.composerLine)
        if (failed.isNotEmpty()) PillButton(R.string.chat_mcp_reconnect_failed, !busy, Modifier.padding(vertical = 8.dp)) { actions.reconnectMcp(failed) }
        panel.message?.let { Text(it, color = ChatColors.ink2, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp)) }
        if (!busy && panel.loaded && panel.servers.isEmpty() && panel.message == null) Text(stringResource(R.string.chat_mcp_empty), color = ChatColors.ink3, fontSize = 14.sp)
        Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            panel.servers.forEach { s ->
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
                    if (mcpCanReconnect(s.status)) PillButton(R.string.chat_mcp_reconnect, !busy) { actions.reconnectMcp(listOf(s.name)) }
                }
            }
        }
    }
}
