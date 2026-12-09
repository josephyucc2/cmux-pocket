package app.cmuxpocket.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.cmuxpocket.R
import app.cmuxpocket.chat.ui.ChatColors
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsageSheet(connected: Boolean, fetch: suspend (fresh: Boolean) -> JsonElement, onDismiss: () -> Unit) {
    var data by remember { mutableStateOf<UsageData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadedAt by remember { mutableStateOf(Instant.now()) }
    val mutex = remember { Mutex() }
    val scope = rememberCoroutineScope()
    val currentFetch by rememberUpdatedState(fetch)
    // One request at a time: a slow poll cannot land after a newer fresh result.
    suspend fun load(fresh: Boolean) = mutex.withLock {
        loading = true
        try {
            data = parseUsage(currentFetch(fresh))
            loadedAt = Instant.now()
            error = data?.error
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = errorText(e.message ?: e.toString())
        } finally {
            loading = false
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(connected) {
        if (!connected) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                load(false)
                delay(60_000)
            }
        }
    }
    val zone = remember { ZoneId.systemDefault() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = ChatColors.bg,
        contentColor = ChatColors.ink,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 6.dp).width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(ChatColors.composerLine))
        },
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.usage_title), color = ChatColors.ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Box(
                    Modifier.size(48.dp).clickable(enabled = !loading && connected, role = Role.Button) { scope.launch { load(true) } },
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), color = ChatColors.clayText, strokeWidth = 2.dp)
                    else Icon(Icons.Default.Refresh, stringResource(R.string.usage_refresh), tint = ChatColors.ink2, modifier = Modifier.size(20.dp))
                }
            }
            data?.let { d ->
                localTime(d.burnUntil, zone)?.let { Text(stringResource(R.string.usage_burn_until, it), color = ChatColors.amber, fontSize = 14.sp, modifier = Modifier.padding(bottom = 8.dp)) }
                if (d.accounts.isEmpty()) Text(stringResource(R.string.usage_empty), color = ChatColors.ink2, fontSize = 14.sp)
                d.accounts.forEach { AccountCard(d.accounts, it, zone, loadedAt) }
            }
            error?.let { Text(it, color = ChatColors.clayText, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp)) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun AccountCard(all: List<UsageAccount>, a: UsageAccount, zone: ZoneId, now: Instant) {
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(shape).background(ChatColors.composer).border(1.dp, ChatColors.composerLine, shape).padding(12.dp)) {
        Text(a.alias, color = ChatColors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        a.email?.takeIf { it.isNotBlank() }?.let { Text(it, color = ChatColors.ink2, fontSize = 12.sp) }
        a.plan?.takeIf { it.isNotBlank() }?.let { Text(it, color = ChatColors.ink2, fontSize = 12.sp) }
        if (a.source == "session") agoText(a.at, now)?.let { Text(stringResource(R.string.usage_data_ago, it), color = ChatColors.ink3, fontSize = 12.sp) }
        sameLoginAliases(all, a).takeIf { it.isNotEmpty() }?.let { Text(stringResource(R.string.usage_same_login, it.joinToString("、")), color = ChatColors.amber, fontSize = 12.sp) }
        when (a.source) {
            "stale" -> R.string.usage_stale
            "none" -> R.string.usage_none
            else -> null
        }?.let { Text(stringResource(it), color = ChatColors.clayText, fontSize = 13.sp) }
        a.note?.takeIf { it.isNotBlank() }?.let { Text(it, color = ChatColors.ink3, fontSize = 12.sp) }
        a.fiveHour?.let { UsageBar(stringResource(R.string.usage_five_hour), it, zone, now) }
        a.sevenDay?.let { UsageBar(stringResource(R.string.usage_seven_day), it, zone, now) }
        a.scoped.forEach { UsageBar(it.name, it.window, zone, now) }
    }
}

@Composable
private fun UsageBar(label: String, window: UsageWindow, zone: ZoneId, now: Instant) {
    val color = when (usageLevel(window.pct)) {
        UsageLevel.CRIT -> ChatColors.red
        UsageLevel.WARN -> ChatColors.clay
        UsageLevel.CALM -> ChatColors.ink2
    }
    Column(Modifier.padding(top = 8.dp)) {
        Row {
            Text(label, color = ChatColors.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(pctText(window.pct), color = ChatColors.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        LinearProgressIndicator(
            progress = { barFraction(window.pct) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = color, trackColor = ChatColors.chip,
        )
        val resetsAt = parseInstant(window.resetsAt) ?: return@Column
        val time = localTime(window.resetsAt, zone).orEmpty()
        val left = remainingText(resetsAt, now)
        Text(
            if (left == null) stringResource(R.string.usage_reset_done, time) else stringResource(R.string.usage_reset, time, left),
            color = ChatColors.ink3, fontSize = 12.sp,
        )
    }
}
