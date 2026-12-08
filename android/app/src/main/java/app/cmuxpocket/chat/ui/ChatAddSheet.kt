package app.cmuxpocket.chat.ui

import androidx.annotation.StringRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.ChatUiState
import app.cmuxpocket.chat.PermissionMode
import kotlinx.coroutines.launch

private class ModeLook(val mode: PermissionMode, val title: String, @StringRes val detail: Int, val icon: ImageVector, val tint: Color)

private val MODES = listOf(
    ModeLook(PermissionMode.MANUAL, "Manual", R.string.chat_permission_manual, ChatIcons.Hand, ChatColors.ink2),
    ModeLook(PermissionMode.ACCEPT_EDITS, "Accept edits", R.string.chat_permission_accept_edits, ChatIcons.Code, ChatColors.purple),
    ModeLook(PermissionMode.PLAN, "Plan", R.string.chat_permission_plan, ChatIcons.Plan, ChatColors.green),
    ModeLook(PermissionMode.AUTO, "Auto", R.string.chat_permission_auto, ChatIcons.Bolt, ChatColors.clayText),
)

/** "Add context" of the Claude app: attachments, and the permission mode on a second page. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatAddSheet(
    state: ChatUiState,
    actions: ChatActions,
    onCamera: () -> Unit,
    onPhotos: () -> Unit,
    onFiles: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var choosingMode by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { actions.refreshMode() }
    fun close() { scope.launch { sheet.hide() }.invokeOnCompletion { onDismiss() } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        shape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp),
        containerColor = ChatColors.bg,
        contentColor = ChatColors.ink,
        dragHandle = {
            Box(Modifier.padding(top = 5.dp).size(36.dp, 5.dp).clip(CircleShape).background(ChatColors.chip))
        },
    ) {
        Crossfade(choosingMode, animationSpec = tween(150), label = "addSheet") { modePage ->
            // Both pages are as tall as in the Claude app, so switching does not move the sheet.
            Column(Modifier.fillMaxWidth().heightIn(min = 364.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                SheetHeader(
                    icon = if (modePage) ChatIcons.Back else ChatIcons.Close,
                    description = stringResource(if (modePage) R.string.chat_back else R.string.chat_close),
                    title = stringResource(if (modePage) R.string.chat_permission_title else R.string.chat_add),
                    subtitle = if (modePage) stringResource(R.string.chat_permission_subtitle) else null,
                ) { if (modePage) choosingMode = false else close() }
                if (modePage) ModePage(state) { actions.setMode(it); close() } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AddCard(ChatIcons.Camera, R.string.chat_add_camera, Modifier.weight(1f)) { onDismiss(); onCamera() }
                        AddCard(ChatIcons.Photo, R.string.chat_add_photo, Modifier.weight(1f)) { onDismiss(); onPhotos() }
                        AddCard(ChatIcons.File, R.string.chat_add_file, Modifier.weight(1f)) { onDismiss(); onFiles() }
                    }
                    Spacer(Modifier.height(12.dp))
                    PermissionRow(state.mode) { choosingMode = true }
                }
            }
        }
    }
}

@Composable
internal fun SheetHeader(icon: ImageVector, description: String, title: String, subtitle: String?, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(66.dp), Alignment.Center) {
        Box(Modifier.align(Alignment.CenterStart).padding(start = 2.dp).size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), Alignment.Center) {
            Icon(icon, description, tint = ChatColors.ink, modifier = Modifier.size(21.dp))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = ChatColors.ink, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, color = ChatColors.ink2, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

@Composable
private fun AddCard(icon: ImageVector, @StringRes label: Int, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier.height(87.dp).clip(shape).border(1.dp, ChatColors.chip, shape).clickable(role = Role.Button, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = ChatColors.ink, modifier = Modifier.size(22.dp))
        Text(stringResource(label), color = ChatColors.ink, fontSize = 16.sp)
    }
}

/** Name of a mode that is not in [MODES]; null is a mode the Gateway could not read. */
@StringRes
internal fun otherModeLabel(mode: String?): Int = when (mode) {
    "bypass" -> R.string.chat_permission_bypass
    "dont_ask" -> R.string.chat_permission_dont_ask
    else -> R.string.chat_permission_unknown
}

@Composable
private fun PermissionRow(mode: String?, onClick: () -> Unit) {
    val look = MODES.find { it.mode.wire == mode }
    val name = look?.title ?: stringResource(otherModeLabel(mode))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(16.dp)).background(ChatColors.composer)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(ChatColors.chip, CircleShape), Alignment.Center) {
            Icon(look?.icon ?: ChatIcons.Bolt, null, tint = ChatColors.ink, modifier = Modifier.size(21.dp))
        }
        Column(Modifier.weight(1f).padding(start = 11.dp)) {
            Text(stringResource(R.string.chat_permission), color = ChatColors.ink, fontSize = 16.sp, lineHeight = 24.sp)
            Text(name, color = ChatColors.ink2, fontSize = 15.sp, lineHeight = 22.sp)
        }
        Icon(ChatIcons.Right, null, tint = ChatColors.ink2, modifier = Modifier.padding(end = 4.dp).size(16.dp))
    }
}

@Composable
private fun ModePage(state: ChatUiState, onPick: (PermissionMode) -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        MODES.forEach { look ->
            val on = look.mode.wire == state.mode
            val enabled = look.mode.wire !in state.unsupportedModes
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).background(ChatColors.composer)
                    .selectable(selected = on, enabled = enabled, role = Role.RadioButton) { onPick(look.mode) }
                    .alpha(if (enabled) 1f else 0.4f).padding(start = 14.dp, end = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(look.icon, null, tint = if (enabled) look.tint else ChatColors.ink2, modifier = Modifier.size(21.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(look.title, color = if (on) ChatColors.blue else ChatColors.ink, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = if (on) FontWeight.Medium else null)
                    Text(
                        stringResource(if (enabled) look.detail else R.string.chat_permission_unsupported),
                        color = if (on) ChatColors.blue else ChatColors.ink2, fontSize = 15.sp, lineHeight = 22.sp,
                    )
                }
                if (on) Icon(ChatIcons.Check, null, tint = ChatColors.blue, modifier = Modifier.size(20.dp))
            }
        }
    }
}
