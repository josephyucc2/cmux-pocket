package app.cmuxpocket.chat

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.io.OutputStream
import java.util.Base64

/** The one download the chat screen shows above the composer. */
sealed interface ChatDownload {
    val name: String
    data class Running(override val name: String, val percent: Int) : ChatDownload
    data class Done(override val name: String, val uri: Uri) : ChatDownload
    data class Failed(override val name: String, val error: DownloadError) : ChatDownload
}

enum class DownloadError {
    /** Outside the session's folders, hidden, or gone. */
    NOT_ACCESSIBLE,
    TOO_LARGE,
    /** A pasted image past what `chat.image` serves (10 MB). */
    IMAGE_TOO_LARGE,
    /** The Gateway on the Mac does not know `file.read` with `download`. */
    GATEWAY_OUTDATED,
    /** Connection lost, the file changed while reading, or the phone could not store it. */
    OTHER,
}

/** Where a download is written. Called off the main thread; [open] at most once, and not before the Mac sent the first bytes. */
interface DownloadSink {
    /** [name] is the file's name, settled by the first reply (a pasted image is named after its real type). */
    fun open(name: String): OutputStream
    /** Makes the complete file visible and returns what opens it. */
    fun finish(): Uri
    /** Removes whatever was created so far. */
    fun discard()
}

const val DOWNLOAD_FOLDER = "cmux-pocket"

/** Download/cmux-pocket/ through MediaStore: pending (hidden) until complete; the system renames a taken name. */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaStoreSink(private val resolver: ContentResolver) : DownloadSink {
    private var uri: Uri? = null

    override fun open(name: String): OutputStream {
        // No MIME_TYPE: MediaStore derives it from the name, and a mismatching one would make it rename the file.
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DOWNLOAD_FOLDER)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val created = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("MediaStore refused the download")
        uri = created
        return resolver.openOutputStream(created) ?: throw IOException("cannot write the download")
    }

    override fun finish(): Uri {
        val created = uri ?: throw IOException("nothing was written")
        // 0 rows: the entry was removed meanwhile (the Files app can delete a pending download).
        if (resolver.update(created, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1) {
            throw IOException("the download is gone")
        }
        return created
    }

    override fun discard() {
        uri?.let { resolver.delete(it, null, null) }
    }
}

/** Android 8 and 9 (no MediaStore.Downloads): the document the user created with the system picker, which already named it. */
class DocumentSink(private val resolver: ContentResolver, private val uri: Uri) : DownloadSink {
    override fun open(name: String): OutputStream = resolver.openOutputStream(uri) ?: throw IOException("cannot write the document")
    override fun finish(): Uri = uri
    override fun discard() {
        DocumentsContract.deleteDocument(resolver, uri)
    }
}

/** What the "save as" picker is opened for (Android 8 and 9): the file's name and type as the first reply settled them. */
data class DownloadPlace(val name: String, val mime: String)

/** The system "save as" picker for a [DownloadPlace]; the result is the document it created, null when the user backed out. */
class CreateDownloadDocument : ActivityResultContract<DownloadPlace, Uri?>() {
    override fun createIntent(context: Context, input: DownloadPlace): Intent {
        // The provider stores the type as given (a wildcard too, and "open" then offers any app), and renames a file
        // whose type has another extension on this phone ("data.xml" as application/octet-stream becomes "data.xml.bin"):
        // then the type is what the phone makes of the name.
        val types = MimeTypeMap.getSingleton()
        val ext = input.name.substringAfterLast('.', "")
        val own = types.getExtensionFromMimeType(input.mime)
        val type = if (own == null || own == ext) input.mime else types.getMimeTypeFromExtension(ext.lowercase()) ?: "application/octet-stream"
        return Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type).putExtra(Intent.EXTRA_TITLE, input.name)
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

internal class DownloadFailed(val error: DownloadError) : Exception()

/** The name a download of [path] starts under; a pasted image read from the transcript gets its extension from [imageName]. */
fun downloadName(path: String) = realFilePath(path).substringAfterLast('/').ifEmpty { "image" }

private val IMAGE_EXTENSIONS = mapOf(
    "image/png" to listOf("png"), "image/jpeg" to listOf("jpg", "jpeg"), "image/gif" to listOf("gif"), "image/webp" to listOf("webp"),
)

/** [name] for an image `chat.image` served as [mime]: the copy in the transcript may be another format than the file it was pasted from. */
// shortcut: the four types Claude takes; any other keeps the name it has, add it here when one shows up.
internal fun imageName(name: String, mime: String?): String {
    val extensions = IMAGE_EXTENSIONS[mime] ?: return name
    return if (name.substringAfterLast('.', "").lowercase() in extensions) name else name.substringBeforeLast('.') + "." + extensions[0]
}

private const val DOWNLOAD_CHUNK = 512 * 1024

/**
 * Fetches a file piece by piece and hands each piece to [write] before asking for the next, so only one
 * chunk is ever in memory. [read] is one `file.read` at that offset. Throws when the Mac refuses, or when the
 * file's size or modification time changes between pieces (they would no longer belong to the same file). The last
 * piece is followed by one more read at the end, so a file that grew or was rewritten while that piece was on its
 * way is caught too.
 */
internal suspend fun downloadChunks(
    read: suspend (offset: Long) -> JsonObject,
    write: suspend (ByteArray) -> Unit,
    onProgress: (done: Long, size: Long) -> Unit = { _, _ -> },
) {
    var done = 0L
    var size = -1L
    // `mtime_ns` of the first reply, compared as text; `chat.image` gives none, and then only the size is compared.
    var mtime: String? = null
    while (true) {
        val r = read(done)
        val sz = r["size"]?.jsonPrimitive?.longOrNull ?: throw DownloadFailed(DownloadError.OTHER)
        val mt = r["mtime_ns"]?.jsonPrimitive?.contentOrNull
        if (size >= 0 && (sz != size || (mtime != null && mt != mtime))) throw DownloadFailed(DownloadError.OTHER)
        if (size < 0) mtime = mt
        size = sz
        if (done >= size) return
        val data = Base64.getDecoder().decode(r["data_base64"]?.jsonPrimitive?.contentOrNull.orEmpty())
        if (data.isEmpty() || done + data.size > size) throw DownloadFailed(DownloadError.OTHER)
        write(data)
        done += data.size
        onProgress(done, size)
    }
}

/** Which message a failed download gets; RPC errors only carry the Gateway's text. */
internal fun downloadError(e: Exception): DownloadError {
    if (e is DownloadFailed) return e.error
    val message = e.message.orEmpty()
    return when {
        "file too large" in message -> DownloadError.TOO_LARGE
        "image too large" in message -> DownloadError.IMAGE_TOO_LARGE
        "file not accessible" in message || "image not found" in message -> DownloadError.NOT_ACCESSIBLE
        "not implemented in gateway" in message -> DownloadError.GATEWAY_OUTDATED
        else -> DownloadError.OTHER
    }
}

/** Runs one download at a time; state is touched on [scope]'s dispatcher only, the sink on [io]. */
class ChatDownloader(
    private val scope: CoroutineScope,
    private val callRpc: suspend (method: String, params: JsonObject, timeoutMillis: Long) -> JsonElement,
    /** False when the connected Gateway does not announce `file.download.v1`. */
    private val supported: () -> Boolean,
    private val io: CoroutineDispatcher,
) {
    private val _state = MutableStateFlow<ChatDownload?>(null)
    val state: StateFlow<ChatDownload?> = _state.asStateFlow()
    private var job: Job? = null
    /** Completed by [picked] while the running download waits for the user to pick its place (Android 8 and 9). */
    private var place: CompletableDeferred<DownloadSink>? = null
    private val _places = Channel<DownloadPlace>(Channel.CONFLATED)
    /** Files to open the system "save as" picker for; each is answered through [picked]. */
    val places: Flow<DownloadPlace> = _places.receiveAsFlow()
    // isCompleted, not isActive: a cancelled download still has its partial file to remove, and clears the state after.
    private val busy get() = job?.isCompleted == false

    /**
     * Downloads [path] (a file, or a `chat-image:` path) of [surfaceId] into [sink]. Without a sink it asks
     * through [places] where to write, once the first reply settled the name, and waits for [picked]: the tab shown
     * by then may be another. False while another download waits for its place, runs or is cleaning up.
     */
    fun start(surfaceId: String, path: String, sink: DownloadSink?): Boolean {
        if (busy) return false
        _state.value = ChatDownload.Running(downloadName(path), 0)
        begin(surfaceId, path, sink)
        return true
    }

    /** The place picked for the waiting download; null when the user backed out. A place nobody waits for (cancelled, or the app restarted behind the picker) is removed. */
    fun picked(sink: DownloadSink?) {
        val waiting = place
        place = null
        when {
            waiting == null -> sink?.let { scope.launch(io) { runCatching { it.discard() } } }
            sink == null -> job?.cancel()
            else -> waiting.complete(sink)
        }
    }

    private fun begin(surfaceId: String, path: String, given: DownloadSink?) {
        val file = realFilePath(path)
        // A pasted image is "chat-image:<ref>|<file or nothing>".
        val ref = path.takeIf { it.startsWith(CHAT_IMAGE_PREFIX) }?.removePrefix(CHAT_IMAGE_PREFIX)?.substringBefore('|')
        suspend fun rpc(method: String, source: Map<String, JsonPrimitive>, offset: Long) = callRpc(method, JsonObject(source + mapOf(
            "surface_id" to JsonPrimitive(surfaceId), "offset" to JsonPrimitive(offset), "length" to JsonPrimitive(DOWNLOAD_CHUNK),
        )), 60_000).jsonObject
        val pick = if (given == null) CompletableDeferred<DownloadSink>() else null
        place = pick
        job = scope.launch {
            var name = downloadName(path)
            var sink = given
            var out: OutputStream? = null
            // An old Gateway ignores `download` and would answer "not accessible" for a file that is there; it does serve pasted images.
            var byRef = ref != null && (file.isEmpty() || !supported())
            // From the first reply: the Mac's guess from the file's extension, or what chat.image says the image really is.
            var mime: String? = null
            // Called with the first bytes in hand (or none, for an empty file): the name is settled, and on
            // Android 8 and 9 those bytes wait here while the user picks the place.
            suspend fun output(): OutputStream {
                out?.let { return it }
                // Only the copy in the transcript can be another format than its name says.
                if (byRef) {
                    name = imageName(name, mime)
                    _state.value = ChatDownload.Running(name, 0)
                }
                val to = sink ?: pick!!.let { _places.trySend(DownloadPlace(name, mime ?: "application/octet-stream")); it.await() }
                sink = to
                return withContext(io) { to.open(name) }.also { out = it }
            }
            try {
                // Before the first request, so also before the picker.
                if (!byRef && !supported()) throw DownloadFailed(DownloadError.GATEWAY_OUTDATED)
                downloadChunks(
                    read = { offset ->
                        val fromFile = if (byRef) null else try {
                            rpc("file.read", mapOf("path" to JsonPrimitive(file), "download" to JsonPrimitive(true)), offset)
                        } catch (e: Exception) {
                            // Like readFile: the copy inside the transcript when the file cannot be read (gone, or a Gateway
                            // without downloads). A file that changed or is too large fails: the copy would pass for it.
                            // Never midway: the pieces would mix.
                            val unreadable = downloadError(e).let { it == DownloadError.NOT_ACCESSIBLE || it == DownloadError.GATEWAY_OUTDATED }
                            if (e is CancellationException || ref == null || offset > 0 || !unreadable) throw e
                            byRef = true
                            null
                        }
                        (fromFile ?: rpc("chat.image", mapOf("ref" to JsonPrimitive(ref.orEmpty())), offset))
                            .also { if (offset == 0L) mime = it["mime"]?.jsonPrimitive?.contentOrNull }
                    },
                    write = { data -> val to = output(); withContext(io) { to.write(data) } },
                    onProgress = { done, size -> _state.value = ChatDownload.Running(name, (done * 100 / size).toInt()) },
                )
                // An empty file never reached write().
                val to = output()
                val uri = withContext(io) { to.close(); sink!!.finish() }
                _state.value = ChatDownload.Done(name, uri)
            } catch (e: Exception) {
                // The state is set inside too: after a cancel, nothing runs once a dispatcher switch returns.
                withContext(NonCancellable) {
                    // A place picked just before a cancel was never taken over above.
                    val created = sink ?: pick?.takeIf { it.isCompleted }?.getCompleted()
                    withContext(io) {
                        runCatching { out?.close() }
                        runCatching { created?.discard() }
                    }
                    _state.value = if (e is CancellationException) null else ChatDownload.Failed(name, downloadError(e))
                }
                if (e is CancellationException) throw e
            }
        }
    }

    fun cancel() {
        // The picker that may still be open, or not even asked for yet, answers nobody.
        place = null
        _places.tryReceive()
        job?.cancel()
    }

    /** Clears a finished or failed download. */
    fun dismiss() { if (!busy) _state.value = null }
}
