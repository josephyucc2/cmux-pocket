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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.cmuxpocket.R
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.ChatAttachment
import app.cmuxpocket.chat.ChatUiState
import app.cmuxpocket.chat.isImagePath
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

@Composable
fun ChatComposer(state: ChatUiState, actions: ChatActions, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val disabled = state.awaitingChoice
    var menuOpen by remember { mutableStateOf(false) }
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
    val hasContent = field.text.isNotBlank() || state.attachments.isNotEmpty()

    Column(modifier) {
        if (working && field.text.isNotBlank()) {
            Text(stringResource(R.string.chat_queue_hint), color = ChatColors.muted, fontSize = 13.sp, modifier = Modifier.padding(start = 22.dp, end = 22.dp, bottom = 6.dp))
        }
        val shape = RoundedCornerShape(22.dp)
        Column(
            Modifier.padding(horizontal = 12.dp).fillMaxWidth()
                .clip(shape).background(ChatColors.card).border(1.dp, ChatColors.line, shape)
                .padding(start = 10.dp, end = 10.dp, top = 12.dp, bottom = 8.dp),
        ) {
            if (state.attachments.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.attachments.forEach { AttachmentChip(it) { actions.removeAttachment(it.id) } }
                }
            }
            BasicTextField(
                value = field,
                onValueChange = {
                    field = it
                    if (it.text != state.draft) actions.setDraft(it.text)
                },
                enabled = !disabled,
                maxLines = 8,
                textStyle = TextStyle(color = ChatColors.ink, fontSize = 15.sp, lineHeight = 23.sp),
                cursorBrush = SolidColor(ChatColors.clay),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                decorationBox = { inner ->
                    Box(Modifier.heightIn(min = 24.dp)) {
                        if (field.text.isEmpty()) {
                            Text(
                                stringResource(if (disabled) R.string.chat_hint_answer_first else R.string.chat_hint_reply),
                                color = ChatColors.muted, fontSize = 15.sp,
                            )
                        }
                        inner()
                    }
                },
            )
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    RoundButton(
                        size = 40, enabled = !disabled, description = stringResource(R.string.chat_add),
                        modifier = Modifier.border(1.dp, ChatColors.line, CircleShape)
                            .then(if (menuOpen) Modifier.background(ChatColors.bubble, CircleShape) else Modifier),
                        onClick = { menuOpen = true },
                    ) { Icon(Icons.Default.Add, null, tint = ChatColors.ink, modifier = Modifier.size(20.dp)) }
                    DropdownMenu(menuOpen, { menuOpen = false }, Modifier.width(216.dp).background(ChatColors.bubble)) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_add_photo), color = ChatColors.ink, fontSize = 15.sp) },
                            onClick = {
                                menuOpen = false
                                launchSurface = state.surfaceId
                                pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_add_camera), color = ChatColors.ink, fontSize = 15.sp) },
                            onClick = {
                                menuOpen = false
                                val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                    android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (granted) launchCamera() else {
                                    launchSurface = state.surfaceId
                                    cameraPermission.launch(Manifest.permission.CAMERA)
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_add_file), color = ChatColors.ink, fontSize = 15.sp) },
                            onClick = {
                                menuOpen = false
                                launchSurface = state.surfaceId
                                pickFiles.launch(arrayOf("*/*"))
                            },
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(ChatColors.line))
                        Text(stringResource(R.string.chat_add_note), color = ChatColors.muted, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (working) {
                    RoundButton(
                        size = 32, enabled = true, description = stringResource(R.string.chat_stop),
                        modifier = Modifier.border(1.dp, ChatColors.line, CircleShape), onClick = actions::stop,
                    ) { Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(ChatColors.ink)) }
                    Spacer(Modifier.width(2.dp))
                }
                if (hasContent) {
                    RoundButton(
                        size = 40, enabled = state.canSend, description = stringResource(R.string.chat_send),
                        modifier = Modifier.background(ChatColors.clay, CircleShape), onClick = actions::send,
                    ) { Icon(Icons.Default.ArrowUpward, null, tint = ChatColors.onClay, modifier = Modifier.size(20.dp)) }
                } else {
                    RoundButton(
                        size = 40, enabled = !disabled, description = stringResource(R.string.chat_mic),
                        modifier = Modifier.background(ChatColors.bubble, CircleShape),
                        onClick = {
                            launchSurface = state.surfaceId
                            val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
                            try { speech.launch(intent) } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, R.string.chat_no_speech, Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) { Icon(Icons.Default.Mic, null, tint = ChatColors.ink, modifier = Modifier.size(20.dp)) }
                }
            }
        }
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
        Modifier.height(48.dp).clip(RoundedCornerShape(10.dp)).background(ChatColors.bubble).padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val t = thumb
        if (isImage && t != null) {
            Image(t.asImageBitmap(), null, Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
        } else {
            val ext = att.name.substringAfterLast('.', "").take(4).uppercase().ifEmpty { "FILE" }
            Box(Modifier.height(34.dp).widthIn(min = 28.dp).clip(RoundedCornerShape(topStart = 5.dp, topEnd = 12.dp, bottomEnd = 5.dp, bottomStart = 5.dp)).background(ChatColors.card), contentAlignment = Alignment.BottomCenter) {
                Text(ext, color = ChatColors.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(start = 3.dp, end = 3.dp, bottom = 3.dp), maxLines = 1)
            }
        }
        Text(att.name, color = ChatColors.ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp))
        if (att.remotePath == null) Spinner(14)
        Box(
            Modifier.size(48.dp).clickable(role = Role.Button, onClick = onRemove)
                .semantics { contentDescription = context.getString(R.string.chat_remove_attachment, att.name) },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Default.Close, null, tint = ChatColors.muted, modifier = Modifier.size(14.dp)) }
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
