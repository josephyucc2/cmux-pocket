package app.cmuxpocket.chat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass.Main as MainPass
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import app.cmuxpocket.ui.QuickSwitchItem
import app.cmuxpocket.ui.QuickSwitchMenu
import kotlin.math.abs
import androidx.compose.material3.HorizontalDivider
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.ChatDiff
import app.cmuxpocket.chat.ChatRow
import app.cmuxpocket.chat.ChatTool
import app.cmuxpocket.chat.ChatToolState
import app.cmuxpocket.chat.ChatUiState
import app.cmuxpocket.chat.MediaStoreSink
import app.cmuxpocket.chat.PROMPT_BODY_LINES
import app.cmuxpocket.chat.finishedReplyKeys
import app.cmuxpocket.chat.isImagePath
import app.cmuxpocket.chat.promptAnswerable
import app.cmuxpocket.chat.replyFooterKeys
import app.cmuxpocket.chat.slashMatches
import app.cmuxpocket.chat.toolLabel
import app.cmuxpocket.chat.toolTextTruncated
import app.cmuxpocket.ui.SurfaceAgentStatus
import app.cmuxpocket.usage.localTime
import java.time.ZoneId
import kotlinx.coroutines.launch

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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatTopBar(
    title: String,
    status: SurfaceAgentStatus,
    connected: Boolean,
    onOpenDrawer: () -> Unit,
    onShowTerminal: () -> Unit,
    onOpenUsage: (() -> Unit)?,
    needsMeBadge: String?,
    onOpenMcp: () -> Unit,
    quickSwitch: (() -> QuickSwitchMenu)? = null,
    onQuickSwitch: (QuickSwitchItem) -> Unit = {},
    // Swipe's TalkBack actions: they need a focusable node, and the menu button is the tab navigation.
    menuSemantics: Modifier = Modifier,
) {
    val (label, color) = when {
        !connected -> R.string.chat_status_disconnected to ChatColors.ink2
        status == SurfaceAgentStatus.WORKING -> R.string.chat_status_working to ChatColors.clayText
        status == SurfaceAgentStatus.NEEDS_INPUT -> R.string.chat_status_needs_input to ChatColors.amber
        status == SurfaceAgentStatus.IDLE -> R.string.chat_status_idle to ChatColors.ink2
        status == SurfaceAgentStatus.DEAD -> R.string.chat_status_dead to ChatColors.ink2
        else -> R.string.chat_status_unknown to ChatColors.ink2
    }
    var menu by remember { mutableStateOf(false) }
    // Computed once at long press, so the list does not shift while it is open.
    var quick by remember { mutableStateOf<QuickSwitchMenu?>(null) }
    val haptic = LocalHapticFeedback.current
    val longPressLabel = stringResource(R.string.chat_quick_switch)
    Row(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        val menuButton = if (quickSwitch == null) Modifier.size(48.dp).clickable(role = Role.Button, onClick = onOpenDrawer)
        else Modifier.size(48.dp).combinedClickable(
            role = Role.Button, onClick = onOpenDrawer, onLongClickLabel = longPressLabel,
            onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); quick = quickSwitch() },
        )
        Box(menuButton.then(menuSemantics), Alignment.Center) {
            Icon(ChatIcons.Menu, stringResource(R.string.chat_open_sessions), tint = ChatColors.ink2, modifier = Modifier.size(22.dp))
            if (needsMeBadge != null) Box(
                Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 4.dp).defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                    .background(ChatColors.clay, androidx.compose.foundation.shape.CircleShape).padding(horizontal = 4.dp),
                Alignment.Center,
            ) { Text(needsMeBadge, color = ChatColors.onClay, fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.Bold) }
            quick?.let { q ->
                DropdownMenu(true, { quick = null }, Modifier.background(ChatColors.chip).widthIn(max = 300.dp)) {
                    QuickSection(R.string.chat_quick_pending, q.pending) { quick = null; onQuickSwitch(it) }
                    QuickSection(R.string.chat_quick_recent, q.recent) { quick = null; onQuickSwitch(it) }
                    if (q.pending.isNotEmpty() || q.recent.isNotEmpty()) HorizontalDivider(color = ChatColors.composerLine)
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_quick_all), color = ChatColors.ink, fontSize = 15.sp) },
                        onClick = { quick = null; onOpenDrawer() },
                    )
                }
            }
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                title, color = ChatColors.ink, fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(stringResource(label), color = color, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1)
        }
        // Always takes its space, so the title does not shift when Claude starts or stops.
        Box(Modifier.width(44.dp), Alignment.Center) {
            if (connected && status == SurfaceAgentStatus.WORKING) {
                CircularProgressIndicator(Modifier.size(18.dp), color = ChatColors.blue, trackColor = ChatColors.composerLine, strokeWidth = 2.dp)
            }
        }
        Box {
            Box(Modifier.size(48.dp).clickable(role = Role.Button) { menu = true }, Alignment.Center) {
                Icon(ChatIcons.More, stringResource(R.string.chat_more), tint = ChatColors.ink2, modifier = Modifier.size(22.dp))
            }
            DropdownMenu(menu, { menu = false }, Modifier.background(ChatColors.chip)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_open_terminal), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; onShowTerminal() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_mcp_open), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; onOpenMcp() },
                )
                if (onOpenUsage != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.usage_open), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; onOpenUsage() },
                )
            }
        }
    }
}

@Composable
private fun QuickSection(heading: Int, items: List<QuickSwitchItem>, onPick: (QuickSwitchItem) -> Unit) {
    if (items.isEmpty()) return
    Text(stringResource(heading), color = ChatColors.ink3, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
    items.forEach { item ->
        DropdownMenuItem(
            text = {
                Column {
                    Text(item.title, color = ChatColors.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    item.detail?.let { Text(it, color = ChatColors.ink2, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            },
            onClick = { onPick(item) },
        )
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
    needsMeBadge: String? = null,
    swipePrevTitle: String? = null,
    swipeNextTitle: String? = null,
    onSwipeTab: (step: Int) -> Unit = {},
    quickSwitch: (() -> QuickSwitchMenu)? = null,
    onQuickSwitch: (QuickSwitchItem) -> Unit = {},
    scrollToBottomKey: Int = 0,
) {
    val state by actions.state.collectAsState()
    val context = LocalContext.current
    var mcpOpen by remember { mutableStateOf(false) }
    var preview by remember(state.surfaceId) { mutableStateOf<ChatPreview?>(null) }
    val expanded = remember(state.surfaceId) { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(state.error) {
        state.error?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
            actions.consumeError()
        }
    }

    val listState = key(state.surfaceId) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    var composerPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(listState, scrollToBottomKey) { if (scrollToBottomKey != 0) listState.scrollToItem(0) }

    val fileHooks = remember(actions, state.surfaceId) {
        fun toast(message: Int) = android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
        ChatFileHooks(
            download = { path ->
                // Android 8 and 9 have no MediaStore.Downloads: without a sink the download asks the activity for the
                // "save as" picker, once it knows the file can be read and what it is called.
                val sink = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) null
                else MediaStoreSink(context.applicationContext.contentResolver)
                if (!actions.download(path, sink)) toast(R.string.chat_download_busy)
            },
            preview = { path ->
                if (isImagePath(path)) preview = ChatPreview.Image(path)
                else scope.launch {
                    val text = actions.readFile(path)?.toString(Charsets.UTF_8)
                    if (text != null) preview = ChatPreview.Markdown(path, text) else toast(R.string.chat_download_missing)
                }
            },
        )
    }

    // Horizontal swipe on the message list switches tab; dragX is the finger-following offset in px.
    var dragX by remember { mutableFloatStateOf(0f) }
    var pastThreshold by remember { mutableStateOf(false) }
    var settle by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val haptic = LocalHapticFeedback.current
    val swipeTab by rememberUpdatedState(onSwipeTab)
    val swipeEnabled = swipePrevTitle != null || swipeNextTitle != null
    // Swiping can become impossible mid-drag: drop the offset and the capsule instead of leaving them on screen.
    LaunchedEffect(swipeEnabled) {
        if (!swipeEnabled) {
            settle?.cancel()
            dragX = 0f
            pastThreshold = false
        }
    }
    val swipeA11y = if (swipeEnabled) {
        val prev = swipePrevTitle?.let { stringResource(R.string.chat_swipe_prev, it) }
        val next = swipeNextTitle?.let { stringResource(R.string.chat_swipe_next, it) }
        Modifier.semantics {
            customActions = listOfNotNull(
                prev?.let { CustomAccessibilityAction(it) { swipeTab(-1); true } },
                next?.let { CustomAccessibilityAction(it) { swipeTab(1); true } },
            )
        }
    } else Modifier
    // The gesture reads the tab titles live, so a re-render cannot restart it, and composerPx is already a state read.
    val prevTitle by rememberUpdatedState(swipePrevTitle)
    val nextTitle by rememberUpdatedState(swipeNextTitle)
    // No keys: the composer animates its height every frame while dragging, and a key change would cancel the gesture mid-drag.
    val swipeInput = if (!swipeEnabled) Modifier else Modifier.pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        val fastPx = 1000.dp.toPx()
        val minFlingPx = 48.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = MainPass)
            if (down.position.y > size.height - composerPx) return@awaitEachGesture
            settle?.cancel()
            val tracker = VelocityTracker().also { it.addPosition(down.uptimeMillis, down.position) }
            var dx = 0f
            var dy = 0f
            var locked = false
            // Anything but a normal finger-up (a second finger, another handler took the stream, cancellation) snaps back.
            var aborted = false
            var dragHandled = false
            try {
                while (true) {
                    val ev = awaitPointerEvent(MainPass)
                    val c = ev.changes.firstOrNull { it.id == down.id }
                    if (c == null) { aborted = true; break }
                    if (ev.changes.size > 1 || (!locked && c.isConsumed)) { aborted = true; break }
                    // 系統取消觸控會合成一個已 consume、時間不前進的放手：當中斷、彈回
                    if (!c.pressed) { if (c.isConsumed || c.uptimeMillis == c.previousUptimeMillis) aborted = true; break }
                    val d = c.positionChange()
                    dx += d.x; dy += d.y
                    tracker.addPosition(c.uptimeMillis, c.position)
                    if (!locked) {
                        if (abs(dy) > slop && abs(dy) >= abs(dx)) { aborted = true; break }
                        if (abs(dx) > slop && abs(dx) > 2 * abs(dy)) locked = true else continue
                    }
                    if (c.isConsumed) { aborted = true; break }
                    c.consume()
                    val hasTarget = if (dx < 0) nextTitle != null else prevTitle != null
                    dragX = if (hasTarget) dx else dx * 0.15f
                    val passed = hasTarget && abs(dragX) > size.width * 0.3f
                    if (passed != pastThreshold) {
                        pastThreshold = passed
                        if (passed) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
                pastThreshold = false
                if (dragX != 0f) {
                    val vx = tracker.calculateVelocity().x
                    val step = if (dragX < 0) 1 else -1
                    val hasTarget = if (step > 0) nextTitle != null else prevTitle != null
                    val fling = abs(vx) > fastPx && abs(dragX) > minFlingPx && (vx < 0) == (dragX < 0)
                    if (!aborted && hasTarget && (abs(dragX) > size.width * 0.3f || fling)) {
                        dragX = 0f
                        dragHandled = true
                        swipeTab(step)
                    } else {
                        val from = dragX
                        dragHandled = true
                        settle = scope.launch { animate(from, 0f, animationSpec = tween(180)) { v, _ -> dragX = v } }
                    }
                }
            } finally {
                // Cancelled mid-drag: leave nothing offset, and never switch on an interrupted gesture.
                if (!dragHandled) {
                    pastThreshold = false
                    dragX = 0f
                }
            }
        }
    }

    BoxWithConstraints(modifier.fillMaxSize().background(ChatColors.bg)) {
        val maxCardHeight = maxHeight * 0.6f
        Column(Modifier.fillMaxSize()) {
            ChatTopBar(title, state.status, connected, onOpenDrawer, onShowTerminal, onOpenUsage, needsMeBadge, { mcpOpen = true }, quickSwitch, onQuickSwitch, swipeA11y)
            // A new dialog starts at the top of its card, not where the previous one was scrolled to.
            if (state.awaitingChoice) key(state.promptKey) { ChoiceCard(state, actions, expanded, onShowTerminal, Modifier.heightIn(max = maxCardHeight)) }
            Box(Modifier.weight(1f).fillMaxWidth().then(swipeInput)) {
                Box(Modifier.fillMaxSize().graphicsLayer { translationX = dragX }) {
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
                        else -> {
                            CompositionLocalProvider(LocalChatFileHooks provides fileHooks) {
                                MessageList(state, actions, expanded, listState, { composerPx }) { preview = it }
                            }
                            Box(Modifier.fillMaxWidth().height(12.dp).background(Brush.verticalGradient(listOf(ChatColors.bg, Color0))))
                        }
                    }
                }
                // Drawn after the list so messages never cover it.
                val hintTitle = if (dragX > 0) swipePrevTitle else if (dragX < 0) swipeNextTitle else null
                if (hintTitle != null) Text(
                    if (dragX > 0) "‹ $hintTitle" else "$hintTitle ›",
                    Modifier.align(if (dragX > 0) Alignment.CenterStart else Alignment.CenterEnd).padding(horizontal = 12.dp).widthIn(max = 160.dp)
                        .background(if (pastThreshold) ChatColors.clay else ChatColors.chip, RoundedCornerShape(16.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    color = if (pastThreshold) ChatColors.onClay else ChatColors.ink2, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // Messages scroll under the composer and fade out towards the bottom edge.
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .height(with(LocalDensity.current) { composerPx.toDp() } + 28.dp)
                .background(Brush.verticalGradient(listOf(Color0, ChatColors.bg.copy(alpha = 0.8f)))),
        )
        val away by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
        AnimatedVisibility(
            away && state.rows.isNotEmpty(), Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -composerPx - 13.dp.roundToPx()) },
            enter = fadeIn(tween(150)), exit = fadeOut(tween(150)),
        ) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { scope.launch { listState.animateScrollToItem(0) } }
                    .padding(4.dp).background(ChatColors.composer, CircleShape).border(1.dp, ChatColors.composerLine, CircleShape),
                Alignment.Center,
            ) { Icon(ChatIcons.Down, stringResource(R.string.chat_to_bottom), tint = ChatColors.ink, modifier = Modifier.size(16.dp)) }
        }
        // Drawn over the messages, not inside the composer: typing must not resize the composer and move the list.
        if (!state.awaitingChoice) SlashMenu(
            remember(state.draft, state.slashCommands) { slashMatches(state.draft, state.slashCommands) },
            Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -composerPx) },
        ) { actions.setDraft("/${it.name} ") }
        if (mcpOpen) ChatMcpSheet(state, actions) { mcpOpen = false }
        // The download row counts as composer height, so the list, the "/" menu and the scroll button stay above it.
        Column(Modifier.align(Alignment.BottomCenter).onSizeChanged { composerPx = it.height }.navigationBarsPadding()) {
            if (preview == null) DownloadBar(actions)
            ChatComposer(state, actions)
        }
        preview?.let {
            CompositionLocalProvider(LocalChatFileHooks provides fileHooks) { ChatPreviewOverlay(it, actions) { preview = null } }
            // The overlay covers the composer: a download started from it reports on top.
            DownloadBar(actions, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }
}

@Composable
private fun MessageList(
    state: ChatUiState,
    actions: ChatActions,
    expanded: SnapshotStateMap<String, Boolean>,
    listState: LazyListState,
    composerPx: () -> Int,
    onPreview: (ChatPreview) -> Unit,
) {
    // The list reaches behind the composer and the keyboard; both only count as bottom padding. At the bottom the
    // messages follow that padding, scrolled up they stay where they are (as in the Claude app).
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val covered = { composerPx() + ime.getBottom(density) }
    var bottomPx by remember { mutableIntStateOf(covered()) }
    LaunchedEffect(listState) {
        snapshotFlow(covered).collect {
            val grown = it - bottomPx
            bottomPx = it
            if (listState.firstVisibleItemIndex > 0) listState.dispatchRawDelta(grown.toFloat())
        }
    }
    val padding = remember(density) {
        object : PaddingValues {
            override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateRightPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateTopPadding() = 8.dp
            override fun calculateBottomPadding() = with(density) { bottomPx.toDp() }
        }
    }
    val reversed = remember(state.rows) { state.rows.asReversed() }
    val finished = remember(state.rows, state.status) { finishedReplyKeys(state.rows, state.status) }
    val footers = remember(state.rows) { replyFooterKeys(state.rows) }
    val last = state.rows.lastOrNull()?.key
    val behindKeyboard = Modifier.layout { measurable, constraints ->
        val list = measurable.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight + ime.getBottom(density)))
        layout(constraints.maxWidth, constraints.maxHeight) { list.place(0, 0) }
    }
    LazyColumn(behindKeyboard, state = listState, reverseLayout = true, contentPadding = padding) {
        // The list holds on to its first visible key. While that is this fixed item, new messages are laid out
        // above it, so the bottom is followed in the same frame and no scroll call can interrupt the user's drag.
        item(key = "bottom") { Spacer(Modifier.height(8.dp)) }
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
                    if (row.key in footers) Box(Modifier.height(48.dp)) { if (row.key in finished) CopyIconButton(row.markdown) }
                }
                is ChatRow.Thinking -> ThinkingLine(row, expanded)
                is ChatRow.Narration -> NarrationText(row)
                is ChatRow.Summary -> SummaryCard(row, expanded)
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

/** Claude Code's progress summary, as the terminal shows it: quieter than a reply, with a faint tag at the end. */
@Composable
private fun NarrationText(row: ChatRow.Narration) {
    val context = LocalContext.current
    val tag = stringResource(R.string.chat_narration_tag)
    val tone = remember(tag) { MdTone(ChatColors.ink2, AnnotatedString(" $tag", SpanStyle(color = ChatColors.ink3, fontSize = 12.sp))) }
    // Long press copies the summary without the tag.
    CompositionLocalProvider(LocalMdTone provides tone, LocalMdLongPress provides { copyText(context, row.markdown) }) {
        MarkdownText(row.markdown, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
    }
}

/** A compaction summary: one centred line that opens to the whole summary; long press copies all of it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SummaryCard(row: ChatRow.Summary, expanded: SnapshotStateMap<String, Boolean>) {
    val k = "summary:${row.key}"
    val open = expanded[k] == true
    val context = LocalContext.current
    val copy = remember(row.markdown) { { copyText(context, row.markdown) } }
    val time = remember(row.timestamp) { localTime(row.timestamp, ZoneId.systemDefault()) }
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), Alignment.Center) {
        Column(
            (if (open) Modifier.fillMaxWidth() else Modifier)
                .clip(shape).background(ChatColors.composer).border(1.dp, ChatColors.composerLine, shape),
        ) {
            Row(
                Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp)
                    .combinedClickable(
                        role = Role.Button, onLongClickLabel = stringResource(R.string.chat_copy_all),
                        onClick = { expanded[k] = !open }, onLongClick = copy,
                    )
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(stringResource(R.string.chat_compact_summary), color = ChatColors.ink2, fontSize = 14.sp, maxLines = 1)
                time?.let { Text(it, color = ChatColors.ink3, fontSize = 13.sp, maxLines = 1) }
                Chevron(open)
            }
            if (open) CompositionLocalProvider(LocalMdLongPress provides copy) {
                MarkdownText(row.markdown, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp))
            }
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
            tool.diff?.let {
                Text("+${it.add}", color = ChatColors.diffAddInk, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                Text("−${it.del}", color = ChatColors.diffDelInk, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            }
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
private fun DiffWell(label: String, diff: ChatDiff) {
    val copy = remember(diff) { diff.lines.joinToString("\n") { if (it == "@") "⋯" else it } }
    CopyWell(label, copy, toast = if (diff.more > 0) R.string.chat_copied_truncated else R.string.chat_copied) {
        if (diff.lines.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            // Rows as wide as the longest line (at least the well), so the tints stay bands while scrolling sideways.
            Column(Modifier.horizontalScroll(rememberScrollState()).widthIn(min = maxWidth).width(IntrinsicSize.Max)) {
                diff.lines.forEach { line ->
                    val tag = line.firstOrNull()
                    val (bg, mark, ink) = when (tag) {
                        '-' -> Triple(ChatColors.diffDelBg, "−", ChatColors.diffDelInk)
                        '+' -> Triple(ChatColors.diffAddBg, "+", ChatColors.diffAddInk)
                        else -> Triple(Color.Transparent, "", ChatColors.ink3)
                    }
                    Row(Modifier.fillMaxWidth().background(bg).padding(horizontal = 12.dp)) {
                        Text(mark, style = mono13, color = ink, modifier = Modifier.width(18.dp))
                        if (tag == '@') Text("⋯", style = mono13, color = ChatColors.ink3)
                        else Text(line.drop(1), style = mono13, softWrap = false)
                    }
                }
            }
        }
        if (diff.more > 0) Text(
            stringResource(R.string.chat_diff_truncated, diff.more), color = ChatColors.ink3, fontSize = 13.sp,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        )
    }
}

@Composable
private fun ToolDetail(tool: ChatTool, expanded: SnapshotStateMap<String, Boolean>) {
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        val lines = remember(tool.input) { tool.input.trimEnd('\n').lines() }
        val diff = tool.diff
        if (diff != null) DiffWell(tool.input.ifBlank { tool.name }, diff)
        else if (tool.input.isNotBlank()) {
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
                val allKey = "prompt:${state.promptKey}"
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
            val readable = promptAnswerable(prompt.body, expanded["prompt:${state.promptKey}"] == true)
            val enabled = readable && !state.answering
            if (state.promptChanged) {
                Text(
                    stringResource(R.string.chat_choice_changed), color = ChatColors.amber, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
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
