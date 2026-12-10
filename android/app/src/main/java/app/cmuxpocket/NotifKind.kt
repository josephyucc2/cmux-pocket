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
    DONE("notif-done", "notif_kind_done", false, "done", R.string.notif_kind_done),
    LONG("notif-long", "notif_kind_long", false, "long", R.string.notif_kind_long);

    companion object {
        /** Channels from before the per-kind split; Android forbids raising their importance, so they are deleted. */
        val legacyChannelIds = listOf("agent-completions", "needs-me-alerts")

        fun ofCategory(category: String?): NotifKind? = entries.firstOrNull { it.category != null && it.category == category }
    }
}

/** The kind a needs-me item of [category] is posted as, or null when that kind is off or the category unknown. */
fun needsMeNotifKind(category: String?, enabled: (NotifKind) -> Boolean): NotifKind? =
    NotifKind.ofCategory(category)?.takeIf(enabled)
