package app.cmuxpocket

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.os.Build
import app.cmuxpocket.needsme.NeedsMeItem
import app.cmuxpocket.needsme.needsMeAlertBody
import app.cmuxpocket.needsme.needsMeAlertTitle
import app.cmuxpocket.needsme.waitedMinutes

/** System notifications for `needsMe.alert` (waiting / stuck); only used while the app is not in the foreground. */
object NeedsMeAlertNotifications {
    private const val channelId = "needs-me-alerts"
    private const val tag = "needs-me"

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            channelId,
            context.getString(R.string.notif_alert_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = context.getString(R.string.notif_alert_channel_desc) }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun idOf(key: String) = key.hashCode() and Int.MAX_VALUE

    fun cancel(context: Context, key: String) =
        NotificationManagerCompat.from(context).cancel(tag, idOf(key))

    /** [target] = (workspaceId, surfaceRef) to open on tap; null just opens the app. */
    fun show(context: Context, key: String, item: NeedsMeItem, target: Pair<String, String>?): NotificationDelivery {
        createChannel(context)
        AgentCompletionNotifications.blockedReason(context, channelId)?.let { return it }
        val id = idOf(key)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            target?.let {
                putExtra(AgentCompletionNotifications.extraWorkspaceId, it.first)
                putExtra(AgentCompletionNotifications.extraSurfaceId, it.second)
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val waited = waitedMinutes(item.since, System.currentTimeMillis())
            ?.let { context.getString(R.string.notif_alert_waited, it) }
        val title = needsMeAlertTitle(item)
        val text = needsMeAlertBody(item, waited)
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text).setBigContentTitle(title))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(tag, id, notification)
            NotificationDelivery.DELIVERED
        } catch (error: SecurityException) {
            NotificationDelivery.PERMISSION_DENIED
        }
    }
}
