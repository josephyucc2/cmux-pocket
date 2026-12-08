package app.cmuxpocket

import app.cmuxpocket.engine.TerminalCell
import app.cmuxpocket.ui.FrozenTerminalViewport
import app.cmuxpocket.ui.TerminalCellPosition
import app.cmuxpocket.ui.TerminalSelectionState
import app.cmuxpocket.ui.beginWordSelection
import app.cmuxpocket.ui.extractScreenText
import app.cmuxpocket.ui.extractSelectedText
import app.cmuxpocket.ui.freezeTerminalViewport
import app.cmuxpocket.ui.selectedColumnRange
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalSelectionTest {
    @Test
    fun longPressSelectsAsciiWord() {
        val viewport = viewport(asciiRow("hello world"), columns = 11)

        val selection = beginWordSelection(viewport, TerminalCellPosition(row = 0, column = 2))

        assertEquals(TerminalCellPosition(0, 0), selection.startHandle)
        assertEquals(TerminalCellPosition(0, 4), selection.endHandle)
        assertEquals("hello", extractSelectedText(selection))
    }

    @Test
    fun cjkContinuationNormalizesToWideLeadingCell() {
        val row = listOf(
            TerminalCell(text = "中", width = 2),
            TerminalCell(text = "", width = 0),
            TerminalCell(text = "文", width = 2),
            TerminalCell(text = "", width = 0),
            TerminalCell()
        )
        val viewport = viewport(row, columns = 5)

        val selection = beginWordSelection(viewport, TerminalCellPosition(row = 0, column = 1))

        assertEquals(TerminalCellPosition(0, 0), selection.startHandle)
        assertEquals(TerminalCellPosition(0, 2), selection.endHandle)
        assertEquals(0..3, selectedColumnRange(selection, 0))
        assertEquals("中文", extractSelectedText(selection))
    }

    @Test
    fun reverseHandleDragNormalizesCrossLineSelection() {
        val viewport = FrozenTerminalViewport(
            grid = listOf(asciiRow("alpha   "), asciiRow("beta    ")),
            columns = 8,
            rows = 2
        )
        val selection = TerminalSelectionState(
            viewport = viewport,
            startHandle = TerminalCellPosition(1, 1),
            endHandle = TerminalCellPosition(0, 2)
        )

        assertEquals("pha\nbe", extractSelectedText(selection))
        assertEquals(2..7, selectedColumnRange(selection, 0))
        assertEquals(0..1, selectedColumnRange(selection, 1))
    }

    @Test
    fun extractionRemovesGridPaddingButPreservesInteriorBlanks() {
        val viewport = viewport(asciiRow("a b     "), columns = 8)
        val selection = TerminalSelectionState(
            viewport,
            TerminalCellPosition(0, 0),
            TerminalCellPosition(0, 7)
        )

        assertEquals("a b", extractSelectedText(selection))
    }

    @Test
    fun blankRowsPreserveSelectedLineBreaks() {
        val viewport = FrozenTerminalViewport(
            grid = listOf(asciiRow("top "), asciiRow("    "), asciiRow("end ")),
            columns = 4,
            rows = 3
        )
        val selection = TerminalSelectionState(
            viewport,
            TerminalCellPosition(0, 0),
            TerminalCellPosition(2, 2)
        )

        assertEquals("top\n\nend", extractSelectedText(selection))
    }

    @Test
    fun copyAsOneLineJoinsClaudeCommandWrappedAtArguments() {
        val selection = selectRows(
            "  curl --fail --silent --show-error",
            "    --header 'Accept: application/json'",
            "    https://api.github.com/repos/manaflow-ai/cmux",
            columns = 52
        )

        assertEquals(
            "curl --fail --silent --show-error --header 'Accept: application/json' https://api.github.com/repos/manaflow-ai/cmux",
            extractSelectedText(selection, singleLine = true)
        )
    }

    @Test
    fun copyAsOneLineRemovesMatchingPrefixes() {
        val selection = selectRows("│ rg", "│ --files", columns = 20)

        assertEquals("rg --files", extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun copyAsOneLinePreservesMixedPrefixes() {
        val selection = selectRows("printf '%s'", "  • literal bullet", "  │literal bar", columns = 24)

        assertEquals(
            "printf '%s' • literal bullet │literal bar",
            extractSelectedText(selection, singleLine = true)
        )
    }

    @Test
    fun defaultCopyPreservesFullWidthSeparators() {
        val selection = selectRows("┌────┐", "└────┘", columns = 6)

        assertEquals("┌────┐\n└────┘", extractSelectedText(selection))
        assertEquals("┌────┐\n└────┘", extractScreenText(selection.viewport.grid, columns = 6, singleLine = false))
    }

    @Test
    fun onlyCopyAsOneLineJoinsSoftWrapFromPartiallySelectedFirstRow() {
        val selection = selectRows("❯ git checkout feat/term", "inal-copy-oneline", columns = 24)
            .copy(startHandle = TerminalCellPosition(0, 2))

        assertEquals("git checkout feat/term\ninal-copy-oneline", extractSelectedText(selection))
        assertEquals("git checkout feat/terminal-copy-oneline", extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun copyAsOneLineJoinsSoftWrapAfterBackslash() {
        val selection = selectRows("echo a\\", " b", columns = 7)

        assertEquals("echo a\\ b", extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun copyAsOneLineUsesSpaceAtRowBoundaryWithTrailingBlanks() {
        val selection = selectRows("git    ", "status ", columns = 7)

        assertEquals("git\nstatus", extractSelectedText(selection))
        assertEquals("git status", extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun softWrapUsesDisplayWidthOfFinalWideCharacter() {
        val firstRow = asciiRow("cat ") + listOf(
            TerminalCell(text = "測", width = 2),
            TerminalCell(text = "", width = 0)
        )
        val viewport = FrozenTerminalViewport(listOf(firstRow, asciiRow(".txt")), columns = 6, rows = 2)
        val selection = TerminalSelectionState(viewport, TerminalCellPosition(0, 0), TerminalCellPosition(1, 3))

        assertEquals("cat 測\n.txt", extractSelectedText(selection))
        assertEquals("cat 測.txt", extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun copyAsOneLinePreservesShellContinuationAndItsIndentation() {
        val selection = selectRows(
            "  git fetch origin \\",
            "    && git switch feat/terminal-copy-oneline",
            "    && git status --short",
            columns = 52
        )

        assertEquals(
            "git fetch origin \\\n  && git switch feat/terminal-copy-oneline && git status --short",
            extractSelectedText(selection, singleLine = true)
        )
    }

    @Test
    fun copyAsOneLineNormalizesClaudeShellContinuationIndentation() {
        val selection = selectRows(
            "⏺  printf '%s' \\",
            "     • literal bullet \\",
            "       tail",
            columns = 28
        )

        assertEquals(
            "printf '%s' \\\n• literal bullet \\\ntail",
            extractSelectedText(selection, singleLine = true)
        )
    }

    @Test
    fun bothCopyModesPreserveHeredocContentsAndBlankLines() {
        val lines = arrayOf("cat <<'EOF' > config.yml", "services:", "  gateway:", "", "    enabled: true", "EOF")
        val selection = selectRows(*lines, columns = 30)

        assertEquals(lines.joinToString("\n"), extractSelectedText(selection))
        assertEquals(lines.joinToString("\n"), extractSelectedText(selection, singleLine = true))
    }

    @Test
    fun quotedRedirectAndHereStringStillJoinClaudeRows() {
        val selection = selectRows("printf '%s\\n' '<<EOF' <<<", "  'hello world'", columns = 30)

        assertEquals(
            "printf '%s\\n' '<<EOF' <<< 'hello world'",
            extractSelectedText(selection, singleLine = true)
        )
    }

    @Test
    fun onlyScreenCopyAsOneLineJoinsSoftWrap() {
        val grid = listOf(asciiRow("git checkou"), asciiRow("t main"), asciiRow("git status"))

        assertEquals("git checkou\nt main\ngit status", extractScreenText(grid, columns = 11, singleLine = false))
        assertEquals("git checkout main git status", extractScreenText(grid, columns = 11, singleLine = true))
    }

    @Test
    fun frozenViewportDoesNotFollowIncomingRows() {
        val source = mutableListOf(asciiRow("old "))
        val viewport = freezeTerminalViewport(source, columns = 4, rows = 1)
        val selection = TerminalSelectionState(
            viewport,
            TerminalCellPosition(0, 0),
            TerminalCellPosition(0, 3)
        )

        source[0] = asciiRow("new ")

        assertEquals("old", extractSelectedText(selection))
    }

    private fun selectRows(vararg lines: String, columns: Int): TerminalSelectionState {
        val viewport = FrozenTerminalViewport(lines.map(::asciiRow), columns = columns, rows = lines.size)
        return TerminalSelectionState(viewport, TerminalCellPosition(0, 0), TerminalCellPosition(lines.lastIndex, columns - 1))
    }

    private fun viewport(row: List<TerminalCell>, columns: Int): FrozenTerminalViewport {
        return FrozenTerminalViewport(grid = listOf(row), columns = columns, rows = 1)
    }

    private fun asciiRow(text: String): List<TerminalCell> {
        return text.map { TerminalCell(text = it.toString()) }
    }
}
