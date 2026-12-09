package app.cmuxpocket

import app.cmuxpocket.needsme.*
import java.time.Instant
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class NeedsMeLogicTest {
    private val now = Instant.parse("2026-12-09T10:00:00Z").toEpochMilli()

    private fun parse(s: String) = parseNeedsMe(Json.parseToJsonElement(s))!!

    private fun item(cat: String, since: String?, extra: String = "") =
        """{"category":"$cat","label":"l","workspace":{"id":"w","title":"W"},"surface":{"id":"s","title":"S"},"since":${since?.let { "\"$it\"" }},"summary":"x"$extra}"""

    @Test fun parsesFullAndWorkerAndMissingFields() {
        val st = parse(
            """{"updatedAt":"2026-12-09T09:59:00Z","stale":false,"items":[
            ${item("waiting", "2026-12-09T09:50:00Z")},
            {"category":"long","workspace":{"id":null,"title":"W2"},"surface":{"id":null,"title":""},"kind":"worker","cwd":"/tmp"},
            {"category":"done"}, 5]}""",
        )
        assertEquals(3, st.items.size)
        assertTrue(st.items[0].clickable)
        assertFalse(st.items[1].clickable)
        assertEquals("/tmp", st.items[1].cwd)
        assertNull(st.items[2].surfaceId)
        assertFalse(st.items[2].clickable)
    }

    @Test fun garbageIsNullOrEmpty() {
        assertNull(parseNeedsMe(Json.parseToJsonElement("[1]")))
        assertNull(parseNeedsMe(null))
        assertEquals(0, parse("""{"items":"x"}""").items.size)
    }

    @Test fun groupsOrderedEmptyOmittedUnknownDroppedSorted() {
        val st = parse(
            """{"stale":false,"items":[${item("long", null)},${item("bogus", null)},
            ${item("waiting", "2026-12-09T09:55:00Z")},${item("waiting", null)},${item("waiting", "2026-12-09T09:00:00Z")}]}""",
        )
        val g = groupNeedsMe(st)
        assertEquals(listOf("等你回覆", "跑太久"), g.map { it.first })
        assertEquals(listOf("2026-12-09T09:00:00Z", "2026-12-09T09:55:00Z", null), g[0].second.map { it.since })
    }

    @Test fun waitedMinutes() {
        assertEquals(10L, waitedMinutes("2026-12-09T09:50:00Z", now))
        assertEquals(0L, waitedMinutes("2026-12-09T10:05:00Z", now))
        assertNull(waitedMinutes(null, now))
        assertNull(waitedMinutes("nope", now))
    }

    @Test fun badge() {
        assertNull(needsMeBadge(null))
        assertNull(needsMeBadge(parse("""{"items":[${item("done", null)}]}""")))
        assertEquals("2", needsMeBadge(parse("""{"items":[${item("waiting", null)},${item("stuck", null)},${item("long", null)}]}""")))
        assertEquals("?", needsMeBadge(parse("""{"stale":true,"items":[]}""")))
    }

    @Test fun staleLine() {
        assertNull(needsMeStaleLine(parse("""{"stale":false,"items":[]}"""), now))
        assertEquals("收集器停了（15 分鐘沒更新）", needsMeStaleLine(parse("""{"stale":true,"updatedAt":"2026-12-09T09:45:00Z","items":[]}"""), now))
        assertEquals("收集器停了", needsMeStaleLine(parse("""{"stale":true,"items":[]}"""), now))
    }

    @Test fun locatesSurfaceByUuidNotRef() {
        val ws = listOf(
            app.cmuxpocket.protocol.WorkspaceInfo(id = "workspace:1", name = "A", surfaces = listOf(
                app.cmuxpocket.protocol.SurfaceInfo(id = "surface:3", surfaceUuid = "UUID-3"),
            )),
        )
        assertEquals("workspace:1" to "surface:3", locateNeedsMeSurface(ws, "UUID-3"))
        assertNull(locateNeedsMeSurface(ws, "surface:3"))
        assertNull(locateNeedsMeSurface(ws, "UUID-9"))
    }
}
