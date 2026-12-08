package app.cmuxpocket.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.CHAT_IMAGE_PREFIX
import app.cmuxpocket.chat.ChatActions
import app.cmuxpocket.chat.isImagePath
import app.cmuxpocket.chat.isMarkdownPath
import app.cmuxpocket.chat.markdownPreview
import app.cmuxpocket.chat.middleEllipsis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A file shown full screen above the conversation. */
sealed interface ChatPreview {
    val path: String
    data class Image(override val path: String) : ChatPreview
    data class Markdown(override val path: String, val text: String) : ChatPreview
}

private object Pending
/** Cached for a file that failed to load: it is retried without showing the placeholder again. */
private object Missing

/** Thumbnails and markdown text, keyed by surface + row + path so a later message refetches the file. */
private val fileCache = object : LruCache<String, Any>(cacheBytes()) {
    override fun sizeOf(key: String, value: Any): Int = when (value) {
        is Bitmap -> value.byteCount
        is String -> value.length * 2
        else -> 1
    }
}
/** 1/16 of the max heap, at least 8 MB. */
internal fun cacheBytes(maxMemory: Long = Runtime.getRuntime().maxMemory()): Int =
    (maxMemory / 16).coerceIn(8L shl 20, Int.MAX_VALUE.toLong()).toInt()

/** Width the list previews ask the gateway for. */
internal const val THUMB_PX = 512

internal fun thumbKey(surfaceId: String?, rowKey: String, path: String) = "$surfaceId|$rowKey|$path|t$THUMB_PX"

private val downloads = Semaphore(2)
// Markdown is small; queued behind 10 MB image reads it sat on a spinner for minutes.
private val docDownloads = Semaphore(2)
private const val LOAD_TIMEOUT_MS = 60_000L

/** Pending, null (missing / failed; retried the next time it is shown) or the loaded value. */
@Composable
private fun rememberLoaded(key: String, permits: Semaphore = downloads, load: suspend () -> Any?): Any? {
    val cached = remember(key) { fileCache.get(key) ?: Pending }
    val state = produceState(cached.takeIf { it !== Missing }, key) {
        if (cached === Pending || cached === Missing) {
            val r = permits.withPermit { withTimeoutOrNull(LOAD_TIMEOUT_MS) { withContext(Dispatchers.Default) { load() } } }
            fileCache.put(key, r ?: Missing)
            value = r
        }
    }
    return state.value
}

private fun decode(bytes: ByteArray?, okSample: (w: Int, h: Int, s: Int) -> Boolean): Bitmap? {
    bytes ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val (w, h) = bounds.outWidth to bounds.outHeight
    if (w <= 0 || h <= 0) return null
    var s = 1
    while (!okSample(w, h, s)) s *= 2
    return BitmapFactory.Options().let {
        it.inSampleSize = s
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it)
    }
}

// Stop halving once another step would drop the longest side under ~400px.
private fun decodeThumb(bytes: ByteArray?) = decode(bytes) { w, h, s -> maxOf(w, h) / (s * 2) < 400 }

// Longest side <= 4096 and <= ~16 MP so one photo cannot exhaust the heap.
private fun decodeFull(bytes: ByteArray?) = decode(bytes) { w, h, s ->
    maxOf(w, h) / s <= 4096 && w.toLong() * h / (s.toLong() * s) <= 16_000_000L
}

private fun fileName(path: String) =
    if (path.startsWith(CHAT_IMAGE_PREFIX)) path.substringAfter('|').substringAfterLast('/').ifEmpty { "圖片" } else path.substringAfterLast('/')

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatFileStrip(
    files: List<String>,
    surfaceId: String?,
    rowKey: String,
    actions: ChatActions,
    onOpen: (ChatPreview) -> Unit,
) {
    val images = files.filter(::isImagePath).distinct()
    val docs = files.filter { isMarkdownPath(it) && !isImagePath(it) }.distinct()
    val context = LocalContext.current
    if (images.isNotEmpty()) {
        // Start padding only: thumbnails slide to the screen edge on the right.
        LazyRow(contentPadding = PaddingValues(start = 16.dp), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
            itemsIndexed(images, key = { _, p -> p }) { _, path ->
                val r = rememberLoaded(thumbKey(surfaceId, rowKey, path)) { decodeThumb(actions.readFile(path, THUMB_PX)) }
                if (r == null) return@itemsIndexed
                Column(
                    Modifier.padding(end = 10.dp).width(132.dp)
                        .combinedClickable(onClick = { onOpen(ChatPreview.Image(path)) }, onLongClick = { copyText(context, path) })
                        .semantics { contentDescription = context.getString(R.string.chat_image_description, fileName(path)) },
                ) {
                    Box(
                        Modifier.size(132.dp, 176.dp).clip(RoundedCornerShape(10.dp))
                            .border(1.dp, ChatColors.composerLine, RoundedCornerShape(10.dp)).background(ChatColors.composer),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (r is Bitmap) Image(r.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        else Spinner(24)
                    }
                    Text(
                        middleEllipsis(fileName(path), 18), color = ChatColors.ink2, fontSize = 13.sp,
                        maxLines = 1, modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
    docs.forEach { path ->
        val r = rememberLoaded("$surfaceId|$rowKey|$path", docDownloads) { actions.readFile(path)?.toString(Charsets.UTF_8) }
        // Shown only once read: a file that is missing or denied never gets a card.
        if (r !is String) return@forEach
        val shape = RoundedCornerShape(12.dp)
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().heightIn(min = 72.dp)
                .clip(shape).background(ChatColors.composer).border(1.dp, ChatColors.composerLine, shape)
                .combinedClickable(
                    onClick = { onOpen(ChatPreview.Markdown(path, r)) },
                    onLongClick = { copyText(context, path) },
                )
                .padding(start = 12.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MdBadge()
            val (title, summary) = remember(r) { markdownPreview(r) }
            Column(Modifier.weight(1f)) {
                Text(
                    title ?: fileName(path), color = ChatColors.ink, fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(summary, color = ChatColors.ink2, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chat_preview), color = ChatColors.clayText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = ChatColors.clayText, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun MdBadge() {
    Box(
        Modifier.size(36.dp, 44.dp).clip(RoundedCornerShape(topStart = 5.dp, topEnd = 12.dp, bottomEnd = 5.dp, bottomStart = 5.dp))
            .background(ChatColors.chip),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text("MD", color = ChatColors.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(bottom = 5.dp))
    }
}

@Composable
internal fun Spinner(size: Int, color: Color = ChatColors.clay) {
    CircularProgressIndicator(Modifier.size(size.dp), color = color, strokeWidth = 2.dp)
}

@Composable
private fun OverlayBar(path: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Row(modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.chat_back), tint = ChatColors.ink2)
        }
        Text(
            middleEllipsis(fileName(path), 28), color = ChatColors.ink, fontFamily = FontFamily.Monospace,
            fontSize = 14.sp, maxLines = 1, modifier = Modifier.weight(1f),
        )
        Box {
            IconButton(onClick = { menu = true }, Modifier.size(48.dp)) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.chat_more), tint = ChatColors.ink2)
            }
            DropdownMenu(menu, { menu = false }, Modifier.background(ChatColors.chip)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_copy_path), color = ChatColors.ink, fontSize = 15.sp) },
                    onClick = { menu = false; copyText(context, path) },
                )
            }
        }
    }
}

/** Full-screen overlay (not a Dialog) covering the whole window, system bars included. */
@Composable
fun ChatPreviewOverlay(preview: ChatPreview, actions: ChatActions, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    when (preview) {
        is ChatPreview.Image -> ImageViewer(preview.path, actions, onClose)
        is ChatPreview.Markdown -> Column(
            Modifier.fillMaxSize().background(ChatColors.bg).pointerInput(Unit) { detectTapGestures {} },
        ) {
            OverlayBar(preview.path, onClose)
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp)
                    .navigationBarsPadding(),
            ) { MarkdownText(preview.text) }
        }
    }
}

@Composable
private fun ImageViewer(path: String, actions: ChatActions, onClose: () -> Unit) {
    val loaded by produceState<Any?>(Pending, path) {
        value = withContext(Dispatchers.Default) { decodeFull(actions.readFile(path)) }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).clipToBounds().pointerInput(Unit) { detectTapGestures {} },
    ) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        fun clamp(o: Offset, s: Float) = Offset(
            o.x.coerceIn(-(s - 1f) * w / 2f, (s - 1f) * w / 2f),
            o.y.coerceIn(-(s - 1f) * h / 2f, (s - 1f) * h / 2f),
        )
        when (val bmp = loaded) {
            is Bitmap -> Image(
                bmp.asImageBitmap(), fileName(path),
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = {
                            if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                        })
                    }
                    .pointerInput(w, h) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val s = (scale * zoom).coerceIn(1f, 6f)
                            scale = s
                            offset = clamp(offset + pan, s)
                        }
                    }
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
                contentScale = ContentScale.Fit,
            )
            Pending -> Box(Modifier.fillMaxSize(), Alignment.Center) { Spinner(32) }
            else -> Unit
        }
        OverlayBar(path, onClose, Modifier.background(Color(0x99000000)))
    }
}
