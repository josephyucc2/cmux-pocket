package app.cmuxpocket

import app.cmuxpocket.artifacts.*
import java.time.Instant
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactsLogicTest {
    private fun parse(s: String) = parseArtifacts(Json.parseToJsonElement(s))

    private val a = "https://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p"
    private val b = "https://claude.ai/artifact/WorkerArtifact00000001"

    @Test fun parsesAndKeepsPinOrder() {
        val state = parse(
            """{"artifacts":[{"url":"$a","title":"共編 UX 提案","updated_at":"2026-11-28T23:40:44Z","source":"main","pinned":true},
                {"url":"$b","title":"worker 產的報告","source":"worker","pinned":true},
                {"url":"javascript:alert(1)","title":"x"}, 3],
                "pins":["$b","$a"],"scanning":true,"indexed_at":null}""",
        )!!
        assertEquals(listOf(a, b), state.items.map { it.url })
        assertEquals("worker", state.items[1].source)
        assertEquals(listOf(b, a), state.pinnedItems.map { it.url })
        assertTrue(state.scanning)
        assertNull(parse("[1]"))
        assertNull(parse("{}"))
    }

    @Test fun urlRule() {
        assertTrue(isArtifactUrl(a))
        listOf(
            "http://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p",
            "https://claude.ai.evil.com/artifact/TvHjfGudSVj9Kzh58uZn5p",
            "https://claudexai/artifact/TvHjfGudSVj9Kzh58uZn5p",
            "$a?x=1", "$a\n", "https://claude.ai/artifact/short", "intent://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p",
        ).forEach { assertFalse(it, isArtifactUrl(it)) }
    }

    @Test fun filtersByTitleIgnoringCase() {
        val items = listOf(Artifact(a, "共編 UX 提案", null, "main", false), Artifact(b, "Report", null, "worker", false))
        assertEquals(listOf(a), filterArtifacts(items, " ux ").map { it.url })
        assertEquals(2, filterArtifacts(items, "").size)
        assertTrue(filterArtifacts(items, "claude.ai").isEmpty())
    }

    @Test fun relativeTimes() {
        val now = Instant.parse("2026-11-29T00:00:00Z").toEpochMilli()
        assertEquals("剛剛", relativeTime("2026-11-29T00:05:00Z", now))
        assertEquals("19 分鐘前", relativeTime("2026-11-28T23:40:44Z", now))
        assertEquals("2 小時前", relativeTime("2026-11-28T22:00:00Z", now))
        assertEquals("3 天前", relativeTime("2026-11-26T00:00:00Z", now))
        assertNull(relativeTime("nope", now))
        assertNull(relativeTime(null, now))
    }

    @Test fun errorTexts() {
        assertEquals("電腦端 Gateway 版本太舊，請先更新", artifactsErrorText("""RPC Error: {"code":-32601,"message":"x"}"""))
        assertEquals("釘選已滿（上限 100 個）", artifactsErrorText("""RPC Error: {"code":-32602,"message":"too many pins"}"""))
        assertEquals("無法讀取 Artifact", artifactsErrorText(null))
    }
}
