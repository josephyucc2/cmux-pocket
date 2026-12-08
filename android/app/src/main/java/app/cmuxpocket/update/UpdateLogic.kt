package app.cmuxpocket.update

import java.io.File
import java.security.MessageDigest

/** Pure helpers for the gateway-delivered app update. */

data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val size: Long,
    val notes: String,
    val file: String,
)

const val AUTO_CHECK_INTERVAL_MS = 60 * 60 * 1000L
const val DOWNLOAD_CHUNK = 1_048_576

fun isNewer(remote: Long, current: Long): Boolean = remote > current

/** Automatic checks run at most once per hour; manual checks always run. */
fun shouldAutoCheck(lastMs: Long, nowMs: Long, manual: Boolean = false): Boolean =
    manual || lastMs <= 0L || nowMs < lastMs || nowMs - lastMs >= AUTO_CHECK_INTERVAL_MS

/** Where a partial download continues from; a partial that is larger than the target is discarded. */
fun resumeOffset(partialLength: Long, totalSize: Long): Long =
    if (partialLength in 0..totalSize) partialLength else 0L

fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun verifySha256(file: File, expectedHex: String): Boolean =
    sha256Hex(file).equals(expectedHex.trim(), ignoreCase = true)
