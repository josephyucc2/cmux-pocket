package app.cmuxpocket.ui

import app.cmuxpocket.needsme.NeedsMeState
import app.cmuxpocket.needsme.groupNeedsMe
import app.cmuxpocket.needsme.waitedMinutes
import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo

/** Pure helpers for moving between tabs: chat swipe, hamburger quick menu, drawer search and pins. */

/** Key for stored tab lists: the cmux UUID survives a restart that reuses `surface:N`; old hosts only have the ref. */
val SurfaceInfo.navKey: String get() = surfaceUuid ?: id

/** The tab [step] places from [selectedId] in [surfaces] (the drawer's order); null past either end, no wrap-around. */
fun swipeTarget(surfaces: List<SurfaceInfo>, selectedId: String?, step: Int): SurfaceInfo? {
    val i = surfaces.indexOfFirst { it.id == selectedId }
    return if (i < 0) null else surfaces.getOrNull(i + step)
}

const val RECENT_TABS_KEPT = 20

/** [key] moved to the front of the visit history, no duplicates, at most [RECENT_TABS_KEPT]. */
fun recordVisit(recent: List<String>, key: String): List<String> =
    (listOf(key) + recent.filter { it != key }).take(RECENT_TABS_KEPT)

private fun allTabs(workspaces: List<WorkspaceInfo>) = workspaces.flatMap { ws -> ws.surfaces.map { ws to it } }

/** Visited tabs still in cmux, newest first, without the current tab and the surface ids in [exclude]. */
fun recentTabs(
    recent: List<String>,
    workspaces: List<WorkspaceInfo>,
    currentId: String?,
    exclude: Set<String> = emptySet(),
    limit: Int = 5,
): List<Pair<WorkspaceInfo, SurfaceInfo>> {
    val byKey = allTabs(workspaces).associateBy { it.second.navKey }
    return recent.mapNotNull { byKey[it] }.filter { it.second.id != currentId && it.second.id !in exclude }.take(limit)
}

/** Tabs of every workspace whose title or folder contains [query], ignoring case; a blank query matches nothing. */
fun searchTabs(workspaces: List<WorkspaceInfo>, query: String): List<Pair<WorkspaceInfo, SurfaceInfo>> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    return allTabs(workspaces).filter { (ws, s) ->
        s.displayTitle.contains(q, ignoreCase = true) || (s.cwd ?: ws.cwd)?.contains(q, ignoreCase = true) == true
    }
}

fun togglePin(pins: Set<String>, key: String): Set<String> = if (key in pins) pins - key else pins + key

/** Pinned tabs that still exist, in workspace / tab order; a closed tab just drops out. */
fun pinnedTabs(pins: Set<String>, workspaces: List<WorkspaceInfo>): List<Pair<WorkspaceInfo, SurfaceInfo>> =
    if (pins.isEmpty()) emptyList() else allTabs(workspaces).filter { it.second.navKey in pins }

/** One row of the hamburger long-press menu; ids are what TerminalViewModel.navigateToSurface takes. */
data class QuickSwitchItem(val workspaceId: String, val surfaceId: String, val title: String, val detail: String? = null)

data class QuickSwitchMenu(val pending: List<QuickSwitchItem>, val recent: List<QuickSwitchItem>)

/** Needs-me tabs first ("group · 已等 N 分"), then up to 5 recent tabs not already listed; never the current tab. */
fun quickSwitchMenu(
    needsMe: NeedsMeState?,
    recent: List<String>,
    workspaces: List<WorkspaceInfo>,
    currentId: String?,
    nowMillis: Long,
): QuickSwitchMenu {
    val byUuid = allTabs(workspaces).filter { it.second.surfaceUuid != null }.associateBy { it.second.surfaceUuid }
    val pending = needsMe?.let(::groupNeedsMe).orEmpty().flatMap { (group, rows) ->
        rows.mapNotNull { item ->
            val (ws, s) = item.surfaceId?.takeIf { item.clickable }?.let { byUuid[it] } ?: return@mapNotNull null
            if (s.id == currentId) return@mapNotNull null
            val waited = waitedMinutes(item.since, nowMillis)?.let { " · 已等 $it 分" }.orEmpty()
            QuickSwitchItem(ws.id, s.id, "${ws.name} / ${s.displayTitle}", group + waited)
        }
    }.distinctBy { it.surfaceId }
    val recents = recentTabs(recent, workspaces, currentId, pending.mapTo(HashSet()) { it.surfaceId })
        .map { (ws, s) -> QuickSwitchItem(ws.id, s.id, s.displayTitle, ws.name) }
    return QuickSwitchMenu(pending, recents)
}
