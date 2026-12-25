package app.cmuxpocket

/**
 * One system-notification kind: its own IMPORTANCE_HIGH channel (heads-up) and on/off switch in Settings.
 * [category] is the needs-me board category; null for agent completions.
 */
enum class NotifKind(
    val channelId: String,
    val prefKey: String,
    val defaultOn: Boolean,
    val category: String?,
    val labelRes: Int,
) {
    COMPLETION("notif-completion", "notif_kind_completion", true, null, R.string.notif_kind_completion),
    WAITING("notif-waiting", "notif_kind_waiting", true, "waiting", R.string.notif_kind_waiting),
    STUCK("notif-stuck", "notif_kind_stuck", true, "stuck", R.string.notif_kind_stuck),
    LONG("notif-long", "notif_kind_long", false, "long", R.string.notif_kind_long);

    companion object {
        /** Retired channels, deleted on start: the two from before the per-kind split, and the removed "done" kind. */
        val legacyChannelIds = listOf("agent-completions", "needs-me-alerts", "notif-done")

        fun ofCategory(category: String?): NotifKind? = entries.firstOrNull { it.category != null && it.category == category }
    }
}

/** The kind a needs-me item of [category] is posted as, or null when that kind is off or the category unknown. */
fun needsMeNotifKind(category: String?, enabled: (NotifKind) -> Boolean): NotifKind? =
    NotifKind.ofCategory(category)?.takeIf(enabled)
