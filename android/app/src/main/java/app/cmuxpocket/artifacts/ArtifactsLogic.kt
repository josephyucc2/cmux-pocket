package app.cmuxpocket.artifacts

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Pure parsing / filtering for the `artifacts.list` / `artifacts.pin` RPCs (no Android types). */
data class Artifact(val url: String, val title: String, val updatedAt: String?, val source: String, val pinned: Boolean)

data class ArtifactsState(val items: List<Artifact>, val pins: List<String>, val scanning: Boolean) {
    /** Pinned items in pin order (oldest pin first). */
    val pinnedItems: List<Artifact> get() = pins.mapNotNull { url -> items.firstOrNull { it.url == url } }
}

private val artifactUrl = Regex("https://claude[.]ai/artifact/[A-Za-z0-9]{10,40}")

/** The only URLs that may reach a browser intent. */
fun isArtifactUrl(url: String): Boolean = artifactUrl.matches(url)

private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonElement?.flag(): Boolean = (this as? JsonPrimitive)?.booleanOrNull ?: false

/** Returns null when [root] has no artifact list; items with a bad URL are skipped. */
fun parseArtifacts(root: JsonElement?): ArtifactsState? {
    val o = root as? JsonObject ?: return null
    val items = (o["artifacts"] as? JsonArray ?: return null).mapNotNull { e ->
        val a = e as? JsonObject ?: return@mapNotNull null
        val url = a["url"].str()?.takeIf(::isArtifactUrl) ?: return@mapNotNull null
        Artifact(url, a["title"].str().orEmpty(), a["updated_at"].str(), a["source"].str().orEmpty(), a["pinned"].flag())
    }.distinctBy { it.url } // the URL is the lazy list key
    val pins = (o["pins"] as? JsonArray).orEmpty().mapNotNull { it.str() }
    return ArtifactsState(items, pins, o["scanning"].flag())
}

fun filterArtifacts(items: List<Artifact>, query: String): List<Artifact> =
    items.filter { it.title.contains(query.trim(), ignoreCase = true) }

fun relativeTime(iso: String?, nowMillis: Long): String? {
    val at = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return null
    val mins = maxOf(0L, (nowMillis - at) / 60_000)
    return when {
        mins < 1 -> "剛剛"
        mins < 60 -> "$mins 分鐘前"
        mins < 24 * 60 -> "${mins / 60} 小時前"
        else -> "${mins / (24 * 60)} 天前"
    }
}

/** `RPC Error: {...}` (or a transport message) to a short line for the user. */
fun artifactsErrorText(raw: String?): String = when {
    raw == null -> "無法讀取 Artifact"
    "-32601" in raw -> "電腦端 Gateway 版本太舊，請先更新"
    "too many pins" in raw -> "釘選已滿（上限 100 個）"
    "invalid artifact url" in raw -> "Artifact 網址不正確"
    "timed out" in raw -> "Gateway 沒有及時回應"
    else -> "Artifact 讀取或釘選失敗"
}
