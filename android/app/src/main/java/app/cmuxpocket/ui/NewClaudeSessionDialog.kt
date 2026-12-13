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

/** Folders to offer, most relevant first: selected tab, rest of the active workspace, other workspaces. */
fun claudeCwdCandidates(
    workspaces: List<WorkspaceInfo>,
    activeWorkspaceKey: String?,
    selectedSurfaceId: String?
): List<String> {
    val all = workspaces.flatMap { it.surfaces }
    val selected = all.filter { it.id == selectedSurfaceId }
    val active = workspaces.filter { it.stableKey == activeWorkspaceKey }.flatMap { it.surfaces }
    val rest = workspaces.filter { it.stableKey != activeWorkspaceKey }.flatMap { it.surfaces }
    return (selected + active + rest)
        .mapNotNull { it.cwd?.trim()?.takeIf { c -> c.isNotEmpty() } }
        .map { if (it.length > 1) it.trimEnd('/').ifEmpty { "/" } else it }
        .distinct()
}

@Composable
fun NewClaudeSessionDialog(
    workspaceName: String,
    candidates: List<String>,
    onDismissRequest: () -> Unit,
    onConfirm: (cwd: String, prompt: String?) -> Unit
) {
    val theme = CmuxTheme.colors
    var cwd by remember { mutableStateOf(candidates.firstOrNull().orEmpty()) }
    var prompt by remember { mutableStateOf("") }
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
                OutlinedTextField(
                    value = cwd,
                    onValueChange = { cwd = it },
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
                            modifier = Modifier.fillMaxWidth().clickable { cwd = path }.padding(vertical = 6.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text(stringResource(R.string.dlg_new_claude_prompt_label)) },
                    placeholder = { Text(stringResource(R.string.dlg_new_claude_prompt_placeholder)) },
                    minLines = 3,
                    maxLines = 6,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(cwd.trim(), prompt.trim().ifEmpty { null }) },
                enabled = cwd.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = theme.primary,
                    contentColor = theme.onPrimary
                )
            ) {
                Text(stringResource(R.string.dlg_new_claude_start))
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
