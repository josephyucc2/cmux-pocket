package app.cmuxpocket.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cmuxpocket.chat.detectFilePaths
import app.cmuxpocket.chat.isImagePath
import app.cmuxpocket.chat.isMarkdownPath
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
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

internal val mdParser: Parser = Parser.builder().extensions(listOf(TablesExtension.create())).build()

private val codeSpan = SpanStyle(
    fontFamily = FontFamily.Monospace, fontSize = 13.sp, background = ChatColors.well,
)
private val linkSpan = SpanStyle(color = ChatColors.clayText, textDecoration = TextDecoration.Underline)

/**
 * Inline children of [parent] (paragraph, heading, table cell ...) as styled text. Links carry a
 * [TAG_URL] annotation; code spans that look like image / markdown paths carry [TAG_PATH].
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
                withStyle(codeSpan) { append(n.literal) }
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

/** Text with tappable links and long-press copy (path under the finger, else the whole block). */
@Composable
private fun MdText(text: AnnotatedString, modifier: Modifier = Modifier, style: TextStyle = body) {
    val context = LocalContext.current
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text = text,
        style = style,
        onTextLayout = { layout = it },
        modifier = modifier.pointerInput(text) {
            detectTapGestures(
                onTap = { pos ->
                    val o = layout?.getOffsetForPosition(pos) ?: return@detectTapGestures
                    text.getStringAnnotations(TAG_URL, o, o).firstOrNull()?.let { openWebLink(context, it.item) }
                },
                onLongPress = { pos ->
                    val o = layout?.getOffsetForPosition(pos)
                    val path = o?.let { text.getStringAnnotations(TAG_PATH, it, it).firstOrNull()?.item }
                    copyText(context, path ?: o?.let { plainPathAt(text.text, it) } ?: text.text)
                },
            )
        },
    )
}

@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier) {
    val doc = remember(markdown) { mdParser.parse(markdown) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) { Blocks(doc) }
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
        is Paragraph -> MdText(inlineText(node))
        is BulletList, is OrderedList -> MdList(node)
        is BlockQuote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(ChatColors.line))
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Blocks(node) }
        }
        is ThematicBreak -> Box(Modifier.fillMaxWidth().height(1.dp).background(ChatColors.line))
        is FencedCodeBlock -> CodeBlock(node.literal)
        is IndentedCodeBlock -> CodeBlock(node.literal)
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

@Composable
private fun CodeBlock(code: String) {
    val text = code.trimEnd('\n')
    val context = LocalContext.current
    Box(
        Modifier.fillMaxWidth()
            .clip8()
            .background(ChatColors.well)
            .border(1.dp, ChatColors.line, RoundedCornerShape(8.dp))
            .pointerInput(text) { detectTapGestures(onLongPress = { copyText(context, text) }) }
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(text, softWrap = false, style = TextStyle(
            color = ChatColors.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp,
        ))
    }
}

private fun Modifier.clip8() = this.then(Modifier.clip(RoundedCornerShape(8.dp)))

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
    val lineColor = ChatColors.line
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
                            .then(if (header) Modifier.background(ChatColors.well) else Modifier)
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
                                    color = if (header) ChatColors.muted else ChatColors.ink,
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
