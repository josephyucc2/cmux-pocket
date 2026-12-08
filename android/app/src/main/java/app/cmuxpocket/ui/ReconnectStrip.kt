package app.cmuxpocket.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.chat.ui.ChatColors
import kotlinx.coroutines.delay

internal fun secondsUntil(retryAtNanos: Long, nowNanos: Long): Long =
    ((retryAtNanos - nowNanos + 999_999_999) / 1_000_000_000).coerceAtLeast(0)

/** Thin overlay under the top bar while the connection is down; an overlay so the conversation does not move. */
@Composable
fun ReconnectStrip(state: ReconnectState?, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf(false) }
    val down = state != null
    LaunchedEffect(down) {
        if (down) delay(800) // a recovery this quick is not worth a flash
        shown = down
    }
    if (!shown || state == null) return
    val retryAt = state.retryAtNanos
    var now by remember(retryAt) { mutableLongStateOf(System.nanoTime()) }
    LaunchedEffect(retryAt) {
        while (retryAt != null && now < retryAt) {
            delay(500)
            now = System.nanoTime()
        }
    }
    val lead = if (state.authRejected) "Token 被拒絕" else "連線中斷"
    val wait = if (retryAt == null) "" else "（${secondsUntil(retryAt, now)} 秒後重試）"
    Row(
        modifier
            .widthIn(max = 480.dp)
            .fillMaxWidth()
            .background(ChatColors.composer)
            .clickable(enabled = retryAt != null, role = Role.Button, onClick = onRetry)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("$lead，重新連線中…$wait", color = ChatColors.amber, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        if (retryAt != null) {
            Text("立即重試", color = ChatColors.clayText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
