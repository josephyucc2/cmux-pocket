package app.cmuxpocket

import app.cmuxpocket.transport.inflateZlibUtf8
import app.cmuxpocket.ui.ClientVisibility
import app.cmuxpocket.ui.clientVisibility
import java.util.zip.Deflater
import org.junit.Test
import org.junit.Assert.assertEquals

class ClientVisibilityTest {
    @Test fun tuple() {
        assertEquals(ClientVisibility(true, "chat", "s"), clientVisibility(true, true, "s"))
        assertEquals(ClientVisibility(true, "terminal", null), clientVisibility(true, false, null))
        assertEquals(ClientVisibility(false, "terminal", "s"), clientVisibility(false, true, "s"))
    }

    @Test fun inflateRoundTrip() {
        val text = "{\"type\":\"x\",\"v\":\"" + "日本語abc".repeat(5000) + "\"}"
        val d = Deflater()
        d.setInput(text.toByteArray())
        d.finish()
        val buf = ByteArray(1 shl 20)
        val n = d.deflate(buf)
        d.end()
        assertEquals(text, inflateZlibUtf8(buf.copyOf(n)))
    }
}
