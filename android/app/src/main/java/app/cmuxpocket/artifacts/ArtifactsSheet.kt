package app.cmuxpocket.artifacts

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.cmuxpocket.chat.ui.ChatColors
import kotlinx.coroutines.delay

/** Opens the artifact page in the browser; claude.ai cannot be embedded. */
fun openArtifact(context: Context, url: String) {
    if (!isArtifactUrl(url)) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "這支手機沒有可以開啟網頁的 App", Toast.LENGTH_SHORT).show()
    }
}

/** The 「Artifact」 entry with the pinned quick-access rows under it (drawer and landscape sidebar). */
@Composable
fun ArtifactQuickAccess(
    pinned: List<Artifact>,
    onOpenList: () -> Unit,
    onOpen: (String) -> Unit,
    rowColor: Color,
    textColor: Color,
    fontSize: Int = 14,
) {
    @Composable
    fun row(text: String, bold: Boolean, onClick: () -> Unit) = Box(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(rowColor)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, color = textColor, fontSize = fontSize.sp, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        row("Artifact", true, onOpenList)
        // About five rows, then it scrolls, so many pins do not push the workspace list away.
        Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            pinned.forEach { a -> row("★ ${a.title}", false) { onOpen(a.url) } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtifactsSheet(
    state: ArtifactsState?,
    error: String?,
    connected: Boolean,
    load: suspend () -> Unit,
    onPin: (Artifact) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var query by remember { mutableStateOf("") }
    val current by rememberUpdatedState(state)
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(connected) {
        if (!connected) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // The gateway is still building its index while `scanning`.
            do {
                load()
                delay(2_000)
            } while (current?.scanning == true)
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ChatColors.sheet,
        contentColor = ChatColors.ink,
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("Artifact", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ChatColors.ink)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜尋標題") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
            val note = when {
                !connected -> "未連線"
                error != null -> error
                state == null -> "讀取中…"
                state.scanning -> "建立索引中…"
                state.items.isEmpty() -> "還沒有 Artifact"
                else -> null
            }
            note?.let { Text(it, fontSize = 13.sp, color = ChatColors.ink3, modifier = Modifier.padding(bottom = 8.dp)) }
            val shown = filterArtifacts(state?.items.orEmpty(), query)
            if (shown.isEmpty() && !state?.items.isNullOrEmpty()) Text("找不到符合的標題", fontSize = 13.sp, color = ChatColors.ink3)
            val now = System.currentTimeMillis()
            LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.url }) { a ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ChatColors.sheetRow),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier.weight(1f).heightIn(min = 56.dp)
                                .clickable(role = Role.Button) { openArtifact(context, a.url) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(a.title, fontSize = 14.sp, color = ChatColors.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val meta = listOfNotNull(relativeTime(a.updatedAt, now), if (a.source == "worker") "worker 帳號" else null)
                            if (meta.isNotEmpty()) Text(meta.joinToString(" · "), fontSize = 12.sp, color = ChatColors.ink3)
                        }
                        IconButton(
                            onClick = { onPin(a) },
                            enabled = connected,
                            modifier = Modifier.size(48.dp).semantics { contentDescription = if (a.pinned) "取消釘選" else "釘選" },
                        ) {
                            Text(if (a.pinned) "★" else "☆", fontSize = 22.sp, color = if (a.pinned) ChatColors.amber else ChatColors.ink3)
                        }
                    }
                }
            }
        }
    }
}
