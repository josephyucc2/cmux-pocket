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

@Composable
private fun ModelRows(rows: List<Pair<String, String>>, selected: String?, enabled: Boolean, onSelect: (String) -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEach { (value, label) ->
            val on = value == selected
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).background(ChatColors.composer)
                    .selectable(selected = on, enabled = enabled, role = Role.RadioButton) { onSelect(value) }.padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, Modifier.weight(1f), color = if (on) ChatColors.blue else ChatColors.ink, fontSize = 16.sp, fontWeight = if (on) FontWeight.Medium else null)
                if (on) Icon(ChatIcons.Check, null, tint = ChatColors.blue, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Opens from the model capsule in the composer. The call runs in the controller: closing the sheet does not stop it. */
@Composable
internal fun ChatModelSheet(state: ChatUiState, actions: ChatActions, onDismiss: () -> Unit) {
    val models = state.models
    val current = if (models == null) currentModelOption(state.model, state.defaultModel) else currentModel(models, state.model)?.id
    // Keyed on having a catalog, not on the list: a refetch must not drop the user's pick.
    var model by remember(models != null) { mutableStateOf(current) }
    var effort by remember { mutableStateOf(state.effort) }
    // The modelApplied count when this sheet's apply was sent; null before that.
    var sentAt by remember { mutableStateOf<Int?>(null) }
    val busy = state.modelBusy
    Sheet(onDismiss) { close ->
        LaunchedEffect(state.modelApplied) { if (sentAt?.let { state.modelApplied > it } == true) close() }
        SheetHeader(ChatIcons.Close, stringResource(R.string.chat_close), stringResource(R.string.chat_model_title), null) { close() }
        if (models == null) {
            ModelRows(MODEL_OPTIONS.map { it to modelOptionLabel(it) }, model, !busy) { model = it }
            if (current == null && modelAlias(state.model)?.removeSuffix("[1m]") in listOf("opus", "sonnet")) {
                Text(stringResource(R.string.chat_model_1m_unknown), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
        } else {
            val (overflow, main) = models.partition { it.section == "overflow" }
            ModelRows(main.map { it.id to it.name }, model, !busy) { model = it }
            if (overflow.isNotEmpty()) {
                Text(stringResource(R.string.chat_model_more), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp, top = 14.dp, bottom = 6.dp))
                ModelRows(overflow.map { it.id to it.name }, model, !busy) { model = it }
            }
        }
        // The selected model's own levels; a level it does not list is neither shown as picked nor sent.
        val efforts = models?.find { it.id == model }?.efforts ?: EFFORTS
        val pickedEffort = effort?.takeIf { it in efforts }
        if (efforts.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ChatColors.composer).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                efforts.forEach { value ->
                    val on = value == pickedEffort
                    Box(
                        Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(9.dp)).background(if (on) ChatColors.chip else Color.Transparent)
                            .selectable(selected = on, enabled = !busy, role = Role.RadioButton) { effort = value },
                        Alignment.Center,
                    ) { Text(effortLabel(value), color = if (on) ChatColors.ink else ChatColors.ink2, fontSize = 12.sp, maxLines = 1) }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        if (sentAt != null && !busy) state.modelError?.let { Text(it, color = ChatColors.amber, fontSize = 14.sp, modifier = Modifier.padding(bottom = 10.dp)) }
        // Only what changed is sent: re-sending the same model would drop a 1M default or ask to re-read the history.
        val newModel = model.takeIf { it != current }
        val newEffort = pickedEffort.takeIf { it != state.effort }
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
