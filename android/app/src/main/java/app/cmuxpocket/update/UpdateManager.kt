package app.cmuxpocket.update

import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val bytes: Long) : UpdateState
    /** Connection dropped mid-download; resumes from the partial file on reconnect or tap. */
    data class Interrupted(val info: UpdateInfo, val bytes: Long) : UpdateState
    data class NeedPermission(val info: UpdateInfo) : UpdateState
    data class Installing(val info: UpdateInfo) : UpdateState
    data class Failed(val info: UpdateInfo?, val message: String) : UpdateState
}

/** Platform hooks, injected so the state machine is testable on the JVM. */
class UpdateEnv(
    val updatesDir: File,
    val currentVersionCode: Long,
    val lastCheckMs: () -> Long,
    val setLastCheckMs: (Long) -> Unit,
    val canInstall: () -> Boolean,
    val openInstallPermissionSettings: () -> Unit,
    val install: (File) -> Unit,
    val now: () -> Long = System::currentTimeMillis,
)

class UpdateManager(
    private val scope: CoroutineScope,
    private val callRpc: suspend (String, JsonObject, Long) -> JsonElement,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Set by MainActivity once a Context exists; until then everything is a no-op. */
    @Volatile var env: UpdateEnv? = null

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private val _bannerDismissed = MutableStateFlow(false)
    val bannerDismissed: StateFlow<Boolean> = _bannerDismissed.asStateFlow()

    private var job: Job? = null
    private var pendingFile: File? = null

    fun dismissBanner() { _bannerDismissed.value = true }

    /** Connection became connected / app returned to foreground (throttled to once an hour). */
    fun autoCheck() {
        val e = env ?: return
        if (_state.value !is UpdateState.Idle && _state.value !is UpdateState.UpToDate) return
        if (!shouldAutoCheck(e.lastCheckMs(), e.now())) return
        launchJob { check(manual = false) }
    }

    fun onConnected() {
        (_state.value as? UpdateState.Interrupted)?.let { download(it.info); return }
        autoCheck()
    }

    fun manualCheck() {
        if (_state.value is UpdateState.Downloading || _state.value is UpdateState.Checking) return
        launchJob { check(manual = true) }
    }

    fun download(info: UpdateInfo) {
        if (job?.isActive == true) return
        launchJob { downloadAndInstall(info) }
    }

    fun cancel() {
        val s = _state.value
        job?.cancel()
        job = null
        val info = (s as? UpdateState.Downloading)?.info ?: (s as? UpdateState.Interrupted)?.info ?: return
        _state.value = UpdateState.Available(info)
    }

    /** App back in the foreground: continue an install that was waiting for the unknown-sources grant. */
    fun onResumed() {
        val e = env ?: return
        val s = _state.value as? UpdateState.NeedPermission ?: return
        val f = pendingFile ?: return
        if (e.canInstall()) startInstall(e, s.info, f)
    }

    private fun launchJob(block: suspend () -> Unit) {
        job = scope.launch { try { block() } catch (_: CancellationException) { } }
    }

    internal suspend fun check(manual: Boolean) {
        val e = env ?: return
        if (!shouldAutoCheck(e.lastCheckMs(), e.now(), manual)) return
        _state.value = UpdateState.Checking
        try {
            val r = callRpc("update.check", JsonObject(emptyMap()), 15_000)
            e.setLastCheckMs(e.now())
            val info = if (r is JsonNull) null else parseInfo(r.jsonObject)
            _state.value = if (info != null && isNewer(info.versionCode, e.currentVersionCode)) {
                UpdateState.Available(info)
            } else UpdateState.UpToDate
        } catch (c: CancellationException) {
            throw c
        } catch (ex: Exception) {
            _state.value = if (manual) UpdateState.Failed(null, "檢查失敗：${ex.message}") else UpdateState.Idle
        }
    }

    private fun parseInfo(o: JsonObject): UpdateInfo? {
        val code = o["versionCode"]?.jsonPrimitive?.longOrNull ?: return null
        val size = o["size"]?.jsonPrimitive?.longOrNull ?: return null
        val file = File(o["file"]?.jsonPrimitive?.contentOrNull ?: return null).name
        val sha = o["sha256"]?.jsonPrimitive?.contentOrNull ?: return null
        if (file.isEmpty() || size <= 0) return null
        return UpdateInfo(
            code, o["versionName"]?.jsonPrimitive?.contentOrNull ?: code.toString(),
            sha, size, o["notes"]?.jsonPrimitive?.contentOrNull ?: "", file,
        )
    }

    internal suspend fun downloadAndInstall(info: UpdateInfo) {
        val e = env ?: return
        val part = File(e.updatesDir, info.file + ".part")
        val done = File(e.updatesDir, info.file)
        var offset = 0L
        try {
            withContext(io) {
                e.updatesDir.mkdirs()
                e.updatesDir.listFiles()?.forEach { if (it.name != part.name && it.name != done.name) it.delete() }
                done.delete()
                offset = resumeOffset(if (part.exists()) part.length() else 0L, info.size)
                if (offset == 0L) part.delete()
            }
            _state.value = UpdateState.Downloading(info, offset)
            while (offset < info.size) {
                val r = callRpc("update.download", buildJsonObject {
                    put("offset", offset); put("length", DOWNLOAD_CHUNK)
                }, 30_000).jsonObject
                if (r["size"]?.jsonPrimitive?.longOrNull != info.size) {
                    // A newer build replaced the APK: drop the partial and re-read latest.json instead of
                    // looping on the stale info every reconnect.
                    withContext(io) { part.delete() }
                    _state.value = UpdateState.Idle
                    check(manual = true)
                    return
                }
                val b64 = r["data_base64"]?.jsonPrimitive?.contentOrNull ?: throw IllegalStateException("缺少資料")
                val n = withContext(io) {
                    val data = Base64.getDecoder().decode(b64)
                    if (data.isEmpty()) throw IllegalStateException("伺服器回傳空資料")
                    FileOutputStream(part, true).use { it.write(data) }
                    data.size
                }
                offset += n
                _state.value = UpdateState.Downloading(info, offset)
            }
            val ok = withContext(io) {
                if (verifySha256(part, info.sha256) && part.renameTo(done)) true else { part.delete(); false }
            }
            if (!ok) {
                _state.value = UpdateState.Failed(info, "檔案驗證失敗（SHA-256 不符），已刪除，請重試")
                return
            }
            if (!e.canInstall()) {
                pendingFile = done
                _state.value = UpdateState.NeedPermission(info)
                e.openInstallPermissionSettings()
                return
            }
            startInstall(e, info, done)
        } catch (c: CancellationException) {
            throw c
        } catch (ex: Exception) {
            _state.value = UpdateState.Interrupted(info, offset)
        }
    }

    private fun startInstall(e: UpdateEnv, info: UpdateInfo, file: File) {
        _state.value = UpdateState.Installing(info)
        // Copying a tens-of-MB APK into the session must not run on the main thread.
        scope.launch {
            try {
                withContext(io) { e.install(file) }
            } catch (c: CancellationException) {
                throw c
            } catch (ex: Exception) {
                _state.value = UpdateState.Failed(info, "安裝失敗：${ex.message}")
            }
        }
    }

    /** Called by the install receiver when the system reports a failure. */
    fun onInstallFailed(message: String) {
        val info = (_state.value as? UpdateState.Installing)?.info
        _state.value = UpdateState.Failed(info, "安裝失敗：$message")
    }
}
