package app.cmuxpocket

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import app.cmuxpocket.chat.ui.TAG_CODE
import app.cmuxpocket.chat.ui.TAG_PATH
import app.cmuxpocket.chat.ui.TAG_URL
import app.cmuxpocket.chat.ui.cellUnits
import app.cmuxpocket.chat.ui.inlineText
import app.cmuxpocket.chat.ui.mdParser
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.node.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownTest {
    private fun firstBlock(md: String): Node = mdParser.parse(md).firstChild!!

    @Test fun boldAndItalicSpans() {
        val t = inlineText(firstBlock("a **bold** and *it*"))
        assertEquals("a bold and it", t.text)
        val bold = t.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals("bold", t.text.substring(bold.start, bold.end))
        val it = t.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals("it", t.text.substring(it.start, it.end))
    }

    @Test fun nestedStyles() {
        val t = inlineText(firstBlock("**a *b***"))
        assertEquals("a b", t.text)
        assertTrue(t.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 3 })
        assertTrue(t.spanStyles.any { it.item.fontStyle == FontStyle.Italic && it.start == 2 && it.end == 3 })
    }

    @Test fun codeSpanIsMonospace() {
        val t = inlineText(firstBlock("run `ls -l` now"))
        assertEquals("run ls -l now", t.text)
        val code = t.spanStyles.single { it.item.fontFamily != null }
        assertEquals("ls -l", t.text.substring(code.start, code.end))
    }

    @Test fun pathCodeSpanCarriesPathAnnotation() {
        val t = inlineText(firstBlock("see `shot.png` and `x`"))
        val paths = t.getStringAnnotations(TAG_PATH, 0, t.length)
        assertEquals(listOf("shot.png"), paths.map { it.item })
    }

    @Test fun codeAnnotationCoversOnlyTheCode() {
        val t = inlineText(firstBlock("run `ls -l` or **`a.md`** now"))
        val codes = t.getStringAnnotations(TAG_CODE, 0, t.length)
        assertEquals(listOf("ls -l", "a.md"), codes.map { it.item })
        assertEquals(codes.map { it.item }, codes.map { t.text.substring(it.start, it.end) })
        assertEquals("a.md", t.getStringAnnotations(TAG_PATH, 0, t.length).single().item)
    }

    @Test fun linkKeepsUrlAndLabel() {
        val t = inlineText(firstBlock("[docs](https://example.com/a) ok"))
        assertEquals("docs ok", t.text)
        val a = t.getStringAnnotations(TAG_URL, 0, t.length).single()
        assertEquals("https://example.com/a", a.item)
        assertEquals("docs", t.text.substring(a.start, a.end))
    }

    @Test fun softBreakBecomesNewlineWithoutSpace() {
        assertEquals("第一行\n第二行", inlineText(firstBlock("第一行\n第二行")).text)
    }

    @Test fun inlineHtmlIsLiteralText() {
        assertEquals("a <b>x</b>", inlineText(firstBlock("a <b>x</b>")).text)
    }

    @Test fun tableCellsParseWithInlineStyle() {
        val table = firstBlock("| a | **b** |\n|:--|--:|\n| c | d |")
        val cells = mutableListOf<TableCell>()
        fun walk(n: Node) {
            if (n is TableCell) cells += n
            var c = n.firstChild
            while (c != null) { walk(c); c = c.next }
        }
        walk(table)
        assertEquals(4, cells.size)
        assertEquals("b", inlineText(cells[1]).text)
        assertTrue(inlineText(cells[1]).spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertEquals(TableCell.Alignment.RIGHT, cells[1].alignment)
        assertNotNull(cells[0].alignment)
    }

    @Test fun longPressFindsPlainPath() {
        assertEquals("/tmp/a.png", app.cmuxpocket.chat.ui.plainPathAt("看 /tmp/a.png 這張", 5))
        assertEquals(null, app.cmuxpocket.chat.ui.plainPathAt("看 /tmp/a.png 這張", 14))
    }

    @Test fun cjkCountsDouble() {
        assertEquals(4, cellUnits("轉場"))
        assertEquals(2, cellUnits("ab"))
    }
}
