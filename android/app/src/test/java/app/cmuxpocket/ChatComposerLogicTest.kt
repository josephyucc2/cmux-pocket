package app.cmuxpocket

import app.cmuxpocket.chat.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatComposerLogicTest {
    @Test fun modelLabels() {
        for ((id, label) in listOf(
            "claude-opus-5-5" to "Opus 5.5", "claude-opus-5-5[1m]" to "Opus 5.5", "claude-haiku-4-5-20251001" to "Haiku 4.5",
            "claude-sonnet-4-20250514" to "Sonnet 4", "claude-3-5-sonnet-20241022" to "Sonnet 3.5", "qwen3-coder" to "qwen3-coder",
        )) assertEquals(label, modelLabel(id))
    }

    @Test fun composerStaysOpenWhileItHoldsSomething() {
        assertFalse(composerExpanded(focused = false, text = "", attachments = 0))
        assertTrue(composerExpanded(focused = true, text = "", attachments = 0))
        assertTrue(composerExpanded(focused = false, text = "a", attachments = 0))
        assertTrue(composerExpanded(focused = false, text = "", attachments = 1))
    }

    @Test fun stopReplacesSendOnlyWhenNothingCanBeQueued() {
        assertEquals(ComposerButtons.SEND, composerButtons(false, "a", 0))
        assertEquals(ComposerButtons.STOP, composerButtons(true, " ", 0))
        assertEquals(ComposerButtons.STOP_AND_SEND, composerButtons(true, "a", 0))
        assertEquals(ComposerButtons.STOP_AND_SEND, composerButtons(true, "", 1))
    }

    @Test fun readsGatewayErrors() {
        assertEquals(-32041 to "不支援", rpcError(Exception("RPC Error: {\"code\":-32041,\"message\":\"不支援\"}")))
        assertEquals(null to null, rpcError(Exception("timeout")))
    }
}
