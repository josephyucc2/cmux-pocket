package app.cmuxpocket.usage

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Pure parsing / formatting for the `usage.accounts` RPC (no Android types). */
data class UsageWindow(val pct: Double, val resetsAt: String?)
data class UsageScoped(val name: String, val window: UsageWindow)
data class UsageAccount(
    val alias: String,
    val email: String?,
    val source: String,
    val note: String?,
    val fiveHour: UsageWindow?,
    val sevenDay: UsageWindow?,
    val scoped: List<UsageScoped>,
    val at: Double? = null,
    val plan: String? = null,
)
data class UsageData(val accounts: List<UsageAccount>, val burnUntil: String?, val error: String? = null)

enum class UsageLevel { CALM, WARN, CRIT }

/** Thresholds use the raw percent. */
fun usageLevel(pct: Double): UsageLevel = when {
    pct >= 95.0 -> UsageLevel.CRIT
    pct >= 80.0 -> UsageLevel.WARN
    else -> UsageLevel.CALM
}

/** Floor, so 79.9 never shows as "80%" next to a calm bar. */
fun pctText(pct: Double): String = "${Math.floor(pct).toLong()}%"

fun barFraction(pct: Double): Float = (pct / 100.0).coerceIn(0.0, 1.0).toFloat()

private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

private fun window(e: JsonElement?): UsageWindow? {
    val o = e.obj() ?: return null
    val pct = o["pct"].num() ?: return null
    return UsageWindow(pct, o["resets_at"].str())
}

fun parseUsage(root: JsonElement): UsageData {
    val o = root.obj()
    val accounts = (o?.get("accounts") as? JsonArray).orEmpty().mapNotNull { a ->
        val ao = a.obj() ?: return@mapNotNull null
        UsageAccount(
            alias = ao["alias"].str().orEmpty(),
            email = ao["email"].str(),
            source = ao["source"].str().orEmpty(),
            note = ao["note"].str(),
            fiveHour = window(ao["five_hour"]),
            sevenDay = window(ao["seven_day"]),
            at = ao["at"].num(),
            plan = ao["plan"].str(),
            scoped = (ao["scoped"] as? JsonArray).orEmpty().mapNotNull { s ->
                val name = s.obj()?.get("name").str() ?: return@mapNotNull null
                window(s)?.let { UsageScoped(name, it) }
            },
        )
    }
    return UsageData(accounts, o?.get("burn_until").str(), o?.get("error").str())
}

fun parseInstant(iso: String?): Instant? =
    if (iso.isNullOrBlank()) null else runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()

private val MD_HM = DateTimeFormatter.ofPattern("MM/dd HH:mm")

/** "12/08 23:00" in [zone]; null when the date is missing or unparsable. */
fun localTime(iso: String?, zone: ZoneId): String? = parseInstant(iso)?.let { MD_HM.format(it.atZone(zone)) }

/** "2h02m" until [resetsAt]; null once it has passed. */
fun remainingText(resetsAt: Instant, now: Instant): String? {
    if (!resetsAt.isAfter(now)) return null
    val mins = Duration.between(now, resetsAt).toMinutes()
    return when {
        mins >= 24 * 60 -> "${mins / 1440}d${mins % 1440 / 60}h"
        mins >= 60 -> "${mins / 60}h${"%02d".format(mins % 60)}m"
        else -> "${mins}m"
    }
}

/** Aliases of the other accounts that share this account's email (case-insensitive, blanks ignored). */
fun sameLoginAliases(all: List<UsageAccount>, a: UsageAccount): List<String> {
    val e = a.email?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyList()
    return all.filter { it !== a && it.email?.trim()?.lowercase() == e }.map { it.alias }
}

/** callRpc reports gateway errors as `RPC Error: {"code":..,"message":".."}`; show only the message. */
fun errorText(raw: String): String =
    runCatching { Json.parseToJsonElement(raw.removePrefix("RPC Error: ")).obj()?.get("message").str() }.getOrNull() ?: raw

/** "5 分" / "2 小時" / "3 天" since [at] (epoch seconds); null when missing or non-positive; future counts as 0. */
fun agoText(at: Double?, now: Instant): String? {
    if (at == null || at <= 0) return null
    val mins = maxOf(0L, Duration.between(Instant.ofEpochMilli((at * 1000).toLong()), now).toMinutes())
    return when {
        mins < 60 -> "$mins 分"
        mins < 24 * 60 -> "${mins / 60} 小時"
        else -> "${mins / 1440} 天"
    }
}
