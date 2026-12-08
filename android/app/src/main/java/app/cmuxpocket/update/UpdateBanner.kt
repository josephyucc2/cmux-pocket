package app.cmuxpocket.update

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.chat.ui.ChatColors
import app.cmuxpocket.ui.CmuxTheme

private fun mb(b: Long) = "%.1f".format(b / 1048576.0)

/** One-line description + tap action for the current state; null = nothing to show. */
private fun describe(s: UpdateState): String? = when (s) {
    is UpdateState.Available -> "有新版本 v${s.info.versionName} ›"
    is UpdateState.Downloading ->
        "下載中 ${(s.bytes * 100 / s.info.size)}%（${mb(s.bytes)} / ${mb(s.info.size)} MB）"
    is UpdateState.Interrupted -> "下載中斷（${mb(s.bytes)} MB）點此繼續 ›"
    is UpdateState.NeedPermission -> "請允許安裝未知應用程式，返回後自動安裝"
    is UpdateState.Installing -> "安裝中…"
    is UpdateState.Failed -> s.message
    else -> null
}

private fun act(m: UpdateManager, s: UpdateState) {
    when (s) {
        is UpdateState.Available -> m.download(s.info)
        is UpdateState.Interrupted -> m.download(s.info)
        is UpdateState.Failed -> s.info?.let { m.download(it) }
        is UpdateState.NeedPermission -> m.onResumed()
        else -> Unit
    }
}

@Composable
fun UpdateBanner(manager: UpdateManager, modifier: Modifier = Modifier) {
    val state by manager.state.collectAsState()
    val dismissed by manager.bannerDismissed.collectAsState()
    // An idle "available" banner can be dismissed; progress / errors always show.
    if (dismissed && state is UpdateState.Available) return
    val text = describe(state) ?: return
    val busy = state is UpdateState.Downloading
    Row(
        modifier = modifier
            .widthIn(max = 320.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(ChatColors.composer)
            .border(1.dp, ChatColors.composerLine, RoundedCornerShape(18.dp))
            .clickable(enabled = !busy) { act(manager, state) }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text, color = if (state is UpdateState.Failed) ChatColors.amber else ChatColors.clayText,
            fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        if (busy || state is UpdateState.Interrupted) {
            Text("　取消", color = ChatColors.ink2, fontSize = 12.sp,
                modifier = Modifier.clickable { manager.cancel() })
        } else if (state is UpdateState.Available) {
            Text("　✕", color = ChatColors.ink2, fontSize = 12.sp,
                modifier = Modifier.clickable { manager.dismissBanner() })
        }
    }
}

/** Settings row 「檢查更新」 for gateway-delivered updates (separate from the GitHub release check). */
@Composable
fun GatewayUpdateRow(manager: UpdateManager) {
    val theme = CmuxTheme.colors
    val state by manager.state.collectAsState()
    val summary = when (state) {
        is UpdateState.Checking -> "檢查中…"
        is UpdateState.UpToDate -> "已是最新版本"
        is UpdateState.Idle -> "從 gateway 檢查"
        else -> describe(state) ?: ""
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(theme.cardBg)
            .clickable(enabled = state !is UpdateState.Checking && state !is UpdateState.Downloading) {
                if (state is UpdateState.Idle || state is UpdateState.UpToDate ||
                    (state as? UpdateState.Failed)?.info == null) manager.manualCheck()
                else act(manager, state)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("檢查更新", fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = theme.onContainer)
            Text(summary, fontSize = 11.5.sp, color = theme.onContainerMuted)
        }
    }
}
