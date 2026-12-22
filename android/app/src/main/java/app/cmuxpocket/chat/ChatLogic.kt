package app.cmuxpocket.chat

import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.ui.SurfaceAgentStatus
import app.cmuxpocket.ui.agentStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val KNOWN_KINDS = setOf("user", "text", "thinking", "narration", "tool", "tool_result", "compactSummary")
/** Kinds that always make a row of their own. */
private val SINGLE_KINDS = setOf("user", "text", "narration", "compactSummary")

/** Dedupes by id keeping order; a repeated id replaces the earlier item in place. */
fun mergeChatItems(current: List<ChatItem>, incoming: List<ChatItem>, reset: Boolean): List<ChatItem> {
    val out = LinkedHashMap<String, ChatItem>()
    if (!reset) current.forEach { out[it.id] = it }
    incoming.forEach { out[it.id] = it }
    return out.values.toList()
}

// Tools whose results are content listings, not artifacts worth previewing.
private val LISTING_TOOLS = setOf("read", "grep", "glob", "ls")

fun buildChatRows(items: List<ChatItem>, status: SurfaceAgentStatus, pending: List<String>): List<ChatRow> {
    val known = items.filter { it.kind in KNOWN_KINDS }
    val results = known.filter { it.kind == "tool_result" && it.toolId != null }.associateBy { it.toolId }
    // A block is a single user/text/narration/summary item or a run of thinking/tool/tool_result items.
    val blocks = mutableListOf<MutableList<ChatItem>>()
    for (item in known) {
        val last = blocks.lastOrNull()
        if (item.kind in SINGLE_KINDS || last == null || last[0].kind in SINGLE_KINDS) blocks += mutableListOf(item) else last += item
    }
    val rows = mutableListOf<ChatRow>()
    blocks.forEachIndexed { index, group ->
        val block = group[0]
        if (block.kind == "compactSummary") {
            rows += ChatRow.Summary(block.id + "#summary", block.text.orEmpty(), block.timestamp)
            return@forEachIndexed
        }
        if (block.kind == "narration") {
            rows += ChatRow.Narration(block.id + "#narration", block.text.orEmpty())
            return@forEachIndexed
        }
        if (block.kind == "user" || block.kind == "text") {
            rows += if (block.kind == "user") userRow(block.id + "#user", block.text.orEmpty(), block.images.map(::chatImagePath))
            else ChatRow.Assistant(block.id + "#text", block.text.orEmpty(), cachedFilePaths(block.text.orEmpty(), 12, 3))
            return@forEachIndexed
        }
        val isLastSegment = index == blocks.lastIndex
        val thinking = group.filter { it.kind == "thinking" }
        if (thinking.isNotEmpty()) {
            val secs = thinking.mapNotNull { it.seconds }
            rows += ChatRow.Thinking(
                thinking[0].id + "#thinking",
                if (secs.isEmpty()) null else secs.sum(),
                thinking.mapNotNull { it.text?.takeIf { t -> t.isNotBlank() } }.joinToString("\n\n"),
            )
        }
        val toolItems = group.filter { it.kind == "tool" }
        if (toolItems.isEmpty()) return@forEachIndexed
        val tools = toolItems.map { item ->
            val result = results[item.toolId]
            val state = when {
                result != null -> if (result.ok) ChatToolState.DONE else ChatToolState.FAILED
                isLastSegment && status == SurfaceAgentStatus.WORKING -> ChatToolState.RUNNING
                isLastSegment && status == SurfaceAgentStatus.NEEDS_INPUT -> ChatToolState.WAITING
                else -> ChatToolState.STOPPED
            }
            ChatTool(item.toolId ?: item.id, item.name.orEmpty(), item.summary.orEmpty(), item.input.orEmpty(), state, result?.text, result?.lines ?: 0, item.diff)
        }
        // The newest tool keeps its own line until the segment ends, whatever its state: splitting on
        // "running" added and removed a line with every tool call and every status change.
        val split = isLastSegment && tools.size > 1
        val text = tools.filter { it.name.lowercase() !in LISTING_TOOLS }.mapNotNull { it.result }.joinToString("\n")
        // All files stay on the first row, so previews do not move when the newest tool is merged.
        rows += ChatRow.Tools(toolItems[0].id + "#tools", if (split) tools.dropLast(1) else tools, cachedFilePaths(text, 6, 2))
        if (split) rows += ChatRow.Tools(toolItems[0].id + "#last", listOf(tools.last()), emptyList())
    }
    pending.forEachIndexed { i, text -> rows += userRow("pending:$i", text, emptyList(), pending = true) }
    return rows
}

/**
 * Keys of the replies that end a turn: the last text before the next user message. In the latest turn
 * only once the agent has stopped; a pending message is queued, so it does not end the turn.
 */
fun finishedReplyKeys(rows: List<ChatRow>, status: SurfaceAgentStatus): Set<String> {
    val keys = mutableSetOf<String>()
    var last: String? = null
    for (row in rows) when {
        row is ChatRow.Assistant -> last = row.key
        row is ChatRow.User && !row.pending -> { last?.let(keys::add); last = null }
    }
    if (status == SurfaceAgentStatus.IDLE || status == SurfaceAgentStatus.DEAD) last?.let(keys::add)
    return keys
}

/**
 * Replies with space for the copy row: finished turns, and a reply nothing follows yet. Ignores the agent
 * status, which drops to unknown and back while Claude works; the next tool line takes the same 48dp.
 */
fun replyFooterKeys(rows: List<ChatRow>): Set<String> {
    val newest = rows.lastOrNull { it !is ChatRow.User || !it.pending }
    return finishedReplyKeys(rows, SurfaceAgentStatus.UNKNOWN) + setOfNotNull((newest as? ChatRow.Assistant)?.key)
}

private fun userRow(key: String, text: String, images: List<String>, pending: Boolean = false): ChatRow.User {
    val (clean, uploaded) = splitUploadImages(text)
    return ChatRow.User(key, clean, pending, (uploaded + images).distinct())
}

// Files the phone attached are sent as their absolute path in the uploads dir.
private val UPLOAD_PATH_RE = Regex("(?<=^|\\s)/\\S*/uploads/\\S+\\.[A-Za-z0-9]+(?=\\s|$)")
private val IMAGE_TAG_RE = Regex("\\[Image #\\d+]")

/** Moves uploaded image paths out of a prompt's text: (text without them, the paths). */
fun splitUploadImages(text: String): Pair<String, List<String>> {
    val paths = UPLOAD_PATH_RE.findAll(text).map { it.value }.filter(::isImagePath).toList()
    if (paths.isEmpty()) return text to paths
    val clean = UPLOAD_PATH_RE.replace(text) { if (isImagePath(it.value)) "" else it.value }
    return clean.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }.joinToString("\n").trim() to paths
}

/**
 * What a sent prompt and its transcript copy share: Claude Code swaps attached image paths for
 * `[Image #N]` plus an image block, so paths, those tags and all whitespace are dropped.
 */
fun normalizePrompt(text: String): String =
    UPLOAD_PATH_RE.replace(text, "").replace(IMAGE_TAG_RE, "").replace(Regex("\\s+"), "")

fun promptMatches(sent: String, seen: String): Boolean {
    val a = normalizePrompt(sent)
    val b = normalizePrompt(seen)
    if (a.isEmpty()) return true
    return b.isNotEmpty() && (a.contains(b) || b.contains(a))
}

/** [queued]: per pending prompt, whether it is really waiting rather than just not echoed yet. */
fun canSendNow(status: SurfaceAgentStatus, awaitingChoice: Boolean, queued: List<Boolean>): Boolean =
    status == SurfaceAgentStatus.WORKING && !awaitingChoice && queued.any { it }

const val CHAT_IMAGE_PREFIX = "chat-image:"

/** One string for an image in the transcript: read from [ChatImageRef.path] first, else by ref. */
fun chatImagePath(img: ChatImageRef) = CHAT_IMAGE_PREFIX + img.ref + "|" + img.path.orEmpty()

private val FILE_EXT = Regex("\\.(png|jpe?g|gif|webp|md)$", RegexOption.IGNORE_CASE)
private val URL_RE = Regex("[A-Za-z][A-Za-z0-9+.-]*://[^\\s)\\]>\"'`]*")
// Spaces are allowed inside backticks, quotes and markdown link targets.
private val QUOTED_RE = Regex("`([^`\\n]+)`|\"([^\"\\n]+)\"|'([^'\\n]+)'|\\]\\(([^)\\n]+)\\)")
private val TOKEN_RE = Regex("[^\\s,，。、；;:：（）()「」\"'`<>|\\[\\]！？!?{}《》【】“”‘’]+")
private val CJK_PREFIX = Regex("^[\\u3400-\\u9fff\\u3040-\\u30ff]+(?=[/~])")

private fun acceptPath(raw: String, bare: Boolean): String? {
    var t = raw.trim()
    if (bare) {
        t = t.replace(CJK_PREFIX, "").replace(Regex("^\\*+(?=[^*/.])"), "").replace(Regex("(?<=[^*/])\\*+$"), "")
    }
    t = t.replace(Regex(":\\d+(?::\\d+)?$"), "").trimEnd('.')
    if ('*' in t || "://" in t || !FILE_EXT.containsMatchIn(t)) return null
    return t.takeIf { it.substringAfterLast('/').substringBeforeLast('.').isNotEmpty() }
}

fun isImagePath(path: String) = path.startsWith(CHAT_IMAGE_PREFIX) || Regex("\\.(png|jpe?g|gif|webp)$", RegexOption.IGNORE_CASE).containsMatchIn(path)
fun isMarkdownPath(path: String) = path.endsWith(".md", ignoreCase = true)

private val LINE_SUFFIX = Regex(":\\d+(?::\\d+)?$")
// A file name with an extension: short, ASCII, at least one letter ("v1.2" is a version, not a file).
private val NAME_EXT = Regex("[^/]\\.(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{1,10}$")
private val ROOTED_DIR = Regex("^(~|/[^/\\s]+)/")
// TOKEN_RE with round and square brackets left in the word: they are legal in file names ("a(b).zip", "[id].tsx").
private val BRACKET_TOKEN_RE = Regex("[^\\s,，。、；;:：（）「」\"'`<>|！？!?{}《》【】“”‘’]+")
private val CJK_SUFFIX = Regex("^(.*\\.[A-Za-z0-9]{1,10})[\\u3400-\\u9fff\\u3040-\\u30ff]+$")
// A rooted path that starts right behind a bracket: the word around it is not one relative path.
private val INNER_ROOT = Regex("[(\\[]~?/")
// One-letter names that are prose; any other ("a.c") is a file unless a dot follows it ("i.e.").
private val ABBREVIATIONS = setOf("e.g", "i.e", "a.k.a", "n.b", "p.s", "a.m", "p.m", "v.s", "u.s", "u.k", "u.s.a")

/**
 * [raw] (a code span, a link target, a word) as a file path worth offering for download, without a trailing
 * `:line`: a path under `/` or `~/`, or anything ending in `name.ext`. Null for URLs, globs, commands, hidden
 * files and names without an extension (`feat/chat-tab` is a branch). The Gateway decides what is really readable.
 */
fun downloadablePath(raw: String): String? {
    val t = raw.trim().replace(LINE_SUFFIX, "").trimEnd('.')
    if (t.isEmpty() || t.endsWith("/") || t[0] in "-@" || t.any { it in "*:<>|\"`\$={}\n" }) return null
    // Spaces only inside a rooted path: "/Users/me/My File.zip" yes, "cd a/b.sh" and "/loop 5m" no.
    if (t.any(Char::isWhitespace) && !ROOTED_DIR.containsMatchIn(t)) return null
    val parts = t.split('/').filter { it.isNotEmpty() }
    // Hidden files and folders are never served.
    if (parts.any { it.startsWith('.') && it != "." && it != ".." }) return null
    val rooted = t.startsWith("/") || t.startsWith("~/")
    // "/clear" is a slash command, not a file in the root directory.
    return t.takeIf { if (rooted) parts.size > 1 || '.' in t else NAME_EXT.containsMatchIn(t) }
}

fun isDownloadablePath(raw: String) = downloadablePath(raw) != null

// "(see /tmp/a.zip)" leaves a bracket on the word that is not the path's, "/tmp/a(b).zip" has its own pair: only unpaired
// ones at the ends go. Returns how many went from the front, and what is left.
private fun stripUnpaired(word: String): Pair<Int, String> {
    var t = word
    var lead = 0
    while (t.isNotEmpty()) {
        val extra = t.count { it in ")]" } - t.count { it in "([" }
        t = when {
            extra > 0 && t.last() in ")]" -> t.dropLast(1)
            extra < 0 && t.first() in "([" -> { lead++; t.drop(1) }
            else -> break
        }
    }
    return lead to t
}

/** Index of the bracket that closes the one at [open]; -1 when it stays open or the two kinds cross. */
private fun closingBracket(t: String, open: Int): Int {
    val stack = ArrayDeque<Char>()
    for (i in open until t.length) when (val c = t[i]) {
        '(', '[' -> stack.addLast(c)
        ')', ']' -> {
            if (stack.removeLastOrNull() != (if (c == ')') '(' else '[')) return -1
            if (stack.isEmpty()) return i
        }
    }
    return -1
}

private fun isCjk(c: Char) = c in '\u3400'..'\u9fff' || c in '\u3040'..'\u30ff'

/**
 * The path a word of plain text stands for when tapped at index [at]: the word itself, or what one of its bracket
 * pairs encloses ("存成(/tmp/a(b).zip)", "Read(src/main.kt)"). A word is never cut at a bracket: "/tmp/a" out of
 * "/tmp/a(b).zip" would be another file, so anything unclear is no path.
 */
private fun plainPath(word: String, at: Int): String? {
    val (lead, t) = stripUnpaired(word.trimEnd('.'))
    // Chinese prose runs straight into a path: "檔案在/tmp/a.zip裡".
    val whole = downloadablePath(t.replace(CJK_PREFIX, "").replace(CJK_SUFFIX, "$1"))
        ?.takeUnless { it[0] !in "/~" && INNER_ROOT.containsMatchIn(it) }
    if (whole != null) {
        // "main.c" and "a.c" are files; "e.g", and one letter on both sides of the dot with a dot after it ("i.e."), are prose.
        val oneLetters = '/' !in whole && whole.substringAfterLast('.').length == 1 &&
            whole.substringBeforeLast('.').substringAfterLast('.').length == 1
        return whole.takeUnless { oneLetters && (word.endsWith('.') || it.lowercase() in ABBREVIATIONS) }
    }
    // The word's outermost bracket pairs, and the paths they enclose.
    val pairs = mutableListOf<IntRange>()
    var open = t.indexOfFirst { it in "([" }
    while (open >= 0) {
        val close = closingBracket(t, open)
        if (close < 0) return null
        pairs += open..close
        open = (close + 1 until t.length).firstOrNull { t[it] in "([" } ?: -1
    }
    val paths = pairs.mapNotNull { p -> plainPath(t.substring(p.first + 1, p.last), at - lead - p.first - 1)?.let { p to it } }
    // The pair under the finger: "輸出(a.zip)(b.zip)" names two files. A tap beside the pairs gets the one that ends
    // the word, when it is the only path in it and no file name stands in front ("a.zip(b.zip)").
    // A pair that may name a file but gave no clear path ("(a.zip(b.zip))") never hands the tap to another pair;
    // a plain label ("[notes](docs/a.md)") does.
    val unclear = { p: IntRange -> paths.none { it.first == p } && t.substring(p.first + 1, p.last).any { it == '.' || it == '/' } }
    val (pair, path) = paths.firstOrNull { at - lead in it.first }
        ?: paths.singleOrNull()?.takeIf { pairs.none(unclear) && it.first == pairs.last() && downloadablePath(t.substring(0, it.first.first)) == null }
        ?: return null
    // Outside the pairs: no path in front ("dir/x(y.zip)" may be one name), only Chinese behind.
    val loose = t.indices.filter { i -> pairs.none { i in it } }
    return path.takeIf { loose.none { i -> if (i < pair.first) t[i] == '/' else !isCjk(t[i]) } }
}

/** The downloadable path written as plain text at [offset] (any character of its word), if any. Stricter than a code span: prose is full of dotted words. */
fun downloadablePathAt(text: String, offset: Int): String? {
    val clean = URL_RE.replace(text) { " ".repeat(it.value.length) }
    return BRACKET_TOKEN_RE.findAll(clean).firstOrNull { offset in it.range }?.let { plainPath(it.value, offset - it.range.first) }
}

/** The file on the Mac behind [path]; empty for an image that only exists inside the transcript. */
fun realFilePath(path: String) = if (path.startsWith(CHAT_IMAGE_PREFIX)) path.substringAfter('|', "") else path

// Rows are rebuilt on every update while Claude works; rescanning the whole history would stall the UI.
private val pathCache = object : LinkedHashMap<Pair<Int, String>, List<String>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<Pair<Int, String>, List<String>>) = size > 600
}

private fun cachedFilePaths(text: String, maxImages: Int, maxDocs: Int): List<String> = synchronized(pathCache) {
    pathCache.getOrPut(maxImages to text) { detectFilePaths(text, maxImages, maxDocs) }
}

// Markdown link target: `<a b.md>`, `a.md "title"`, `a.md#section` all mean a.md.
private fun linkTarget(raw: String): String {
    val t = raw.trim()
    val bare = if (t.startsWith("<")) t.drop(1).substringBefore('>') else t.replace(Regex("\\s+(\"[^\"]*\"|'[^']*')$"), "")
    return bare.substringBefore('#')
}

fun detectFilePaths(text: String, maxImages: Int, maxDocs: Int): List<String> {
    val clean = URL_RE.replace(text) { " ".repeat(it.value.length) }
    val found = mutableListOf<Pair<Int, String>>()
    val rest = StringBuilder(clean)
    for (m in QUOTED_RE.findAll(clean)) {
        val content = m.groups[4]?.value?.let(::linkTarget) ?: (1..3).firstNotNullOf { m.groups[it]?.value }
        val path = acceptPath(content, bare = false) ?: continue
        found += m.range.first to path
        for (i in m.range) rest.setCharAt(i, ' ')
    }
    for (m in TOKEN_RE.findAll(rest)) acceptPath(m.value, bare = true)?.let { found += m.range.first to it }
    var images = 0
    var docs = 0
    val out = LinkedHashSet<String>()
    for ((_, p) in found.sortedBy { it.first }) {
        if (p in out) continue
        if (isImagePath(p)) { if (images >= maxImages) continue; images++ } else { if (docs >= maxDocs) continue; docs++ }
        out += p
    }
    return out.toList()
}

fun middleEllipsis(name: String, max: Int): String {
    if (name.length <= max) return name
    val dot = name.lastIndexOf('.')
    val ext = if (dot > 0 && name.length - dot <= max / 2) name.substring(dot) else ""
    val body = name.removeSuffix(ext)
    val keep = max - ext.length - 1
    if (keep <= 0) return name.take(max - 1) + "…"
    val head = (keep + 1) / 2
    return body.take(head) + "…" + body.takeLast(keep - head) + ext
}

private fun stripMarkdown(s: String): String = s
    .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
    .replace(Regex("^\\s*(?:>|[-+*]|\\d+\\.)\\s+"), "")
    .replace(Regex("[`*~]|^#+\\s*"), "")
    .trim()

/** First heading (skipping front matter and code blocks) and a ~120 char plain-text summary after it. */
fun markdownPreview(text: String): Pair<String?, String> {
    val lines = text.lines()
    var i = 0
    if (lines.firstOrNull()?.trim() == "---") {
        val end = lines.drop(1).indexOfFirst { it.trim() == "---" || it.trim() == "..." }
        if (end >= 0) i = end + 2
    }
    var title: String? = null
    val para = mutableListOf<String>()
    var inCode = false
    while (i < lines.size) {
        val line = lines[i++]
        val trimmed = line.trim()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) { inCode = !inCode; if (para.isNotEmpty()) break; continue }
        if (inCode) continue
        val heading = Regex("^#{1,6}\\s+(.+)$").find(trimmed)
        if (heading != null) {
            if (title == null) { title = stripMarkdown(heading.groupValues[1].trim().trimEnd('#')).ifEmpty { null }; continue }
            if (para.isNotEmpty()) break
            continue
        }
        // Keep scanning past an intro paragraph until a heading supplies the title.
        if (trimmed.isEmpty()) { if (para.isNotEmpty() && title != null) break else continue }
        para += stripMarkdown(trimmed)
    }
    return title to para.joinToString(" ").take(120)
}

/**
 * Whether the Gateway probably cut this tool input / result (DETAIL_LIMIT, OLD_DETAIL_LIMIT in transcript.rs).
 * shortcut: guessed from the length, replace when the Gateway sends a truncated flag.
 */
fun toolTextTruncated(text: String): Boolean = text.codePointCount(0, text.length).let { it == 4_000 || it == 200 }

fun toolLabel(tool: ChatTool): String {
    val prefix = when (tool.name.lowercase()) {
        "read" -> "讀取檔案："
        "edit", "multiedit", "write" -> "修改檔案："
        "bash" -> "執行指令："
        "repl" -> "執行腳本："
        else -> ""
    }
    val detail = tool.summary.ifBlank { tool.name }
    return when (tool.state) {
        ChatToolState.RUNNING -> if (prefix.isEmpty()) "正在執行：$detail" else "正在$prefix$detail"
        ChatToolState.WAITING -> "等你許可：" + prefix.ifEmpty { tool.name }.trimEnd('：')
        else -> prefix + detail
    }
}

const val PROMPT_BODY_LINES = 12

/** A permission card whose body is folded must be expanded (read in full) before its options can be chosen. */
fun promptAnswerable(body: String, expanded: Boolean): Boolean =
    expanded || body.lines().size <= PROMPT_BODY_LINES

/**
 * The key a permission card's fold state is kept under. Normally the prompt id, so a new dialog starts folded (and
 * locked). After a [refused] answer the old key stays only if question and body still read the same: every Bash dialog
 * asks "Do you want to proceed?", so the question alone would leave a command nobody has read open to a second tap.
 */
fun promptFoldKey(old: ChatPrompt?, oldKey: String?, new: ChatPrompt?, refused: Boolean): String? = when {
    new == null -> null
    oldKey != null && (new.promptId == old?.promptId || refused && old != null && sameText(new, old)) -> oldKey
    else -> new.promptId
}

private val WHITESPACE = Regex("\\s+")

/** Ignores whitespace: a terminal resize wraps the same text differently. */
private fun sameText(a: ChatPrompt, b: ChatPrompt): Boolean =
    a.question.replace(WHITESPACE, "") == b.question.replace(WHITESPACE, "") && a.body.replace(WHITESPACE, "") == b.body.replace(WHITESPACE, "")

fun composeMessage(text: String, paths: List<String>): String =
    (listOfNotNull(text.trimEnd().takeIf { it.isNotBlank() }) + paths).joinToString("\n")

/** Claude surfaces open in chat; a state we cannot confirm still counts, a dead agent's does not. */
fun defaultChatMode(surface: SurfaceInfo): Boolean =
    surface.agentKind == "claude" && surface.agentStatus() != SurfaceAgentStatus.DEAD

/** Gateway error code: the session's Shift+Tab cycle does not have the requested mode. */
const val MODE_UNSUPPORTED = -32041

/** Gateway error code: the request was turned down; for `chat.answer`, nothing was typed. */
const val INVALID_PARAMS = -32602

/** Code and message of a Gateway error; CmuxWebSocketClient throws it as "RPC Error: {json}". */
fun rpcError(e: Exception): Pair<Int?, String?> = runCatching {
    val o = Json.parseToJsonElement(e.message.orEmpty().substringAfter("RPC Error: ")).jsonObject
    o["code"]?.jsonPrimitive?.intOrNull to o["message"]?.jsonPrimitive?.contentOrNull
}.getOrDefault(null to null)

private val MODEL_RE = Regex("^claude-(?:([a-z]+)-(\\d+)(?:-(\\d{1,2}))?|(\\d+)(?:-(\\d{1,2}))?-([a-z]+))(?:-\\d{8})?(?:\\[.*])?$")

/** `claude-opus-5-5` -> `Opus 5.5`, also the old `claude-3-5-sonnet-20241022` order; unknown ids stay as they are. */
fun modelLabel(id: String): String {
    val g = MODEL_RE.find(id)?.groupValues ?: return id
    val (name, major, minor) = if (g[1].isNotEmpty()) Triple(g[1], g[2], g[3]) else Triple(g[6], g[4], g[5])
    return name.replaceFirstChar { it.uppercase() } + " " + major + if (minor.isEmpty()) "" else ".$minor"
}

/** One-line pill when idle and empty, card with the model row otherwise. */
fun composerExpanded(focused: Boolean, text: String, attachments: Int): Boolean = focused || text.isNotEmpty() || attachments > 0

/** A Claude Code command for the composer's "/" menu; [name] has no slash. */
@Serializable
data class SlashCommand(val name: String, val description: String)

// shortcut: Claude Code's built-in commands typed by hand (no /exit, /login, /logout); fallback for gateways without chat.commands (which also lists custom commands and skills).
val SLASH_COMMANDS = listOf(
    SlashCommand("add-dir", "新增可存取的工作目錄"),
    SlashCommand("agents", "管理子 agent"),
    SlashCommand("clear", "清除對話，從頭開始"),
    SlashCommand("compact", "壓縮對話只留摘要，可附上要保留的重點"),
    SlashCommand("config", "開啟設定"),
    SlashCommand("context", "顯示 context 用量"),
    SlashCommand("copy", "把 Claude 上一則回覆複製到 Mac 剪貼簿"),
    SlashCommand("cost", "顯示這次對話的花費與時間"),
    SlashCommand("doctor", "檢查 Claude Code 的安裝與設定"),
    SlashCommand("effort", "設定思考強度"),
    SlashCommand("export", "匯出對話"),
    SlashCommand("help", "說明與所有指令"),
    SlashCommand("hooks", "管理 hook"),
    SlashCommand("init", "產生這個專案的 CLAUDE.md"),
    SlashCommand("mcp", "管理 MCP 伺服器"),
    SlashCommand("memory", "編輯 CLAUDE.md 記憶檔"),
    SlashCommand("model", "切換模型"),
    SlashCommand("permissions", "管理工具權限規則"),
    SlashCommand("plugin", "管理外掛"),
    SlashCommand("release-notes", "看版本更新內容"),
    SlashCommand("resume", "接續之前的對話"),
    SlashCommand("review", "審查 pull request"),
    SlashCommand("rewind", "倒回先前的對話或程式碼"),
    SlashCommand("security-review", "對目前分支的修改做安全審查"),
    SlashCommand("status", "顯示版本、模型與帳號"),
    SlashCommand("statusline", "設定狀態列"),
    SlashCommand("usage", "顯示方案用量與額度"),
)

/** The "/" menu for [draft]: names starting with what follows the slash, then names containing it. Empty closes the menu. */
fun slashMatches(draft: String, commands: List<SlashCommand> = SLASH_COMMANDS): List<SlashCommand> {
    if (!draft.startsWith("/") || draft.any(Char::isWhitespace)) return emptyList()
    val q = draft.substring(1)
    val (prefix, rest) = commands.partition { it.name.startsWith(q, ignoreCase = true) }
    return prefix + rest.filter { it.name.contains(q, ignoreCase = true) }
}

enum class ComposerButtons { SEND, STOP, STOP_AND_SEND }

/** While Claude works the send button is the stop button; once there is something to queue, both are needed. */
fun composerButtons(working: Boolean, text: String, attachments: Int): ComposerButtons = when {
    !working -> ComposerButtons.SEND
    text.isBlank() && attachments == 0 -> ComposerButtons.STOP
    else -> ComposerButtons.STOP_AND_SEND
}

val MODEL_ALIASES = listOf("opus", "sonnet", "haiku", "fable")
val EFFORTS = listOf("low", "medium", "high", "xhigh", "max")
private const val ONE_M = "[1m]"

/** `claude-sonnet-5-5` -> `sonnet`, `claude-opus-5-5[1m]` -> `opus[1m]`; null for an id that is none of the four. */
fun modelAlias(id: String?): String? = id?.let { m ->
    MODEL_ALIASES.find { it in m.lowercase() }?.let { if (m.endsWith(ONE_M) && it in ONE_M_MODELS) it + ONE_M else it }
}

private val ONE_M_MODELS = listOf("opus", "sonnet")

/** The sheet's rows: fixed, Opus（1M） right after Opus. */
val MODEL_OPTIONS = listOf("opus", "opus[1m]", "sonnet", "haiku", "fable")

/**
 * The row to check. Null = unknown: for opus/sonnet the 1M-ness cannot be read (no default, or the session started
 * on another model), so neither row is checked. haiku / fable have no 1M variant.
 */
fun currentModelOption(model: String?, defaultModel: String?): String? {
    val base = modelAlias(model)?.removeSuffix(ONE_M) ?: return null
    if (base !in ONE_M_MODELS) return base
    return defaultModel?.takeIf { it.removeSuffix(ONE_M) == base }
}

/** `opus[1m]` -> `Opus（1M）`. */
fun modelOptionLabel(alias: String): String =
    alias.removeSuffix(ONE_M).replaceFirstChar { it.uppercase() } + if (alias.endsWith(ONE_M)) "（1M）" else ""

/** One entry of `chat.models`: Claude Code's live catalog, so new models need no app update. */
@Serializable
data class ChatModel(
    val id: String,
    val name: String = id,
    val description: String = "",
    /** `main` or `overflow`. */
    val section: String = "main",
    /** Effort ids; empty for a model without effort levels. */
    val efforts: List<String> = emptyList(),
    @SerialName("default_effort") val defaultEffort: String? = null,
)

private val MODEL_DATE = Regex("-\\d{8}$")
private fun catalogKey(id: String) = id.removeSuffix(ONE_M).replace(MODEL_DATE, "")

/** The catalog entry for a transcript id, ignoring [1m] and a date suffix on both sides; otherwise exact. */
fun currentModel(models: List<ChatModel>, id: String?): ChatModel? =
    id?.let { m -> models.find { catalogKey(it.id) == catalogKey(m) } }

fun effortLabel(id: String): String = when (id) {
    "low" -> "Low"
    "medium" -> "Medium"
    "high" -> "High"
    "xhigh" -> "Extra"
    "max" -> "Max"
    else -> id
}

/** Model and effort to show after `chat.model.set`: the result's effort wins, else the one picked. */
fun modelSetResult(result: JsonObject, pickedEffort: String?): Pair<String?, String?> =
    result["model"]?.jsonPrimitive?.contentOrNull to (result["effort"]?.jsonPrimitive?.contentOrNull ?: pickedEffort)

data class McpServer(val name: String, val status: String, val detail: String)

/** The MCP sheet's state; kept in the controller so a closed sheet does not cancel a running call. */
data class McpPanel(val busy: Boolean = false, val loaded: Boolean = false, val servers: List<McpServer> = emptyList(), val message: String? = null)

fun parseMcpServers(result: JsonObject): List<McpServer> = (result["servers"] as? JsonArray).orEmpty().mapNotNull {
    val o = it as? JsonObject ?: return@mapNotNull null
    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
    McpServer(name, o["status"]?.jsonPrimitive?.contentOrNull.orEmpty(), o["detail"]?.jsonPrimitive?.contentOrNull.orEmpty())
}

/** needs_auth and disabled cannot be fixed by reconnecting from the phone. */
fun mcpCanReconnect(status: String): Boolean = status != "needs_auth" && status != "disabled"
