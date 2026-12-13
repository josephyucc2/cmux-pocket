package app.cmuxpocket

import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo
import app.cmuxpocket.ui.claudeCwdCandidates
import org.junit.Assert.assertEquals
import org.junit.Test

class NewClaudeSessionTest {

    private fun s(id: String, cwd: String?) = SurfaceInfo(id = id, cwd = cwd)
    private fun ws(key: String, vararg surfaces: SurfaceInfo) =
        WorkspaceInfo(id = key, key = key, name = key, surfaces = surfaces.toList())

    private val workspaces = listOf(
        ws("w1", s("s1", "/a"), s("s2", "/b/")),
        ws("w2", s("s3", "/c"), s("s4", "/a"))
    )

    @Test
    fun selectedFirstThenActiveThenOthers() {
        assertEquals(listOf("/b", "/a", "/c"), claudeCwdCandidates(workspaces, "w1", "s2"))
        assertEquals(listOf("/c", "/a", "/b"), claudeCwdCandidates(workspaces, "w2", "s3"))
    }

    @Test
    fun selectedFromOtherWorkspaceStillWins() {
        assertEquals(listOf("/c", "/a", "/b"), claudeCwdCandidates(workspaces, "w1", "s3"))
    }

    @Test
    fun missingSelectionFallsBackToListOrder() {
        assertEquals(listOf("/a", "/b", "/c"), claudeCwdCandidates(workspaces, "w1", "nope"))
        assertEquals(listOf("/a", "/b", "/c"), claudeCwdCandidates(workspaces, null, null))
    }

    @Test
    fun blankNullSlashHandling() {
        val w = listOf(ws("w", s("1", null), s("2", "  "), s("3", " /x// "), s("4", "/"), s("5", "/x")))
        assertEquals(listOf("/x", "/"), claudeCwdCandidates(w, "w", null))
    }
}
