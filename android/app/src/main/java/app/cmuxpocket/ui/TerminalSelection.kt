package app.cmuxpocket.ui

import app.cmuxpocket.engine.TerminalCell

data class TerminalCellPosition(
    val row: Int,
    val column: Int
) : Comparable<TerminalCellPosition> {
    override fun compareTo(other: TerminalCellPosition): Int {
        return compareValuesBy(this, other, TerminalCellPosition::row, TerminalCellPosition::column)
    }
}

data class FrozenTerminalViewport(
    val grid: List<List<TerminalCell>>,
    val columns: Int,
    val rows: Int
) {
    init {
        require(columns > 0)
        require(rows > 0)
    }

    fun normalize(position: TerminalCellPosition): TerminalCellPosition {
        val row = position.row.coerceIn(0, rows - 1)
        val column = position.column.coerceIn(0, columns - 1)
        return TerminalCellPosition(row, leadingColumn(grid, row, column))
    }
}

data class TerminalSelectionState(
    val viewport: FrozenTerminalViewport,
    val startHandle: TerminalCellPosition,
    val endHandle: TerminalCellPosition
) {
    fun normalizedBounds(): Pair<TerminalCellPosition, TerminalCellPosition> {
        val start = viewport.normalize(startHandle)
        val end = viewport.normalize(endHandle)
        return if (start <= end) start to end else end to start
    }

    fun moveStart(position: TerminalCellPosition): TerminalSelectionState {
        return copy(startHandle = viewport.normalize(position))
    }

    fun moveEnd(position: TerminalCellPosition): TerminalSelectionState {
        return copy(endHandle = viewport.normalize(position))
    }

    fun contains(position: TerminalCellPosition): Boolean {
        val normalizedPosition = viewport.normalize(position)
        val (start, end) = normalizedBounds()
        return normalizedPosition in start..end
    }
}

fun freezeTerminalViewport(
    grid: List<List<TerminalCell>>,
    columns: Int,
    rows: Int
): FrozenTerminalViewport {
    return FrozenTerminalViewport(
        grid = grid.map { it.toList() },
        columns = columns.coerceAtLeast(1),
        rows = rows.coerceAtLeast(1)
    )
}

fun beginWordSelection(
    viewport: FrozenTerminalViewport,
    position: TerminalCellPosition
): TerminalSelectionState {
    val anchor = viewport.normalize(position)
    val cell = cellAt(viewport.grid, anchor.row, anchor.column)
    if (cell == null || !isWordCell(cell)) {
        return TerminalSelectionState(viewport, anchor, anchor)
    }

    var startColumn = anchor.column
    while (startColumn > 0) {
        val previous = leadingColumn(viewport.grid, anchor.row, startColumn - 1)
        if (previous >= startColumn || !isWordCell(cellAt(viewport.grid, anchor.row, previous))) break
        startColumn = previous
    }

    var endColumn = anchor.column
    while (true) {
        val width = cellDisplayWidth(viewport.grid, anchor.row, endColumn)
        val next = endColumn + width
        if (next >= viewport.columns || !isWordCell(cellAt(viewport.grid, anchor.row, next))) break
        endColumn = next
    }

    return TerminalSelectionState(
        viewport = viewport,
        startHandle = TerminalCellPosition(anchor.row, startColumn),
        endHandle = TerminalCellPosition(anchor.row, endColumn)
    )
}

fun selectedColumnRange(selection: TerminalSelectionState, row: Int): IntRange? {
    val (start, end) = selection.normalizedBounds()
    if (row !in start.row..end.row) return null

    val first = if (row == start.row) start.column else 0
    val last = if (row == end.row) {
        end.column + cellDisplayWidth(selection.viewport.grid, end.row, end.column) - 1
    } else {
        selection.viewport.columns - 1
    }
    return first.coerceAtLeast(0)..last.coerceAtMost(selection.viewport.columns - 1)
}

fun extractSelectedText(selection: TerminalSelectionState, singleLine: Boolean = false): String {
    val (start, end) = selection.normalizedBounds()
    val viewport = selection.viewport
    val rows = (start.row..end.row).mapNotNull { row ->
        val range = selectedColumnRange(selection, row) ?: return@mapNotNull null
        extractCopyRow(viewport.grid, viewport.columns, row, range)
    }
    return formatCopyRows(rows, singleLine)
}

internal fun extractScreenText(
    grid: List<List<TerminalCell>>,
    columns: Int,
    singleLine: Boolean
): String {
    val rows = grid.indices.map { row -> extractCopyRow(grid, columns, row, 0 until columns) }
    return formatCopyRows(rows, singleLine).trim()
}

private data class CopyRow(val text: String, val fillsWidth: Boolean)

private fun extractCopyRow(
    grid: List<List<TerminalCell>>,
    columns: Int,
    row: Int,
    range: IntRange
): CopyRow {
    val text = StringBuilder()
    var contentEnd = 0
    var column = range.first
    while (column <= range.last) {
        val leading = leadingColumn(grid, row, column)
        val cell = cellAt(grid, row, leading)
        val width = cellDisplayWidth(grid, row, leading)
        if (leading >= range.first) {
            val cellText = cell?.text.orEmpty()
            if (cellText.isEmpty()) {
                repeat(width) { text.append(' ') }
            } else {
                text.append(cellText)
                if (cellText.isNotBlank()) contentEnd = leading + width
            }
        }
        column = maxOf(column + 1, leading + width)
    }
    // The render grid has no wrap flag. Count occupied display columns, including wide cells.
    return CopyRow(text.toString().trimEnd(), range.last == columns - 1 && contentEnd == columns)
}

private val claudeCopyPrefix = Regex("""^([ \t]*)([│┃║⎿][ \t]?|[⏺●•][ \t]{1,2})""")

// Skip quoted strings, escaped characters, and here-strings before looking for a heredoc operator.
private val shellCopyToken = Regex("""'[^']*'|"(?:[^"\\]|\\.)*"|\\.|<<<|(<<-?[ \t]*[^\s<>=&|;()])""")

private data class CopyLine(val text: String, val continuesShell: Boolean)

private fun formatCopyRows(rows: List<CopyRow>, singleLine: Boolean): String {
    if (!singleLine) return rows.joinToString("\n") { it.text }
    if (rows.isEmpty()) return ""

    val prefixes = rows.map { claudeCopyPrefix.find(it.text) }
    val firstMarker = prefixes.first()?.groupValues?.get(2)?.first()
    val sharedPrefix = firstMarker != null && prefixes.all { it?.groupValues?.get(2)?.first() == firstMarker }
    val claudeShellCommand = firstMarker == '⏺' &&
        rows.dropLast(1).firstOrNull { !it.fillsWidth }?.text?.endsWith('\\') == true

    val lines = buildList {
        val text = StringBuilder()
        rows.forEachIndexed { index, row ->
            val prefix = prefixes[index]
            if (prefix != null && (sharedPrefix || index == 0 && claudeShellCommand)) {
                text.append(prefix.groupValues[1])
                text.append(row.text.substring(prefix.range.last + 1))
            } else {
                text.append(row.text)
            }
            if (!row.fillsWidth || index == rows.lastIndex) {
                add(CopyLine(text.toString(), !row.fillsWidth && row.text.endsWith('\\')))
                text.clear()
            }
        }
    }.dropWhile { it.text.isBlank() }.dropLastWhile { it.text.isBlank() }

    val indent = lines.filter { it.text.isNotBlank() }.minOfOrNull {
        it.text.indexOfFirst { char -> !char.isWhitespace() }
    } ?: return ""
    val dedented = lines.joinToString("\n") { it.text.drop(indent) }.trim()
    if (shellCopyToken.findAll(dedented).any { it.groups[1] != null }) return dedented

    return buildString {
        lines.forEach { (text, continuesShell) ->
            val line = text.drop(indent)
            if (lastOrNull() == '\n') {
                append(if (claudeShellCommand) line.trimStart() else line)
            } else if (line.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(line.trimStart())
            }
            if (continuesShell || line.isBlank() && lastOrNull() == '\n') append('\n')
        }
    }.trim()
}

fun cellDisplayWidth(grid: List<List<TerminalCell>>, row: Int, column: Int): Int {
    return cellAt(grid, row, column)?.width?.coerceAtLeast(1) ?: 1
}

private fun leadingColumn(
    grid: List<List<TerminalCell>>,
    row: Int,
    column: Int
): Int {
    val cells = grid.getOrNull(row) ?: return column
    val cell = cells.getOrNull(column) ?: return column
    if (cell.width > 0) return column

    for (candidate in column - 1 downTo 0) {
        val leading = cells[candidate]
        if (leading.width > 0 && candidate + leading.width > column) {
            return candidate
        }
    }
    return column
}

private fun cellAt(grid: List<List<TerminalCell>>, row: Int, column: Int): TerminalCell? {
    return grid.getOrNull(row)?.getOrNull(column)?.takeIf { it.width > 0 }
}

private fun isWordCell(cell: TerminalCell?): Boolean {
    val text = cell?.text ?: return false
    if (text.isBlank()) return false
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val type = Character.getType(codePoint)
        val isWordCodePoint = Character.isLetterOrDigit(codePoint) ||
            codePoint == '_'.code ||
            type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
        if (!isWordCodePoint) return false
        index += Character.charCount(codePoint)
    }
    return true
}
