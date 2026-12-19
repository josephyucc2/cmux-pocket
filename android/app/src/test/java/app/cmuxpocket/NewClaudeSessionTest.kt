package app.cmuxpocket

import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.protocol.WorkspaceInfo
import app.cmuxpocket.ui.ClaudeStartError
import app.cmuxpocket.ui.ClaudeStartErrorKind.*
import app.cmuxpocket.ui.claudeCwdCandidates
import app.cmuxpocket.ui.classifyClaudeStartError
import app.cmuxpocket.ui.normalizeClaudeAccount
import app.cmuxpocket.ui.pushRecentFolder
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
    fun claudeAccountNormalizes() {
        for (a in listOf("main", "b", "c", "d")) assertEquals(a, normalizeClaudeAccount(a))
        for (bad in listOf(null, "", "a", "B", "claude-b", " b")) assertEquals("main", normalizeClaudeAccount(bad))
    }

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
    fun recentComesFirstAndDedups() {
        assertEquals(listOf("/c", "/z", "/a", "/b"), claudeCwdCandidates(workspaces, "w1", "s2", listOf("/c/", "/z", "/a")))
    }

    @Test
    fun pushRecentMovesToFrontNormalizesAndCaps() {
        assertEquals(listOf("/b", "/a"), pushRecentFolder(listOf("/a", "/b"), " /b/ "))
        assertEquals(listOf("/a"), pushRecentFolder(listOf("/a"), "  "))
        val full = (1..10).map { "/d$it" }
        val out = pushRecentFolder(full, "/new")
        assertEquals(10, out.size)
        assertEquals("/new", out.first())
        assertEquals("/d9", out.last())
    }

    @Test
    fun classifyErrors() {
        fun rpc(m: String) = """RPC Error: {"code":-32602,"message":"$m"}"""
        assertEquals(ClaudeStartError(NOT_FOUND, "/Users/x/foo"), classifyClaudeStartError(rpc("Working directory not found: /Users/x/foo")))
        assertEquals(ClaudeStartError(NOT_ABSOLUTE), classifyClaudeStartError(rpc("Working directory must be an absolute path: foo")))
        assertEquals(ClaudeStartError(TIMEOUT), classifyClaudeStartError("Gateway request timed out"))
        // The gateway answers with its own timeout once cmux stops replying: same "may exist already" message.
        assertEquals(ClaudeStartError(TIMEOUT), classifyClaudeStartError(rpc("Surface creation failed: cmux new-surface timed out after 9s")))
        assertEquals(ClaudeStartError(TIMEOUT), classifyClaudeStartError(rpc("cmux gave no response")))
        assertEquals(ClaudeStartError(NOT_CONNECTED), classifyClaudeStartError("Failed to send RPC request: WebSocket not connected"))
        assertEquals(ClaudeStartError(NOT_CONNECTED), classifyClaudeStartError("Gateway disconnected"))
        assertEquals(ClaudeStartError(OTHER, "boom"), classifyClaudeStartError(rpc("boom")))
        assertEquals(ClaudeStartError(OTHER, "weird text"), classifyClaudeStartError("weird text"))
        assertEquals(ClaudeStartError(OTHER, "RPC Error: {bad"), classifyClaudeStartError("RPC Error: {bad"))
    }

    @Test
    fun blankNullSlashHandling() {
        val w = listOf(ws("w", s("1", null), s("2", "  "), s("3", " /x// "), s("4", "/"), s("5", "/x")))
        assertEquals(listOf("/x", "/"), claudeCwdCandidates(w, "w", null))
    }
}
