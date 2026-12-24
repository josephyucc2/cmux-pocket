package app.cmuxpocket.ui

import app.cmuxpocket.R
import app.cmuxpocket.chat.ui.ChatColors as C
import androidx.compose.ui.res.stringResource
import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionSurfaceDrawer(
    workspaces: List<WorkspaceInfo>,
    activeWorkspace: WorkspaceInfo?,
    surfaces: List<SurfaceInfo>,
    selectedSurfaceId: String?,
    hostLabel: String,
    onSelectSurface: (String) -> Unit,
    onCloseSurface: (String) -> Unit,
    onNewSurfaceClick: () -> Unit,
    onNewClaudeClick: (() -> Unit)? = null,
    onSelectWorkspace: (String) -> Unit,
    onNewWorkspaceClick: () -> Unit,
    onRenameSurface: ((SurfaceInfo) -> Unit)? = null,
    onRenameWorkspace: ((WorkspaceInfo) -> Unit)? = null,
    onCloseWorkspace: ((String) -> Unit)? = null,
    onSettingsClick: () -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    needsMe: app.cmuxpocket.needsme.NeedsMeState? = null,
    onOpenNeedsMeItem: (app.cmuxpocket.needsme.NeedsMeItem) -> Unit = {},
    pinnedArtifacts: List<app.cmuxpocket.artifacts.Artifact> = emptyList(),
    onOpenArtifacts: () -> Unit = {},
    onOpenArtifact: (String) -> Unit = {},
    pinnedKeys: Set<String> = emptySet(),
    onTogglePin: ((SurfaceInfo) -> Unit)? = null,
    onOpenTab: (workspaceId: String, surfaceId: String) -> Unit = { _, surfaceId -> onSelectSurface(surfaceId) },
) {
    var query by remember { mutableStateOf("") }

    // Open fully expanded: the half-height state hid most workspaces behind a second drag.
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = C.sheet,
        contentColor = C.ink,
        scrimColor = C.sheetScrim,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(C.sheetHandle)
            )
        },
        modifier = modifier
    ) {
        // imePadding: the sheet is its own window, so keep the search field above the keyboard.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // Header: title row (actions) + full-width host summary, so a long Tailscale host
            // name never squeezes the buttons.
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.drawer_title),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = C.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // Settings icon button
                        CircleIconButton(
                            icon = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.kb_settings),
                            onClick = {
                                onDismissRequest()
                                onSettingsClick()
                            },
                            background = C.sheetCircle,
                            tint = C.ink
                        )

                        // Close icon button
                        CircleIconButton(
                            icon = Icons.Default.Close,
                            contentDescription = stringResource(R.string.main_close),
                            onClick = onDismissRequest,
                            background = C.sheetCircle,
                            tint = C.ink
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.drawer_host_summary, hostLabel, workspaces.size),
                    fontSize = 12.sp,
                    color = C.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp, bottom = 14.dp)
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (query.isNotBlank()) {
                    val results = searchTabs(workspaces, query)
                    if (results.isEmpty()) item {
                        Text(stringResource(R.string.drawer_search_empty), fontSize = 13.sp, color = C.ink3, modifier = Modifier.padding(start = 2.dp))
                    }
                    items(results, key = { (ws, s) -> ws.id + "/" + s.id }) { (ws, s) ->
                        TabLinkCard(ws, s, s.id == selectedSurfaceId, pinnedKeys, onTogglePin) { onOpenTab(ws.id, s.id); onDismissRequest() }
                    }
                } else {
                val nm = needsMe
                if (nm != null) {
                    val groups = app.cmuxpocket.needsme.groupNeedsMe(nm)
                    if (groups.isNotEmpty() || nm.stale) item {
                        NeedsMeSection(nm, groups) { item -> onOpenNeedsMeItem(item); onDismissRequest() }
                    }
                }
                item {
                    app.cmuxpocket.artifacts.ArtifactQuickAccess(
                        pinned = pinnedArtifacts,
                        onOpenList = { onDismissRequest(); onOpenArtifacts() },
                        onOpen = { url -> onDismissRequest(); onOpenArtifact(url) },
                        rowColor = C.sheetRow,
                        textColor = C.ink,
                    )
                }
                val pinned = pinnedTabs(pinnedKeys, workspaces)
                if (pinned.isNotEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.drawer_pinned),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = C.ink3,
                            letterSpacing = 0.5.sp,
                            modifier = Modifier.padding(start = 2.dp)
                        )
                        for ((ws, s) in pinned) {
                            TabLinkCard(ws, s, s.id == selectedSurfaceId, pinnedKeys, onTogglePin) { onOpenTab(ws.id, s.id); onDismissRequest() }
                        }
                    }
                }
                // Section 1: Surface cards grid
                item {
                    Column {
                        Text(
                            text = stringResource(R.string.drawer_active_surfaces),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = C.ink3,
                            letterSpacing = 0.5.sp,
                            modifier = Modifier.padding(bottom = 8.dp, start = 2.dp)
                        )

                        // 2-column grid layout for surfaces
                        // Surfaces plus the "new" cards share one grid; a lone last cell takes half a row.
                        val cellCount = surfaces.size + 1 + if (onNewClaudeClick != null) 1 else 0
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (pair in (0 until cellCount).chunked(2)) {
                                Row(
                                    // Both cards take the taller card's height (titles wrap to 2 lines).
                                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    for (i in pair) {
                                        val cellModifier = Modifier.weight(1f).fillMaxHeight()
                                        if (i < surfaces.size) {
                                            val surface = surfaces[i]
                                            SurfaceCard(
                                                surface = surface,
                                                isSelected = surface.id == selectedSurfaceId,
                                                onClick = {
                                                    onSelectSurface(surface.id)
                                                    onDismissRequest()
                                                },
                                                onClose = { onCloseSurface(surface.id) },
                                                onRename = onRenameSurface?.let { cb -> { cb(surface) } },
                                                pinned = surface.navKey in pinnedKeys,
                                                onTogglePin = onTogglePin?.let { cb -> { cb(surface) } },
                                                modifier = cellModifier
                                            )
                                        } else {
                                            val claude = i > surfaces.size
                                            NewSurfaceCard(
                                                label = stringResource(if (claude) R.string.drawer_new_claude else R.string.drawer_new_surface),
                                                onClick = {
                                                    onDismissRequest()
                                                    if (claude) onNewClaudeClick?.invoke() else onNewSurfaceClick()
                                                },
                                                modifier = cellModifier
                                            )
                                        }
                                    }
                                    if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // Section 2: Workspace Switcher
                item {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp, start = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.drawer_workspace_switcher),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = C.ink3,
                                letterSpacing = 0.5.sp
                            )

                            Text(
                                text = stringResource(R.string.drawer_new),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = C.clayText,
                                modifier = Modifier.clickable {
                                    onDismissRequest()
                                    onNewWorkspaceClick()
                                }
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            workspaces.forEach { ws ->
                                val isCurrent = ws.stableKey == activeWorkspace?.stableKey
                                WorkspaceCard(
                                    workspace = ws,
                                    isCurrent = isCurrent,
                                    onClick = {
                                        onSelectWorkspace(ws.stableKey)
                                        onDismissRequest()
                                    },
                                    onRename = onRenameWorkspace?.let { cb -> { cb(ws) } },
                                    onClose = onCloseWorkspace?.let { cb -> { cb(ws.stableKey) } }
                                )
                            }
                        }
                    }
                }
                }
            }

            SearchField(query) { query = it }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SurfaceCard(
    surface: SurfaceInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    onClose: (() -> Unit)?,
    onRename: (() -> Unit)? = null,
    pinned: Boolean = false,
    onTogglePin: (() -> Unit)? = null,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    val agentStatus = surface.agentStatus()

    val cardBg = if (isSelected) C.sheetRowSelected else C.sheetRow

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(cardBg)
            .clickable(onClick = onClick)
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "#${surface.tabIndex + 1} ${surface.displayTitle}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isSelected) C.blue else C.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )

                Spacer(modifier = Modifier.width(4.dp))
                var menuExpanded by remember { mutableStateOf(false) }
                if (onClose != null || onRename != null || onTogglePin != null) Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.menu_rename),
                            tint = C.ink3,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        modifier = Modifier.background(C.chip)
                    ) {
                        if (onRename != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_rename), color = C.ink) },
                                leadingIcon = {
                                    Icon(Icons.Default.Edit, contentDescription = null, tint = C.ink, modifier = Modifier.size(16.dp))
                                },
                                onClick = {
                                    menuExpanded = false
                                    onRename()
                                }
                            )
                        }
                        if (onTogglePin != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(if (pinned) R.string.drawer_unpin else R.string.drawer_pin), color = C.ink) },
                                leadingIcon = {
                                    Icon(Icons.Default.PushPin, contentDescription = null, tint = C.ink, modifier = Modifier.size(16.dp))
                                },
                                onClick = {
                                    menuExpanded = false
                                    onTogglePin()
                                }
                            )
                        }
                        if (onClose != null) DropdownMenuItem(
                            text = { Text(stringResource(R.string.menu_close), color = C.red) },
                            leadingIcon = {
                                Icon(Icons.Default.Close, contentDescription = null, tint = C.red, modifier = Modifier.size(16.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onClose()
                            }
                        )
                    }
                }
            }

            subtitle?.let { Text(it, fontSize = 11.sp, color = C.ink3, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Agent status badge
                if (agentStatus == SurfaceAgentStatus.WORKING) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(C.chip)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = dotLabel(C.clay, stringResource(R.string.drawer_state_working)),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = C.ink2
                        )
                    }
                } else if (agentStatus == SurfaceAgentStatus.NEEDS_INPUT) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(C.chip)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.drawer_state_needs_input),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = C.blue
                        )
                    }
                } else if (agentStatus == SurfaceAgentStatus.DEAD) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(C.chip)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    ) {
                        Text(
                            // Red only on the dot: C.red text on C.chip at 10sp is ~3:1.
                            text = dotLabel(C.red, stringResource(R.string.drawer_state_dead)),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = C.ink2
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(C.chip)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = stringResource(
                                if (agentStatus == SurfaceAgentStatus.IDLE) {
                                    R.string.drawer_state_idle
                                } else {
                                    R.string.drawer_state_unknown
                                }
                            ),
                            fontSize = 10.sp,
                            color = C.ink3
                        )
                    }
                }
                // cwd only: the bare type ("terminal") says nothing, the badge is enough
                surface.cwd?.takeIf { it.isNotBlank() }?.let { cwd ->
                    Text(
                        text = cwd,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = C.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 6.dp).weight(1f)
                    )
                }
            }
        }
    }
}

/** Full-width tab card for pinned / search rows: shows the workspace name, no rename / close (the tab may be in another workspace). */
@Composable
private fun TabLinkCard(
    ws: WorkspaceInfo,
    s: SurfaceInfo,
    selected: Boolean,
    pinnedKeys: Set<String>,
    onTogglePin: ((SurfaceInfo) -> Unit)?,
    onClick: () -> Unit,
) {
    SurfaceCard(
        surface = s,
        isSelected = selected,
        onClick = onClick,
        onClose = null,
        pinned = s.navKey in pinnedKeys,
        onTogglePin = onTogglePin?.let { cb -> { cb(s) } },
        subtitle = ws.name,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(C.sheetRow)
            .padding(start = 12.dp, end = 4.dp)
            .heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicTextField(
            value = query,
            onValueChange = onChange,
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = C.ink, fontSize = 14.sp),
            cursorBrush = SolidColor(C.ink),
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(stringResource(R.string.drawer_search_hint), fontSize = 14.sp, color = C.ink3)
                    inner()
                }
            }
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { onChange("") }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.drawer_search_clear), tint = C.ink3, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun NewSurfaceCard(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .heightIn(min = 62.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, C.composerLine, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = C.ink2,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = C.ink2
            )
        }
    }
}

@Composable
private fun WorkspaceCard(
    workspace: WorkspaceInfo,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onRename: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null
) {
    val cardBg = if (isCurrent) C.sheetRowSelected else C.sheetRow

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(cardBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f, fill = false)
        ) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = if (isCurrent) C.ink else C.ink2,
                modifier = Modifier.size(20.dp)
            )

            Spacer(modifier = Modifier.width(10.dp))

            Column {
                Text(
                    text = if (isCurrent) stringResource(R.string.drawer_workspace_current, workspace.name) else workspace.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = C.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        R.string.drawer_workspace_meta,
                        workspace.surfaces.size,
                        workspace.pathLabel.ifBlank { stringResource(R.string.drawer_default_path) }
                    ),
                    fontSize = 11.sp,
                    color = C.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isCurrent) {
                Text(
                    text = "● " + stringResource(R.string.drawer_connected),
                    fontSize = 12.sp,
                    color = C.ok,
                    fontWeight = FontWeight.Medium
                )
            } else {
                Text(
                    text = stringResource(R.string.drawer_switch),
                    fontSize = 12.sp,
                    color = C.clayText,
                    fontWeight = FontWeight.Medium
                )
            }

            var menuExpanded by remember { mutableStateOf(false) }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.menu_rename),
                        tint = C.ink3,
                        modifier = Modifier.size(16.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    modifier = Modifier.background(C.chip)
                ) {
                    if (onRename != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.menu_rename), color = C.ink) },
                            leadingIcon = {
                                Icon(Icons.Default.Edit, contentDescription = null, tint = C.ink, modifier = Modifier.size(16.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            }
                        )
                    }
                    if (onClose != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.menu_delete), color = C.red) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = C.red, modifier = Modifier.size(16.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onClose()
                            }
                        )
                    }
                }
            }
        }
}
}

/** "● label" with only the dot coloured; the label keeps the Text's colour. */
private fun dotLabel(dot: Color, label: String) = buildAnnotatedString {
    withStyle(SpanStyle(color = dot)) { append("● ") }
    append(label)
}

@Composable
private fun NeedsMeSection(
    state: app.cmuxpocket.needsme.NeedsMeState,
    groups: List<Pair<String, List<app.cmuxpocket.needsme.NeedsMeItem>>>,
    onClick: (app.cmuxpocket.needsme.NeedsMeItem) -> Unit,
) {
    val now = System.currentTimeMillis()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("待處理", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = C.ink3, letterSpacing = 0.5.sp, modifier = Modifier.padding(start = 2.dp))
        app.cmuxpocket.needsme.needsMeStaleLine(state, now)?.let { Text(it, fontSize = 12.sp, color = C.amber, modifier = Modifier.padding(start = 2.dp)) }
        for ((title, rows) in groups) {
            val color = when (title) {
                "等你回覆" -> C.clay
                "卡住" -> C.red
                "做完待看" -> C.green
                else -> C.amber
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 2.dp, top = 4.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(color))
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = color, modifier = Modifier.padding(start = 6.dp))
            }
            for (it in rows) {
                val base = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.sheetRow)
                Column(
                    (if (it.clickable) base.clickable { onClick(it) } else base).padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        val name = if (it.clickable) "${it.workspaceTitle} / ${it.surfaceTitle}" else it.cwd ?: it.workspaceTitle
                        Text(name, fontSize = 14.sp, color = C.ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        app.cmuxpocket.needsme.waitedMinutes(it.since, now)?.let { m ->
                            Text("已等 $m 分", fontSize = 12.sp, color = C.ink3, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    if (it.summary.isNotBlank()) Text(it.summary, fontSize = 12.sp, color = C.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
