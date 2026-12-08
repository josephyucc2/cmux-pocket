package app.cmuxpocket.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import app.cmuxpocket.R

/** The chat tab is dark only and does not follow the app theme (design mock CSS variables). */
object ChatColors {
    val bg = Color(0xFF262624)
    val well = Color(0xFF1F1E1D)
    val card = Color(0xFF30302E)
    val bubble = Color(0xFF3A3936)
    val line = Color(0xFF45443F)
    val ink = Color(0xFFF2EEE3)
    val muted = Color(0xFFB5AFA3)
    val clay = Color(0xFFD97757)
    val clayText = Color(0xFFE8997A)
    val onClay = Color(0xFF1F1E1D)
    val ok = Color(0xFF7FB887)
    val amber = Color(0xFFFFC857)
    val waitBg = Color(0xFF4A3420)
    val waitLine = Color(0xFF7A5A2E)
    val waitInk = Color(0xFFFBE3C0)
}

internal fun copyText(context: Context, text: String, @StringRes toast: Int = R.string.chat_copied) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("chat", text))
    Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
}

/** Only http(s) links are opened; anything else (intent:, file:, ...) is ignored on purpose. */
internal fun openWebLink(context: Context, url: String) {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
