package app.cmuxpocket.chat.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.R
import app.cmuxpocket.chat.detectFilePaths
import app.cmuxpocket.chat.downloadablePath
import app.cmuxpocket.chat.downloadablePathAt
import app.cmuxpocket.chat.isImagePath
import app.cmuxpocket.chat.isMarkdownPath
import kotlinx.coroutines.delay
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Document
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import org.commonmark.node.Text as TextNode

internal const val TAG_URL = "URL"
internal const val TAG_PATH = "PATH"
internal const val TAG_CODE = "CODE"

/** Replaces "copy the whole block" on long press, e.g. with a menu for the whole message. */
internal val LocalMdLongPress = staticCompositionLocalOf<(() -> Unit)?> { null }

/** A quieter look for narration: text in [ink], [tail] at the end of the last paragraph. */
internal class MdTone(val ink: Color, val tail: AnnotatedString)
internal val LocalMdTone = staticCompositionLocalOf<MdTone?> { null }

internal val mdParser: Parser = Parser.builder().extensions(listOf(TablesExtension.create())).build()

private val codeSpan = SpanStyle(
    fontFamily = FontFamily.Monospace, fontSize = 13.sp, background = ChatColors.chip,
)
private val linkSpan = SpanStyle(color = ChatColors.clayText, textDecoration = TextDecoration.Underline)

/**
 * Inline children of [parent] (paragraph, heading, table cell ...) as styled text. Links carry a
 * [TAG_URL] annotation, code spans [TAG_CODE], and those that look like image / markdown paths also [TAG_PATH].
 */
internal fun inlineText(parent: Node): AnnotatedString = buildAnnotatedString { appendInline(parent) }

private fun AnnotatedString.Builder.appendInline(parent: Node) {
    var n = parent.firstChild
    while (n != null) {
        when (n) {
            is TextNode -> append(n.literal)
            // Chinese lines must not gain a space at a soft break, so it is a plain newline.
            is SoftLineBreak, is HardLineBreak -> append('\n')
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(n) }
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(n) }
            is Code -> {
                val isPath = isImagePath(n.literal) || isMarkdownPath(n.literal)
                if (isPath) pushStringAnnotation(TAG_PATH, n.literal)
                pushStringAnnotation(TAG_CODE, n.literal)
                withStyle(codeSpan) { append(n.literal) }
                pop()
                if (isPath) pop()
            }
            is Link -> {
                pushStringAnnotation(TAG_URL, n.destination)
                withStyle(linkSpan) { appendInline(n) }
                pop()
            }
            is HtmlInline -> append(n.literal)
            else -> appendInline(n)
        }
        n = n.next
    }
}

private val body = TextStyle(color = ChatColors.ink, fontSize = 15.sp, lineHeight = 23.sp)

/** The file path written as plain text around [offset], if any. */
internal fun plainPathAt(text: String, offset: Int): String? =
    detectFilePaths(text, Int.MAX_VALUE, Int.MAX_VALUE).firstOrNull { path ->
        generateSequence(text.indexOf(path)) { text.indexOf(path, it + 1) }
            .takeWhile { it >= 0 }.any { offset in it..it + path.length }
    }

/** The [tag] annotation whose glyphs are under [pos]; blank space beside the text does not count. */
private fun TextLayoutResult.annotationAt(text: AnnotatedString, tag: String, pos: Offset): String? =
    text.getStringAnnotations(tag, 0, text.length)
        .firstOrNull { a -> (a.start until a.end).any { getBoundingBox(it).contains(pos) } }?.item

/** The character under [pos]; null on the blank space beside the text. */
private fun TextLayoutResult.glyphAt(pos: Offset): Int? {
    val o = getOffsetForPosition(pos)
    return listOf(o, o - 1).firstOrNull { it in layoutInput.text.indices && getBoundingBox(it).contains(pos) }
}

/**
 * Text with tappable links, code spans and file paths: a path opens the file menu (in the chat screen), any other
 * code span is copied. Long press copies the path under the finger, else [LocalMdLongPress] / the whole block.
 */
@Composable
private fun MdText(text: AnnotatedString, modifier: Modifier = Modifier, style: TextStyle = body) {
    val context = LocalContext.current
    val onLongPress = LocalMdLongPress.current
    val fileMenus = LocalChatFileHooks.current != null
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // The tapped path and where; kept after closing so the menu does not jump while it fades out.
    var menuAt by remember { mutableStateOf<Pair<String, Offset>?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    // propagateMinConstraints: the Text is measured exactly as it was without the Box (table cells fill their column).
    Box(modifier, propagateMinConstraints = true) {
        Text(
            text = text,
            style = LocalMdTone.current?.let { style.copy(color = it.ink) } ?: style,
            onTextLayout = { layout = it },
            modifier = Modifier.pointerInput(text, onLongPress, fileMenus) {
                detectTapGestures(
                    onTap = { pos ->
                        val l = layout ?: return@detectTapGestures
                        val url = l.annotationAt(text, TAG_URL, pos)
                        val code = l.annotationAt(text, TAG_CODE, pos)
                        // A link to a file (`[notes](docs/a.md)`) is a path too; a web link never is.
                        val path = when {
                            !fileMenus -> null
                            url != null || code != null -> downloadablePath(url?.substringBefore('#') ?: code.orEmpty())
                            else -> l.glyphAt(pos)?.let { downloadablePathAt(text.text, it) }
                        }
                        when {
                            path != null -> { menuAt = path to pos; menuOpen = true }
                            url != null -> openWebLink(context, url)
                            code != null -> copyText(context, code)
                        }
                    },
                    onLongPress = { pos ->
                        val o = layout?.getOffsetForPosition(pos)
                        val path = o?.let { text.getStringAnnotations(TAG_PATH, it, it).firstOrNull()?.item }
                            ?: o?.let { plainPathAt(text.text, it) }
                        if (path == null && onLongPress != null) onLongPress() else copyText(context, path ?: text.text)
                    },
                )
            },
        )
        menuAt?.let { (path, at) ->
            // A dropdown hangs below its parent's bottom left corner: move it to the finger.
            val offset = with(LocalDensity.current) { DpOffset(at.x.toDp(), (at.y - (layout?.size?.height ?: 0)).toDp()) }
            FileMenu(menuOpen, path, { menuOpen = false }, offset, preview = isImagePath(path) || isMarkdownPath(path))
        }
    }
}

@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier) {
    val doc = remember(markdown) { mdParser.parse(markdown) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Blocks(doc)
        // A list or code block at the end has no paragraph to carry the tail.
        LocalMdTone.current?.let { if (doc.lastChild !is Paragraph) MdText(it.tail) }
    }
}

@Composable
private fun Blocks(parent: Node) {
    var n = parent.firstChild
    while (n != null) {
        Block(n)
        n = n.next
    }
}

@Composable
private fun Block(node: Node) {
    when (node) {
        is Heading -> {
            val size = when (node.level) { 1 -> 24; 2 -> 19; else -> 17 }
            MdText(
                inlineText(node),
                Modifier.padding(top = 6.dp),
                TextStyle(
                    color = ChatColors.ink, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
                    fontSize = size.sp, lineHeight = (size * 1.4f).sp,
                ),
            )
        }
        is Paragraph -> {
            val tail = LocalMdTone.current?.tail?.takeIf { node.next == null && node.parent is Document }
            MdText(if (tail == null) inlineText(node) else inlineText(node) + tail)
        }
        is BulletList, is OrderedList -> MdList(node)
        is BlockQuote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(ChatColors.composerLine))
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Blocks(node) }
        }
        is ThematicBreak -> Box(Modifier.fillMaxWidth().height(1.dp).background(ChatColors.composerLine))
        is FencedCodeBlock -> CodeBlock(node.literal, node.info.orEmpty().trim().substringBefore(' '))
        is IndentedCodeBlock -> CodeBlock(node.literal, "")
        is TableBlock -> MdTable(node)
        is HtmlBlock -> MdText(AnnotatedString(node.literal.trimEnd()))
        else -> Unit
    }
}

@Composable
private fun MdList(list: Node) {
    val ordered = list as? OrderedList
    // shortcut: Int start number only, not the delimiter style; fine for "1." lists.
    var index = ordered?.markerStartNumber ?: 1
    Column(Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        var item = list.firstChild
        while (item != null) {
            if (item is ListItem) {
                val marker = if (ordered != null) "${index++}." else "•"
                Row {
                    Text(marker, style = body, modifier = Modifier.widthIn(min = 20.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { Blocks(item) }
                }
            }
            item = item.next
        }
    }
}

/** Copies [text]; the icon is a check mark for a moment afterwards. */
@Composable
internal fun CopyIconButton(text: String, modifier: Modifier = Modifier, @StringRes toast: Int = R.string.chat_copied) {
    val context = LocalContext.current
    var copies by remember(text) { mutableIntStateOf(0) }
    LaunchedEffect(text, copies) {
        if (copies > 0) {
            delay(1_500)
            copies = 0
        }
    }
    val copied = copies > 0
    IconButton(onClick = { copyText(context, text, toast); copies++ }, modifier.size(48.dp)) {
        Icon(
            if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
            stringResource(if (copied) R.string.chat_copied else R.string.chat_copy),
            tint = if (copied) ChatColors.ok else ChatColors.ink2, modifier = Modifier.size(16.dp),
        )
    }
}

/** Dark well with a header: [label] on the left, a button copying [copy] on the right. */
@Composable
internal fun CopyWell(
    label: String,
    copy: String,
    modifier: Modifier = Modifier,
    @StringRes toast: Int = R.string.chat_copied,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(modifier.fillMaxWidth().clip(shape).background(ChatColors.composer).border(1.dp, ChatColors.composerLine, shape)) {
        Column {
            // As tall as the copy button, which must not cover the first line.
            Box(Modifier.height(48.dp).padding(start = 12.dp, end = 48.dp), Alignment.CenterStart) {
                Text(label, color = ChatColors.ink3, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            content()
        }
        CopyIconButton(copy, Modifier.align(Alignment.TopEnd), toast)
    }
}

@Composable
private fun CodeBlock(code: String, language: String) {
    val text = code.trimEnd('\n')
    val context = LocalContext.current
    CopyWell(language, text, Modifier.pointerInput(text) { detectTapGestures(onLongPress = { copyText(context, text) }) }) {
        Text(
            text, softWrap = false,
            style = TextStyle(color = ChatColors.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        )
    }
}

private fun TableCell.Alignment?.toTextAlign() = when (this) {
    TableCell.Alignment.CENTER -> TextAlign.Center
    TableCell.Alignment.RIGHT -> TextAlign.End
    else -> TextAlign.Start
}

/** Rough display width: CJK counts double. Columns are sized from it (shortcut: no real text measuring). */
internal fun cellUnits(s: String): Int = s.sumOf { (if (it.code >= 0x2E80) 2 else 1).toInt() }

@Composable
private fun MdTable(table: TableBlock) {
    val rows = mutableListOf<List<TableCell>>()
    var section = table.firstChild
    while (section != null) {
        if (section is TableHead || section is TableBody) {
            var row = section.firstChild
            while (row != null) {
                if (row is TableRow) {
                    val cells = mutableListOf<TableCell>()
                    var c = row.firstChild
                    while (c != null) { (c as? TableCell)?.let(cells::add); c = c.next }
                    rows += cells
                }
                row = row.next
            }
        }
        section = section.next
    }
    val texts = remember(table) { rows.map { r -> r.map { inlineText(it) } } }
    val cols = rows.maxOfOrNull { it.size } ?: return
    val widths: List<Dp> = (0 until cols).map { c ->
        val units = texts.maxOf { r -> r.getOrNull(c)?.text?.lines()?.maxOfOrNull { cellUnits(it) } ?: 0 }
        (units * 7.5f + 24f).coerceIn(56f, 260f).dp
    }
    val lineColor = ChatColors.composerLine
    Column(
        Modifier.horizontalScroll(rememberScrollState())
            .border(1.dp, lineColor)
    ) {
        rows.forEachIndexed { ri, row ->
            Row(Modifier.height(IntrinsicSize.Min)) {
                for (c in 0 until cols) {
                    val cell = row.getOrNull(c)
                    val header = cell?.isHeader == true
                    Box(
                        Modifier.width(widths[c]).fillMaxHeight()
                            .then(if (header) Modifier.background(ChatColors.composer) else Modifier)
                            .drawBehind {
                                val w = 1.dp.toPx()
                                drawLine(lineColor, Offset(size.width, 0f), Offset(size.width, size.height), w)
                                drawLine(lineColor, Offset(0f, size.height), Offset(size.width, size.height), w)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        if (cell != null) {
                            MdText(
                                texts[ri][c],
                                Modifier.fillMaxWidth(),
                                TextStyle(
                                    color = if (header) ChatColors.ink2 else ChatColors.ink,
                                    fontSize = if (header) 13.sp else 14.sp,
                                    fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
                                    textAlign = cell.alignment.toTextAlign(),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}
