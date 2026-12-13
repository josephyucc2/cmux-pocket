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

/** The chat tab is dark only and does not follow the app theme. Neutrals and clay are sampled from the Claude Android app. */
object ChatColors {
    val bg = Color(0xFF151515)
    /** User message: darker than [bg]. */
    val bubble = Color(0xFF0D0D0D)
    /** Raised surfaces: input box, code blocks, cards. */
    val composer = Color(0xFF20201E)
    /** Faint frame of the "/" menu. */
    val menuLine = Color(0xFF373735)
    val composerLine = Color(0xFF3D3C3A)
    /** Round buttons, menus, badges, inline code. */
    val chip = Color(0xFF313131)
    val onChip = Color(0xFFF0EFEB)
    val ink = Color(0xFFF9F9F7)
    /** Secondary text and icons. */
    val ink2 = Color(0xFFC2C2B6)
    /** Faint text: tool / thinking lines, placeholder, chevrons. */
    val ink3 = Color(0xFF98958E)
    val clay = Color(0xFFC96442)
    val onClay = Color.White
    /** Lighter than [clay], which is below 4.5:1 as small text on [composer]. */
    val clayText = Color(0xFFD97757)
    /** Selected permission mode, working ring. */
    val blue = Color(0xFF65A3EE)
    val purple = Color(0xFF9642FF)
    val green = Color(0xFF3D9784)
    val red = Color(0xFFC7403D)
    // Not in the Claude screenshot: state colours, toned down to sit with the neutrals.
    val ok = Color(0xFF8DAA8A)
    val amber = Color(0xFFD9B36C)
    val onAmber = bg
    val waitBg = Color(0xFF2A241A)
    val waitLine = Color(0xFF574A33)
    val waitInk = Color(0xFFECE3D0)
    // Diff rows: dark tints under the text, brighter marks for the − / + gutter and the +N −M counts.
    val diffAddBg = Color(0xFF1C3326)
    val diffDelBg = Color(0xFF3D1E1D)
    val diffAddInk = Color(0xFF7EC497)
    val diffDelInk = Color(0xFFE88A85)
    // Bottom sheet (Sessions & Surfaces), sampled from the Claude app's model picker sheet.
    val sheet = Color(0xFF131313)
    val sheetRow = Color(0xFF1E1E1E)
    /** Selected sheet row: Claude marks selection with blue text, not a coloured frame. */
    val sheetRowSelected = Color(0xFF2A2A2A)
    val sheetHandle = Color(0xFF333333)
    val sheetCircle = Color(0xFF353535)
    val sheetScrim = Color(0x990C0C0C)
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
