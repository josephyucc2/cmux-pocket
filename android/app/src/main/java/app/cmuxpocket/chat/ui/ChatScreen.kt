package app.cmuxpocket.chat.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.ChatRow
import app.cmuxpocket.chat.ChatTool
import app.cmuxpocket.chat.ChatToolState
import app.cmuxpocket.chat.ChatUiState
import app.cmuxpocket.chat.PROMPT_BODY_LINES
import app.cmuxpocket.chat.finishedReplyKeys
import app.cmuxpocket.chat.promptAnswerable
import app.cmuxpocket.chat.toolLabel
import app.cmuxpocket.chat.toolTextTruncated
import app.cmuxpocket.ui.SurfaceAgentStatus
import kotlinx.coroutines.flow.filter

/** "Chat | Terminal" switch; each half is a 48dp-high touch target around the 36dp visual. */
@Composable
fun ModeSwitch(chatSelected: Boolean, onSelect: (chat: Boolean) -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.height(48.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().padding(vertical = 6.dp).clip(RoundedCornerShape(10.dp)).background(ChatColors.composer))
        Row(Modifier.padding(horizontal = 3.dp)) {
            listOf(true to R.string.chat_mode_chat, false to R.string.chat_mode_terminal).forEach { (chat, label) ->
                val on = chat == chatSelected
                Box(
                    Modifier.fillMaxHeight().widthIn(min = 52.dp)
                        .selectable(selected = on, role = Role.Tab) { onSelect(chat) }
                        .padding(vertical = 9.dp).clip(RoundedCornerShape(7.dp))
                        .background(if (on) ChatColors.chip else ChatColors.composer)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(label), fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) ChatColors.ink else ChatColors.ink2,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatTopBar(
    title: String,
    status: SurfaceAgentStatus,
    connected: Boolean,
    onOpenDrawer: () -> Unit,
    onShowTerminal: () -> Unit,
    onOpenUsage: (() -> Unit)?,
) {
    val (label, color) = when {
        !connected -> R.string.chat_status_disconnected to ChatColors.ink2
        status == SurfaceAgentStatus.WORKING -> R.string.chat_status_working to ChatColors.clayText
        status == SurfaceAgentStatus.NEEDS_INPUT -> R.string.chat_status_needs_input to ChatColors.amber
        status == SurfaceAgentStatus.IDLE -> R.string.chat_status_idle to ChatColors.ink2
        status == SurfaceAgentStatus.DEAD -> R.string.chat_status_dead to ChatColors.ink2
        else -> R.string.chat_status_unknown to ChatColors.ink2
    }
    val pulse = if (connected && status == SurfaceAgentStatus.WORKING) {
        rememberInfiniteTransition(label = "dot").animateFloat(
            1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dotAlpha",
        ).value
    } else 1f
    Column(Modifier.fillMaxWidth().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 4.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).clickable(role = Role.Button, onClick = onOpenDrawer),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.Menu, stringResource(R.string.chat_open_sessions), tint = ChatColors.ink2, modifier = Modifier.size(20.dp)) }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    title, color = ChatColors.ink, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).alpha(pulse).background(color, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(label), color = color, fontSize = 13.sp, maxLines = 1)
                }
            }
            if (onOpenUsage != null) Box(
                Modifier.size(48.dp).clickable(role = Role.Button, onClick = onOpenUsage),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.DataUsage, stringResource(R.string.usage_open), tint = ChatColors.ink2, modifier = Modifier.size(20.dp)) }
            ModeSwitch(chatSelected = true, onSelect = { if (!it) onShowTerminal() })
        }
    }
}

@Composable
fun ChatScreen(
    actions: ChatActions,
    title: String,
    connected: Boolean,
    onOpenDrawer: () -> Unit,
    onShowTerminal: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenUsage: (() -> Unit)? = null,
) {
    val state by actions.state.collectAsState()
    val context = LocalContext.current
    var preview by remember(state.surfaceId) { mutableStateOf<ChatPreview?>(null) }
    val expanded = remember(state.surfaceId) { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(state.error) {
        state.error?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
            actions.consumeError()
        }
    }

    BoxWithConstraints(modifier.fillMaxSize().background(ChatColors.bg)) {
        val maxCardHeight = maxHeight * 0.6f
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            ChatTopBar(title, state.status, connected, onOpenDrawer, onShowTerminal, onOpenUsage)
            if (state.awaitingChoice) ChoiceCard(state, actions, expanded, onShowTerminal, Modifier.heightIn(max = maxCardHeight))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    !state.hasSession && !state.loading -> Column(
                        Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally,
                    ) {
                        Text(stringResource(R.string.chat_no_session), color = ChatColors.ink2, fontSize = 15.sp)
                        Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onShowTerminal).padding(horizontal = 16.dp), Alignment.Center) {
                            Text(stringResource(R.string.chat_go_terminal), color = ChatColors.clayText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    state.loading && state.rows.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) { Spinner(32) }
                    else -> MessageList(state, actions, expanded) { preview = it }
                }
            }
            ChatComposer(state, actions, Modifier.padding(bottom = 8.dp))
        }
        preview?.let { ChatPreviewOverlay(it, actions) { preview = null } }
    }
}

@Composable
private fun MessageList(
    state: ChatUiState,
    actions: ChatActions,
    expanded: SnapshotStateMap<String, Boolean>,
    onPreview: (ChatPreview) -> Unit,
) {
    val listState = key(state.surfaceId) { rememberLazyListState() }
    // Follow new messages only while the user is parked at the bottom.
    var stick by remember(state.surfaceId) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.filter { !it }.collect {
            stick = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= 8
        }
    }
    val last = state.rows.lastOrNull()?.key
    LaunchedEffect(last, state.rows.size) { if (stick) listState.scrollToItem(0) }

    val reversed = remember(state.rows) { state.rows.asReversed() }
    val finished = remember(state.rows, state.status) { finishedReplyKeys(state.rows, state.status) }
    LazyColumn(Modifier.fillMaxSize(), state = listState, reverseLayout = true, contentPadding = PaddingValues(vertical = 8.dp)) {
        items(reversed, key = { it.key }) { row ->
            // One root per item: reverseLayout would also flip the order of sibling children.
            Column { when (row) {
                is ChatRow.User -> {
                    UserBubble(row)
                    ChatFileStrip(row.files, state.surfaceId, row.key, actions, onPreview)
                    // One button under the last bubble: Claude Code can only send its whole queue.
                    if (row.pending && row.key == last && (state.canSendNow || state.sendingNow)) SendNowButton(state, actions)
                }
                is ChatRow.Assistant -> {
                    AssistantText(row, expanded)
                    ChatFileStrip(row.files, state.surfaceId, row.key, actions, onPreview)
                    // No start padding: the 16dp icon centred in its 48dp target already lines up with the text.
                    if (row.key in finished) CopyIconButton(row.markdown)
                }
                is ChatRow.Thinking -> ThinkingLine(row, expanded)
                is ChatRow.Tools -> {
                    ToolsBlock(row, expanded)
                    ChatFileStrip(row.files, state.surfaceId, row.key, actions, onPreview)
                }
            } }
        }
    }
}

/** A Claude reply; long press opens the copy menu. */
@Composable
private fun AssistantText(row: ChatRow.Assistant, expanded: SnapshotStateMap<String, Boolean>) {
    val selectKey = "select:${row.key}"
    if (expanded[selectKey] == true) {
        // Raw markdown in one Text: a selection across several Texts is copied without line breaks.
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).clip(RoundedCornerShape(8.dp)).background(ChatColors.composer).padding(horizontal = 8.dp)) {
            SelectionContainer(Modifier.padding(top = 8.dp)) { Text(row.markdown, color = ChatColors.ink, fontSize = 15.sp, lineHeight = 23.sp) }
            ExpandLink(stringResource(R.string.chat_select_done)) { expanded.remove(selectKey) }
        }
        return
    }
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var press by remember { mutableStateOf(Offset.Zero) }
    val openMenu = remember { { menu = true } }
    val menuLabel = stringResource(R.string.chat_message_actions)
    Box(
        Modifier.fillMaxWidth()
            .semantics { onLongClick(menuLabel) { openMenu(); true } }
            // Only notes where the finger is, so the menu opens there; the texts inside handle the gesture.
            .pointerInput(Unit) { awaitEachGesture { press = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).position } }
            // Blank space only: texts, code blocks and buttons inside consume the down, so this never starts on them.
            .pointerInput(Unit) { detectTapGestures(onLongPress = { openMenu() }) },
    ) {
        CompositionLocalProvider(LocalMdLongPress provides openMenu) {
            MarkdownText(row.markdown, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        }
        Box(Modifier.offset { press.round() }) {
            DropdownMenu(menu, { menu = false }, Modifier.background(ChatColors.chip)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_copy_all), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; copyText(context, row.markdown) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_select_text), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; expanded[selectKey] = true },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserBubble(row: ChatRow.User) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Spacer(Modifier.weight(0.18f))
        Column(Modifier.weight(0.82f), horizontalAlignment = Alignment.End) {
            // An image-only prompt has no text; its thumbnails follow below.
            if (row.text.isNotBlank()) Box(
                Modifier.alpha(if (row.pending) 0.6f else 1f)
                    .clip(RoundedCornerShape(12.dp)).background(ChatColors.bubble)
                    .combinedClickable(onClick = {}, onLongClick = { copyText(context, row.text) })
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) { Text(row.text, color = ChatColors.ink, fontSize = 15.sp, lineHeight = 23.sp) }
            if (row.pending) Text(stringResource(R.string.chat_pending), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun SendNowButton(state: ChatUiState, actions: ChatActions) {
    val several = state.rows.count { it is ChatRow.User && it.pending } > 1
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable(enabled = !state.sendingNow, role = Role.Button, onClick = actions::sendNow),
            Alignment.CenterEnd,
        ) {
            Text(
                stringResource(if (state.sendingNow) R.string.chat_sending_now else if (several) R.string.chat_send_all_now else R.string.chat_send_now),
                color = if (state.sendingNow) ChatColors.ink2 else ChatColors.clayText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun Chevron(open: Boolean) = Icon(
    if (open) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
    null, tint = ChatColors.ink3, modifier = Modifier.size(16.dp),
)

@Composable
private fun ThinkingLine(row: ChatRow.Thinking, expanded: SnapshotStateMap<String, Boolean>) {
    val k = "think:${row.key}"
    val open = expanded[k] == true
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { expanded[k] = !open },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                row.seconds?.let { stringResource(R.string.chat_thinking_seconds, it) } ?: stringResource(R.string.chat_thinking),
                color = ChatColors.ink3, fontSize = 14.sp,
            )
            Chevron(open)
        }
        if (open) {
            if (row.text.isBlank()) Text(stringResource(R.string.chat_thinking_empty), color = ChatColors.ink3, fontSize = 14.sp, fontStyle = FontStyle.Italic)
            else Text(row.text, color = ChatColors.ink3, fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
}

@Composable
private fun StateDot(state: ChatToolState) {
    when (state) {
        ChatToolState.RUNNING -> Spinner(11)
        else -> Box(Modifier.size(8.dp).background(
            when (state) {
                ChatToolState.DONE -> ChatColors.ok
                ChatToolState.FAILED -> ChatColors.red
                ChatToolState.WAITING -> ChatColors.amber
                else -> ChatColors.ink3
            }, CircleShape,
        ))
    }
}

@Composable
private fun ToolsBlock(row: ChatRow.Tools, expanded: SnapshotStateMap<String, Boolean>) {
    if (row.tools.size == 1) {
        ToolLine(row.tools[0], expanded, Modifier.padding(horizontal = 16.dp))
        return
    }
    val k = "tools:${row.key}"
    val open = expanded[k] == true
    val summary = when {
        row.tools.any { it.state == ChatToolState.RUNNING } -> ChatToolState.RUNNING
        row.tools.any { it.state == ChatToolState.WAITING } -> ChatToolState.WAITING
        row.tools.any { it.state == ChatToolState.FAILED } -> ChatToolState.FAILED
        else -> ChatToolState.DONE
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { expanded[k] = !open },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StateDot(summary)
            Text(stringResource(R.string.chat_tools_count, row.tools.size), color = ChatColors.ink3, fontSize = 14.sp)
            Chevron(open)
        }
        if (open) row.tools.forEach { ToolLine(it, expanded, Modifier.padding(start = 12.dp)) }
    }
}

private const val INPUT_PREVIEW_LINES = 6

@Composable
private fun ToolLine(tool: ChatTool, expanded: SnapshotStateMap<String, Boolean>, modifier: Modifier = Modifier) {
    val k = "tool:${tool.id}"
    val open = expanded[k] == true
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { expanded[k] = !open },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StateDot(tool.state)
            Text(toolLabel(tool), color = ChatColors.ink3, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Chevron(open)
        }
        if (open) ToolDetail(tool, expanded)
    }
}

private val mono13 = TextStyle(color = ChatColors.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp)

@Composable
private fun ExpandLink(text: String, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick), Alignment.CenterStart) {
        Text(text, color = ChatColors.clayText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun copiedToast(toolText: String) =
    if (toolTextTruncated(toolText)) R.string.chat_copied_truncated else R.string.chat_copied

@Composable
private fun ToolDetail(tool: ChatTool, expanded: SnapshotStateMap<String, Boolean>) {
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        val lines = remember(tool.input) { tool.input.trimEnd('\n').lines() }
        if (tool.input.isNotBlank()) {
            val allKey = "toolin:${tool.id}"
            val all = expanded[allKey] == true
            val shown = if (all) lines else lines.take(INPUT_PREVIEW_LINES)
            // For Bash the Gateway sends only the command as input, without the description.
            CopyWell(tool.name, tool.input.trimEnd('\n'), toast = copiedToast(tool.input)) {
                Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                    shown.forEachIndexed { i, line ->
                        Row {
                            Text("${i + 1}", style = mono13, color = ChatColors.ink3, modifier = Modifier.widthIn(min = 22.dp).padding(end = 12.dp))
                            Text(line, style = mono13, softWrap = false)
                        }
                    }
                }
                if (lines.size > INPUT_PREVIEW_LINES) Box(Modifier.padding(horizontal = 12.dp)) {
                    ExpandLink(
                        if (all) stringResource(R.string.chat_input_less) else stringResource(R.string.chat_input_more, lines.size - INPUT_PREVIEW_LINES),
                    ) { expanded[allKey] = !all }
                }
            }
        }
        val result = tool.result
        if (result != null) {
            val resultLines = remember(result) { result.trimEnd('\n').lines() }
            val first = resultLines.firstOrNull { it.isNotBlank() }.orEmpty()
            val total = maxOf(tool.resultLines, resultLines.size)
            val outKey = "toolout:${tool.id}"
            val full = expanded[outKey] == true
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.chat_result), color = ChatColors.ink3, fontSize = 14.sp)
                Text(first, color = ChatColors.ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (result.isNotBlank()) CopyIconButton(result.trimEnd('\n'), toast = copiedToast(result))
            }
            if (total > 1) {
                ExpandLink(
                    if (full) stringResource(R.string.chat_output_less) else stringResource(R.string.chat_output_full, total),
                ) { expanded[outKey] = !full }
                if (full) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ChatColors.composer).padding(12.dp)) {
                        Text(result.trimEnd('\n'), style = mono13, softWrap = false, modifier = Modifier.horizontalScroll(rememberScrollState()))
                        if (tool.resultLines > resultLines.size) {
                            Text(stringResource(R.string.chat_output_truncated), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceCard(
    state: ChatUiState,
    actions: ChatActions,
    expanded: SnapshotStateMap<String, Boolean>,
    onShowTerminal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prompt = state.prompt
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth()
            .clip(shape).background(ChatColors.waitBg).border(1.dp, ChatColors.waitLine, shape)
            .verticalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, top = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(ChatColors.amber, CircleShape))
            Text(stringResource(R.string.chat_choice_title), color = ChatColors.amber, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        if (prompt != null) {
            Text(prompt.question, color = ChatColors.waitInk, fontSize = 15.sp, lineHeight = 23.sp, modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
            if (prompt.body.isNotBlank()) {
                val bodyLines = remember(prompt.body) { prompt.body.lines() }
                val allKey = "prompt:${prompt.promptId}"
                val all = expanded[allKey] == true
                Column(Modifier.padding(top = 4.dp).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(ChatColors.bg).padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Text(
                        (if (all) bodyLines else bodyLines.take(PROMPT_BODY_LINES)).joinToString("\n"),
                        style = mono13, softWrap = false, modifier = Modifier.horizontalScroll(rememberScrollState()),
                    )
                    if (bodyLines.size > PROMPT_BODY_LINES) {
                        ExpandLink(
                            if (all) stringResource(R.string.chat_input_less) else stringResource(R.string.chat_input_more, bodyLines.size - PROMPT_BODY_LINES),
                        ) { expanded[allKey] = !all }
                    }
                }
            }
            // Keyed by promptId, so a new prompt starts folded (and locked) again.
            val readable = promptAnswerable(prompt.body, expanded["prompt:${prompt.promptId}"] == true)
            val enabled = readable && !state.answering
            if (!readable) {
                Text(stringResource(R.string.chat_choice_expand_first), color = ChatColors.waitInk, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
            prompt.options.forEachIndexed { i, opt ->
                val primary = i == 0
                Box(
                    Modifier.padding(top = 8.dp).alpha(if (enabled) 1f else 0.4f).fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (primary) ChatColors.amber else Color0)
                        .border(1.dp, if (primary) ChatColors.amber else ChatColors.waitLine, RoundedCornerShape(12.dp))
                        .clickable(enabled = enabled, role = Role.Button) { actions.answer(opt) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    Alignment.Center,
                ) {
                    Text(
                        opt.label, color = if (primary) ChatColors.onAmber else ChatColors.waitInk,
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 21.sp,
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onShowTerminal), Alignment.Center) {
            Text(
                stringResource(if (prompt != null) R.string.chat_choice_terminal else R.string.chat_choice_unreadable),
                color = ChatColors.amber, fontSize = 14.sp,
            )
        }
    }
}

private val Color0 = androidx.compose.ui.graphics.Color.Transparent
