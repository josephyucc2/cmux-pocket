package app.cmuxpocket.needsme

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Pure parsing / grouping for the `needsMe.get` RPC and `needsMe.changed` push (no Android types). */
data class NeedsMeItem(
    val category: String,
    val label: String,
    val workspaceId: String?,
    val workspaceTitle: String,
    val surfaceId: String?,
    val surfaceTitle: String,
    val since: String?,
    val summary: String,
    val kind: String?,
    val cwd: String?,
) {
    /** Worker rows have no chat tab to open. */
    val clickable: Boolean get() = kind != "worker" && surfaceId != null
}

data class NeedsMeState(val updatedAt: String?, val stale: Boolean, val items: List<NeedsMeItem>)

/** Fixed display order of the categories. */
val needsMeGroups: List<Pair<String, String>> = listOf(
    "waiting" to "等你回覆",
    "stuck" to "卡住",
    "done" to "做完待看",
    "long" to "跑太久",
)

private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun parseNeedsMeItem(e: JsonElement): NeedsMeItem? {
    val io = e.obj() ?: return null
    val category = io["category"].str() ?: return null
    val ws = io["workspace"].obj()
    val sf = io["surface"].obj()
    return NeedsMeItem(
        category = category,
        label = io["label"].str().orEmpty(),
        workspaceId = ws?.get("id").str(),
        workspaceTitle = ws?.get("title").str().orEmpty(),
        surfaceId = sf?.get("id").str(),
        surfaceTitle = sf?.get("title").str().orEmpty(),
        since = io["since"].str(),
        summary = io["summary"].str().orEmpty(),
        kind = io["kind"].str(),
        cwd = io["cwd"].str(),
    )
}

/** Returns null when [root] is not an object; bad items are skipped. */
fun parseNeedsMe(root: JsonElement?): NeedsMeState? {
    val o = root.obj() ?: return null
    val items = (o["items"] as? JsonArray).orEmpty().mapNotNull { parseNeedsMeItem(it) }
    return NeedsMeState(
        updatedAt = o["updatedAt"].str(),
        stale = (o["stale"] as? JsonPrimitive)?.booleanOrNull ?: false,
        items = items,
    )
}

private fun millisOf(iso: String?): Long? =
    iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

fun waitedMinutes(since: String?, nowMillis: Long): Long? =
    millisOf(since)?.let { maxOf(0L, Math.floorDiv(nowMillis - it, 60_000L)) }

/** Known groups in fixed order, empty ones omitted; oldest `since` first, null last. */
fun groupNeedsMe(state: NeedsMeState): List<Pair<String, List<NeedsMeItem>>> =
    needsMeGroups.mapNotNull { (cat, title) ->
        val rows = state.items.filter { it.category == cat }
            .sortedWith(compareBy(nullsLast<Long>()) { millisOf(it.since) })
        if (rows.isEmpty()) null else title to rows
    }

fun needsMeBadge(state: NeedsMeState?): String? {
    if (state == null) return null
    if (state.stale) return "?"
    val n = state.items.count { it.category == "waiting" || it.category == "stuck" }
    return if (n == 0) null else n.toString()
}

fun needsMeStaleLine(state: NeedsMeState, nowMillis: Long): String? {
    if (!state.stale) return null
    val mins = waitedMinutes(state.updatedAt, nowMillis) ?: return "收集器停了"
    return "收集器停了（$mins 分鐘沒更新）"
}

/** Maps the collector's surface UUID to (workspace id, surface ref) in the current tree; null = not in cmux. */
fun locateNeedsMeSurface(workspaces: List<app.cmuxpocket.protocol.WorkspaceInfo>, surfaceUuid: String): Pair<String, String>? {
    for (ws in workspaces) ws.surfaces.firstOrNull { it.surfaceUuid == surfaceUuid }?.let { return ws.id to it.id }
    return null
}

/** One `needsMe.alert` push: newly alerted items (with their key) and every alerted key still pending. */
data class NeedsMeAlert(val fresh: List<Pair<String, NeedsMeItem>>, val live: Set<String>)

/** Returns null when [root] is not an object; fresh items without a key (or malformed) are skipped. */
fun parseNeedsMeAlert(root: JsonElement?): NeedsMeAlert? {
    val o = root.obj() ?: return null
    val fresh = (o["fresh"] as? JsonArray).orEmpty().mapNotNull { e ->
        val key = e.obj()?.get("key").str() ?: return@mapNotNull null
        parseNeedsMeItem(e)?.let { key to it }
    }
    val live = (o["live"] as? JsonArray).orEmpty().mapNotNull { it.str() }.toSet()
    return NeedsMeAlert(fresh, live)
}

/** "等你回覆 · Coedit / TigerDragon"; worker rows have no tab, so only the workspace. */
fun needsMeAlertTitle(item: NeedsMeItem): String {
    val where = listOf(item.workspaceTitle, item.surfaceTitle).filter { it.isNotBlank() }.joinToString(" / ")
    return listOf(item.label, where).filter { it.isNotBlank() }.joinToString(" · ")
}

/** [waited] is the already formatted "已等 N 分" (null when `since` is unknown); worker rows add the cwd. */
fun needsMeAlertBody(item: NeedsMeItem, waited: String?): String =
    listOfNotNull(waited, item.cwd?.takeIf { item.kind == "worker" && it.isNotBlank() }, item.summary.takeIf { it.isNotBlank() })
        .joinToString("\n")

/** Posted notifications whose key the gateway no longer lists as pending. */
fun needsMeKeysToCancel(posted: Set<String>, live: Set<String>): Set<String> = posted - live
