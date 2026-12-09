package app.cmuxpocket

import app.cmuxpocket.usage.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class UsageLogicTest {
    private val utc = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-08T13:00:00Z")

    @Test fun levels() {
        assertEquals(UsageLevel.CALM, usageLevel(79.9))
        assertEquals(UsageLevel.WARN, usageLevel(80.0))
        assertEquals(UsageLevel.WARN, usageLevel(94.9))
        assertEquals(UsageLevel.CRIT, usageLevel(95.0))
        assertEquals("79%", pctText(79.9))
        assertEquals(1f, barFraction(130.0))
        assertEquals(0f, barFraction(-3.0))
    }

    @Test fun remaining() {
        fun r(s: String) = remainingText(Instant.parse(s), now)
        assertEquals("2h02m", r("2026-12-08T15:02:30Z"))
        assertEquals("3d4h", r("2026-12-11T17:00:00Z"))
        assertEquals("45m", r("2026-12-08T13:45:00Z"))
        assertNull(r("2026-12-08T12:00:00Z"))
        assertNull(r("2026-12-08T13:00:00Z"))
    }

    @Test fun localTimes() {
        val taipei = ZoneId.of("Asia/Taipei")
        assertEquals("12/08 23:00", localTime("2026-12-08T15:00:00.167124+00:00", taipei))
        assertEquals("12/11 06:00", localTime("2026-12-11T06:00:00+08:00", taipei))
        assertNull(localTime("garbage", utc))
        assertNull(localTime(null, utc))
    }

    @Test fun parseAndSameLogin() {
        val d = parseUsage(Json.parseToJsonElement("""{"accounts":[
          {"alias":"a","email":"X@y.com","source":"stale","note":"old","five_hour":{"pct":81.5,"resets_at":null},"scoped":[{"name":"Opus","pct":10}]},
          {"alias":"b","email":" x@Y.com ","source":"live","seven_day":{"pct":3}},
          {"alias":"c","email":"","source":"none"},{"alias":"d","email":null,"source":"none"},"bad"],"burn_until":null}"""))
        assertEquals(4, d.accounts.size)
        val a = d.accounts[0]
        assertEquals("stale", a.source)
        assertEquals("old", a.note)
        assertEquals(UsageWindow(81.5, null), a.fiveHour)
        assertNull(a.sevenDay)
        assertEquals(listOf(UsageScoped("Opus", UsageWindow(10.0, null))), a.scoped)
        assertNull(d.accounts[1].fiveHour)
        assertTrue(d.accounts[1].scoped.isEmpty())
        assertEquals(listOf("b"), sameLoginAliases(d.accounts, a))
        assertTrue(sameLoginAliases(d.accounts, d.accounts[2]).isEmpty())
        assertTrue(sameLoginAliases(d.accounts, d.accounts[3]).isEmpty())
        assertNull(d.burnUntil)
    }

    @Test fun emptyOrWrongShape() {
        assertTrue(parseUsage(Json.parseToJsonElement("{}")).accounts.isEmpty())
        assertTrue(parseUsage(Json.parseToJsonElement("[1]")).accounts.isEmpty())
    }

    @Test fun errors() {
        assertEquals("找不到 claude-quota", errorText("""RPC Error: {"code":-32000,"message":"找不到 claude-quota"}"""))
        assertEquals("Gateway disconnected", errorText("Gateway disconnected"))
        assertEquals("RPC Error: null", errorText("RPC Error: null"))
    }

    @Test fun codexCardAndError() {
        val d = parseUsage(Json.parseToJsonElement("""{"accounts":[
          {"alias":"codex","source":"session","at":1796859148.3,"plan":"team","five_hour":{"pct":5.0,"resets_at":"2026-12-10T03:28:34+00:00"},"seven_day":{"pct":100.0,"resets_at":"2026-12-12T00:00:00+00:00"},"scoped":[]},
          {"alias":"b","source":"live"}],"error":"boom"}"""))
        val c = d.accounts[0]
        assertEquals(1796859148.3, c.at!!, 0.0)
        assertEquals("team", c.plan)
        assertEquals(5.0, c.fiveHour!!.pct, 0.0)
        assertEquals(100.0, c.sevenDay!!.pct, 0.0)
        assertEquals("boom", d.error)
        assertNull(d.accounts[1].at)
        assertNull(d.accounts[1].plan)
        assertNull(parseUsage(Json.parseToJsonElement("""{"accounts":[]}""")).error)
    }

    @Test fun ago() {
        val t = now.epochSecond.toDouble()
        assertNull(agoText(null, now))
        assertNull(agoText(0.0, now))
        assertEquals("0 分", agoText(t, now))
        assertEquals("59 分", agoText(t - 59 * 60 - 30, now))
        assertEquals("2 小時", agoText(t - 2 * 3600 - 10, now))
        assertEquals("3 天", agoText(t - 3 * 86400 - 10, now))
        assertEquals("0 分", agoText(t + 600, now))
    }
}
