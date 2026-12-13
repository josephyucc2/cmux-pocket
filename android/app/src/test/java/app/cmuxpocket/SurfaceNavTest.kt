package app.cmuxpocket

import app.cmuxpocket.needsme.NeedsMeItem
import app.cmuxpocket.needsme.NeedsMeState
import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo
import app.cmuxpocket.ui.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class SurfaceNavTest {
    private fun s(id: String, title: String? = id, uuid: String? = "u-$id", cwd: String? = null) =
        SurfaceInfo(id = id, surfaceUuid = uuid, title = title, cwd = cwd)

    private val a = WorkspaceInfo(id = "wa", name = "A", cwd = "/repo/alpha", surfaces = listOf(s("1"), s("2", cwd = "/tmp/Build"), s("3")))
    private val b = WorkspaceInfo(id = "wb", name = "B", surfaces = listOf(s("4", title = "Claude Code"), s("5", uuid = null)))
    private val all = listOf(a, b)

    @Test fun swipeTargetStopsAtBothEnds() {
        assertEquals("2", swipeTarget(a.surfaces, "1", 1)?.id)
        assertEquals("2", swipeTarget(a.surfaces, "3", -1)?.id)
        assertNull(swipeTarget(a.surfaces, "1", -1))
        assertNull(swipeTarget(a.surfaces, "3", 1))
        assertNull(swipeTarget(a.surfaces, "missing", 1))
        assertNull(swipeTarget(a.surfaces, null, 1))
    }

    @Test fun navKeyFallsBackToRef() {
        assertEquals("u-1", s("1").navKey)
        assertEquals("5", s("5", uuid = null).navKey)
    }

    @Test fun recordVisitMovesToFrontDedupesAndCaps() {
        assertEquals(listOf("b", "a", "c"), recordVisit(listOf("a", "b", "c"), "b"))
        assertEquals(listOf("x"), recordVisit(emptyList(), "x"))
        val long = (1..RECENT_TABS_KEPT).map { "k$it" }
        val next = recordVisit(long, "new")
        assertEquals(RECENT_TABS_KEPT, next.size)
        assertEquals("new", next.first())
        assertFalse("k$RECENT_TABS_KEPT" in next)
    }

    @Test fun recentTabsSkipsCurrentGoneAndExcludedAndLimits() {
        val recent = listOf("u-1", "gone", "u-4", "5", "u-2", "u-3")
        assertEquals(listOf("4", "5", "2", "3"), recentTabs(recent, all, currentId = "1").map { it.second.id })
        assertEquals(listOf("5", "2"), recentTabs(recent, all, currentId = "1", exclude = setOf("4"), limit = 2).map { it.second.id })
        assertEquals("wb", recentTabs(recent, all, currentId = "1").first().first.id)
    }

    @Test fun searchMatchesTitleOrCwdIgnoringCase() {
        assertEquals(listOf("4"), searchTabs(all, "claude").map { it.second.id })
        assertEquals(listOf("2"), searchTabs(all, "  build ").map { it.second.id })
        // A tab without its own cwd falls back to the workspace folder.
        assertEquals(listOf("1", "3"), searchTabs(all, "ALPHA").map { it.second.id })
        assertTrue(searchTabs(all, "   ").isEmpty())
        assertTrue(searchTabs(all, "nothing").isEmpty())
    }

    @Test fun pinsToggleAndDropClosedTabs() {
        val pins = togglePin(togglePin(emptySet(), "u-3"), "u-4")
        assertEquals(setOf("u-3", "u-4"), pins)
        assertEquals(setOf("u-4"), togglePin(pins, "u-3"))
        assertEquals(listOf("3", "4"), pinnedTabs(pins + "closed", all).map { it.second.id })
        assertTrue(pinnedTabs(emptySet(), all).isEmpty())
    }

    @Test fun quickMenuListsPendingThenRecentWithoutDuplicates() {
        val now = Instant.parse("2026-12-13T10:00:00Z").toEpochMilli()
        fun item(cat: String, uuid: String?, since: String?, kind: String? = null) =
            NeedsMeItem(cat, "", "w", "W", uuid, "S", since, "", kind, null)
        val needs = NeedsMeState(
            null, false,
            listOf(
                item("done", "u-2", null),
                item("waiting", "u-4", "2026-12-13T09:48:00Z"),
                item("waiting", "u-1", "2026-12-13T09:00:00Z"), // current tab
                item("stuck", "u-unknown", null),
                item("long", "u-3", null, kind = "worker"),     // not clickable
            ),
        )
        val menu = quickSwitchMenu(needs, listOf("u-4", "u-2", "u-3", "5"), all, currentId = "1", nowMillis = now)
        assertEquals(listOf("4", "2"), menu.pending.map { it.surfaceId })
        assertEquals("B / Claude Code", menu.pending[0].title)
        assertEquals("等你回覆 · 已等 12 分", menu.pending[0].detail)
        assertEquals("做完待看", menu.pending[1].detail)
        assertEquals(listOf("3", "5"), menu.recent.map { it.surfaceId })
        assertEquals(QuickSwitchItem("wa", "3", "3", "A"), menu.recent[0])
        assertTrue(quickSwitchMenu(null, emptyList(), all, "1", now).pending.isEmpty())
    }
}
