package app.cmuxpocket.chat.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.core.content.FileProvider
import app.cmuxpocket.R
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.ChatAttachment
import app.cmuxpocket.chat.ChatUiState
import app.cmuxpocket.chat.ComposerButtons
import app.cmuxpocket.chat.SlashCommand
import app.cmuxpocket.chat.composerButtons
import app.cmuxpocket.chat.composerExpanded
import app.cmuxpocket.chat.isImagePath
import app.cmuxpocket.chat.modelLabel
import app.cmuxpocket.ui.SurfaceAgentStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private fun displayName(context: Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "file"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatComposer(state: ChatUiState, actions: ChatActions, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val disabled = state.awaitingChoice
    var sheetOpen by remember { mutableStateOf(false) }
    var modelOpen by remember { mutableStateOf(false) }
    // The surface that was showing when an external screen was opened; a result for another surface is dropped.
    var launchSurface by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }

    // The text field keeps its own value: round-tripping a flow would break IME composition.
    var field by remember(state.surfaceId) { mutableStateOf(TextFieldValue(state.draft)) }
    LaunchedEffect(state.draft) {
        // Read the latest draft: the composed one can lag behind fast typing and would undo it.
        val draft = actions.state.value.draft
        if (field.text != draft) field = TextFieldValue(draft, selection = androidx.compose.ui.text.TextRange(draft.length))
    }

    fun sameSurface(): Boolean {
        val ok = launchSurface != null && launchSurface == state.surfaceId
        if (!ok) Toast.makeText(context, R.string.chat_surface_changed, Toast.LENGTH_SHORT).show()
        return ok
    }
    fun attachAll(uris: List<Uri>) {
        if (uris.isEmpty() || !sameSurface()) return
        uris.forEach { actions.attach(displayName(context, it), it) }
    }

    val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { attachAll(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attachAll(it) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.takeIf { ok }?.let { attachAll(listOf(it)) }
    }
    fun launchCamera() {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        cameraUri = uri
        launchSurface = state.surfaceId
        try { takePicture.launch(uri) } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.chat_no_camera, Toast.LENGTH_SHORT).show()
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera() else Toast.makeText(context, R.string.chat_camera_denied, Toast.LENGTH_SHORT).show()
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (text.isNullOrBlank() || !sameSurface()) return@rememberLauncherForActivityResult
        actions.setDraft(state.draft + text)
    }

    val working = state.status == SurfaceAgentStatus.WORKING
    val buttons = composerButtons(working, field.text, state.attachments.size)
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    // Hiding the keyboard leaves Compose focus behind; the card folds back to the pill with the keyboard.
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible) focusManager.clearFocus()
        imeWasVisible = imeVisible
    }
    val expansion = animateFloatAsState(
        if (composerExpanded(focused, field.text, state.attachments.size)) 1f else 0f, tween(180), label = "composer",
    )

    if (modelOpen) ChatModelSheet(state, actions) { modelOpen = false }
    if (sheetOpen) ChatAddSheet(
        state, actions,
        onCamera = {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) launchCamera() else {
                launchSurface = state.surfaceId
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        },
        onPhotos = {
            launchSurface = state.surfaceId
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        onFiles = { launchSurface = state.surfaceId; pickFiles.launch(arrayOf("*/*")) },
        onDismiss = { sheetOpen = false },
    )

    Column(modifier) {
        if (state.slashBusy) {
            Text(stringResource(R.string.chat_slash_busy), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(start = 30.dp, end = 30.dp, bottom = 6.dp))
        }
        if (working && field.text.isNotBlank()) {
            Text(stringResource(R.string.chat_queue_hint), color = ChatColors.ink3, fontSize = 13.sp, modifier = Modifier.padding(start = 30.dp, end = 30.dp, bottom = 6.dp))
        }
        val shape = RoundedCornerShape(26.dp)
        ComposerLayout(
            expansion,
            Modifier.padding(horizontal = 16.dp).fillMaxWidth()
                .clip(shape).background(ChatColors.composer.copy(alpha = 0.96f)).border(1.dp, ChatColors.composerLine, shape)
                // The whole box is the touch target of the one-line text field.
                .clickable(remember { MutableInteractionSource() }, indication = null, enabled = !disabled) { focus.requestFocus() },
            attachments = {
                if (state.attachments.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.attachments.forEach { AttachmentChip(it) { actions.removeAttachment(it.id) } }
                    }
                }
            },
            text = {
                BasicTextField(
                    value = field,
                    onValueChange = {
                        field = it
                        if (it.text != state.draft) actions.setDraft(it.text)
                    },
                    enabled = !disabled,
                    maxLines = 8,
                    textStyle = TextStyle(color = ChatColors.ink, fontSize = 17.sp, lineHeight = 24.sp),
                    cursorBrush = SolidColor(ChatColors.ink),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { focused = it.isFocused },
                    decorationBox = { inner ->
                        Box(Modifier.heightIn(min = 24.dp), Alignment.CenterStart) {
                            if (field.text.isEmpty()) {
                                Text(
                                    stringResource(if (disabled) R.string.chat_hint_answer_first else R.string.chat_hint_reply),
                                    color = ChatColors.ink3, fontSize = 17.sp, lineHeight = 24.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
            },
            add = {
                RoundButton(
                    size = 36, enabled = !disabled, description = stringResource(R.string.chat_add),
                    modifier = Modifier.background(ChatColors.chip, CircleShape), onClick = { sheetOpen = true },
                ) { Icon(ChatIcons.Plus, null, tint = ChatColors.onChip, modifier = Modifier.size(18.dp)) }
            },
            model = {
                Row(
                    Modifier.height(36.dp).clip(CircleShape).background(ChatColors.chip).clickable(role = Role.Button) { modelOpen = true }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(state.model?.let(::modelLabel) ?: stringResource(R.string.chat_model_placeholder), color = ChatColors.ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    state.effort?.let { Text(it.replaceFirstChar(Char::uppercase), color = ChatColors.ink2, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)) }
                }
            },
            trailing = {
                Row {
                    if (buttons == ComposerButtons.STOP_AND_SEND) RoundButton(
                        size = 36, enabled = true, description = stringResource(R.string.chat_stop),
                        modifier = Modifier.border(1.dp, ChatColors.composerLine, CircleShape), onClick = actions::stop,
                    ) { StopSquare() }
                    RoundButton(
                        size = 36, enabled = !disabled, description = stringResource(R.string.chat_mic),
                        modifier = Modifier.background(ChatColors.chip, CircleShape),
                        onClick = {
                            launchSurface = state.surfaceId
                            val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
                            try { speech.launch(intent) } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, R.string.chat_no_speech, Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) { Icon(ChatIcons.Mic, null, tint = ChatColors.ink2, modifier = Modifier.size(20.dp)) }
                    if (buttons == ComposerButtons.STOP) RoundButton(
                        size = 36, enabled = true, description = stringResource(R.string.chat_stop),
                        modifier = Modifier.background(ChatColors.clay, CircleShape), onClick = actions::stop,
                    ) { StopSquare() } else RoundButton(
                        size = 36, enabled = state.canSend, description = stringResource(R.string.chat_send),
                        modifier = Modifier.background(ChatColors.clay, CircleShape), onClick = actions::send,
                    ) { Icon(ChatIcons.Up, null, tint = ChatColors.onClay, modifier = Modifier.size(18.dp)) }
                }
            },
        )
        // The Claude app keeps 8dp above the navigation bar, 16dp above the keyboard.
        Spacer(Modifier.layout { _, _ -> layout(0, lerp(8.dp, 16.dp, expansion.value).roundToPx()) {} })
    }
}

private val SLASH_ROW = 50.dp

/** Commands matching the draft, as wide as the composer and right above it (Claude app style); a tap fills one in. */
@Composable
internal fun SlashMenu(matches: List<SlashCommand>, modifier: Modifier, onPick: (SlashCommand) -> Unit) {
    if (matches.isEmpty()) return
    val shape = RoundedCornerShape(16.dp)
    Column(modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().clip(shape).background(ChatColors.composer).border(1.dp, ChatColors.composerLine, shape)
                .heightIn(max = SLASH_ROW * 6 + 8.dp).verticalScroll(remember(matches) { ScrollState(0) }).padding(4.dp),
        ) {
            matches.forEachIndexed { i, cmd ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = SLASH_ROW).clip(RoundedCornerShape(12.dp))
                        .background(if (i == 0) ChatColors.sheetRowSelected else Color.Transparent)
                        .clickable(role = Role.Button) { onPick(cmd) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("/${cmd.name}", color = ChatColors.ink, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(cmd.description, color = ChatColors.ink3, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // Opaque gap: no message shows between the menu and the composer.
        Spacer(Modifier.fillMaxWidth().height(6.dp).background(ChatColors.bg))
    }
}

@Composable
private fun StopSquare() = Box(Modifier.size(11.dp).clip(RoundedCornerShape(2.dp)).background(ChatColors.ink))

/**
 * Pill (＋, text, trailing in one 52dp row) at [expansion] 0, card (attachments, text, button row) at 1.
 * One layout for both, so the text field keeps its focus and keyboard while it moves.
 */
@Composable
private fun ComposerLayout(
    expansion: State<Float>,
    modifier: Modifier,
    attachments: @Composable () -> Unit,
    text: @Composable () -> Unit,
    add: @Composable () -> Unit,
    model: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) = Layout(
    content = { Box { attachments() }; Box { text() }; Box { add() }; Box { model() }; Box { trailing() } },
    modifier = modifier,
) { items, constraints ->
    val p = expansion.value
    val width = constraints.maxWidth
    val edge = 2.dp.roundToPx()
    val side = 14.dp.roundToPx()
    val gap = 8.dp.roundToPx()
    val loose = Constraints(maxWidth = width)
    val att = items[0].measure(loose)
    val plus = items[2].measure(loose)
    val end = items[4].measure(loose)
    val textX = lerp(edge + plus.width + gap, side, p)
    val textEnd = lerp(width - edge - end.width, width - side, p)
    val field = items[1].measure(Constraints.fixedWidth((textEnd - textX).coerceAtLeast(0)))
    val pillX = edge + plus.width + 2.dp.roundToPx()
    val pill = items[3].measure(Constraints(maxWidth = (width - edge - end.width - pillX).coerceAtLeast(0)))
    val row = plus.height + 2 * edge
    val textY = lerp((row - field.height) / 2, att.height + 16.dp.roundToPx(), p)
    val height = lerp(row, att.height + 16.dp.roundToPx() + field.height + gap + row, p)
    layout(width, height) {
        val rowY = height - edge - plus.height
        if (att.height > 0) att.placeWithLayer(0, 0) { alpha = p }
        plus.place(edge, rowY)
        if (p > 0f) pill.placeWithLayer(pillX, rowY + (plus.height - pill.height) / 2) { alpha = p }
        end.place(width - edge - end.width, rowY)
        field.place(textX, textY)
    }
}

/** Visual circle of [size] dp with a 48dp touch target. */
@Composable
private fun RoundButton(
    size: Int,
    enabled: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier.size(48.dp).alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(size.dp).then(modifier), contentAlignment = Alignment.Center) { content() } }
}

@Composable
private fun AttachmentChip(att: ChatAttachment, onRemove: () -> Unit) {
    val context = LocalContext.current
    val isImage = isImagePath(att.name)
    val thumb by produceState<Bitmap?>(null, att.uri) {
        if (isImage) value = withContext(Dispatchers.IO) { smallBitmap(context, att.uri) }
    }
    Row(
        Modifier.height(48.dp).clip(RoundedCornerShape(10.dp)).background(ChatColors.chip).padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val t = thumb
        if (isImage && t != null) {
            Image(t.asImageBitmap(), null, Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
        } else {
            val ext = att.name.substringAfterLast('.', "").take(4).uppercase().ifEmpty { "FILE" }
            Box(Modifier.height(34.dp).widthIn(min = 28.dp).clip(RoundedCornerShape(topStart = 5.dp, topEnd = 12.dp, bottomEnd = 5.dp, bottomStart = 5.dp)).background(ChatColors.composer), contentAlignment = Alignment.BottomCenter) {
                Text(ext, color = ChatColors.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(start = 3.dp, end = 3.dp, bottom = 3.dp), maxLines = 1)
            }
        }
        Text(att.name, color = ChatColors.ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp))
        if (att.remotePath == null) Spinner(14)
        Box(
            Modifier.size(48.dp).clickable(role = Role.Button, onClick = onRemove)
                .semantics { contentDescription = context.getString(R.string.chat_remove_attachment, att.name) },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Default.Close, null, tint = ChatColors.ink2, modifier = Modifier.size(14.dp)) }
    }
}

private fun smallBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var s = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (s * 2) >= 96) s *= 2
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s })
    }
}.getOrNull()
