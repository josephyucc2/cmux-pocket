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
            """{"stale":false,"items":[${item("long", null)},${item("bogus", null)},${item("done", null)},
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

    private fun alert(s: String) = parseNeedsMeAlert(Json.parseToJsonElement(s))

    @Test fun parsesAlertFreshAndLive() {
        val a = alert("""{"fresh":[${item("waiting", "2026-12-09T09:50:00Z", ",\"key\":\"s|waiting|t\"")},
            ${item("stuck", null)}, 7],"live":["s|waiting|t","w|stuck|u",3]}""")!!
        assertEquals(1, a.fresh.size) // no key / not an object -> skipped
        assertEquals("s|waiting|t", a.fresh[0].first)
        assertEquals("waiting", a.fresh[0].second.category)
        assertEquals(setOf("s|waiting|t", "w|stuck|u"), a.live)
    }

    @Test fun alertMalformedIsNullOrEmpty() {
        assertNull(parseNeedsMeAlert(null))
        assertNull(alert("[1]"))
        val a = alert("{}")!!
        assertTrue(a.fresh.isEmpty() && a.live.isEmpty())
    }

    @Test fun alertTitleAndBody() {
        val it1 = parse("""{"items":[{"category":"waiting","label":"等你回覆","workspace":{"id":"w","title":"Coedit"},"surface":{"id":"s","title":"TigerDragon"},"summary":"要不要繼續"}]}""").items[0]
        assertEquals("等你回覆 · Coedit / TigerDragon", needsMeAlertTitle(it1))
        assertEquals("已等 3 分\n要不要繼續", needsMeAlertBody(it1, "已等 3 分"))
        assertEquals("要不要繼續", needsMeAlertBody(it1, null)) // missing since
        val w = parse("""{"items":[{"category":"stuck","label":"卡住","workspace":{"id":null,"title":"W"},"surface":{"id":null,"title":""},"kind":"worker","cwd":"/tmp/x","summary":""}]}""").items[0]
        assertEquals("卡住 · W", needsMeAlertTitle(w))
        assertEquals("已等 1 分\n/tmp/x", needsMeAlertBody(w, "已等 1 分"))
    }

    @Test fun keysToCancel() {
        assertEquals(setOf("a"), needsMeKeysToCancel(setOf("a", "b"), setOf("b", "c")))
        assertTrue(needsMeKeysToCancel(emptySet(), setOf("b")).isEmpty())
    }
}
