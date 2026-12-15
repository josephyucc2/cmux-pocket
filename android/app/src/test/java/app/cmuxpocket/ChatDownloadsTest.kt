package app.cmuxpocket

import app.cmuxpocket.chat.ChatDownload
import app.cmuxpocket.chat.ChatDownloader
import app.cmuxpocket.chat.DownloadError
import app.cmuxpocket.chat.DownloadFailed
import app.cmuxpocket.chat.DownloadSink
import app.cmuxpocket.chat.downloadChunks
import app.cmuxpocket.chat.downloadError
import app.cmuxpocket.chat.imageName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class ChatDownloadsTest {
    private fun reply(size: Int, part: ByteArray, mime: String? = null) = buildJsonObject {
        put("size", size); put("data_base64", Base64.getEncoder().encodeToString(part))
        if (mime != null) put("mime", mime)
    }

    /** A Mac serving [data] in pieces of at most [chunk] bytes. */
    private fun serve(data: ByteArray, chunk: Int): (Long) -> JsonObject = { offset ->
        reply(data.size, data.copyOfRange(offset.toInt(), minOf(data.size, offset.toInt() + chunk)))
    }

    private suspend fun failure(block: suspend () -> Unit): DownloadError = try {
        block()
        fail("expected the download to fail")
        DownloadError.OTHER
    } catch (e: DownloadFailed) {
        e.error
    }

    @Test fun threeChunksAreWrittenAsTheyArrive() = runTest {
        val data = ByteArray(2_500) { (it * 7).toByte() }
        val out = ByteArrayOutputStream()
        val offsets = mutableListOf<Long>()
        val progress = mutableListOf<Long>()
        val serve = serve(data, 1_000)
        downloadChunks({ offsets += it; serve(it) }, { out.write(it) }) { done, size -> assertEquals(2_500L, size); progress += done }
        assertArrayEquals(data, out.toByteArray())
        // The read at 2 500 brings no data: it confirms the size after the last piece.
        assertEquals(listOf(0L, 1_000L, 2_000L, 2_500L), offsets)
        assertEquals(listOf(1_000L, 2_000L, 2_500L), progress)
    }

    @Test fun anEmptyFileIsOneCallAndNoWrite() = runTest {
        var calls = 0
        downloadChunks({ calls++; reply(0, ByteArray(0)) }, { fail("nothing to write") })
        assertEquals(1, calls)
    }

    @Test fun aSizeChangeMidwayFails() = runTest {
        val out = ByteArrayOutputStream()
        var n = 0
        val error = failure { downloadChunks({ reply(if (n++ == 0) 2_000 else 3_000, ByteArray(1_000)) }, { out.write(it) }) }
        assertEquals(DownloadError.OTHER, error)
        assertEquals(1_000, out.size())
    }

    @Test fun aFileThatGrowsWhileTheLastPieceTravelsFails() = runTest {
        val out = ByteArrayOutputStream()
        val error = failure { downloadChunks({ offset -> reply(if (offset < 2_000) 2_000 else 2_600, ByteArray(1_000)) }, { out.write(it) }) }
        assertEquals(DownloadError.OTHER, error)
        // Everything announced arrived, and it still must not count as complete.
        assertEquals(2_000, out.size())
    }

    private fun stamped(data: String, mtime: Long?, offset: Long, chunk: Int = 4) = buildJsonObject {
        val from = minOf(offset.toInt(), data.length)
        put("size", data.length)
        put("data_base64", Base64.getEncoder().encodeToString(data.substring(from, minOf(data.length, from + chunk)).toByteArray()))
        if (mtime != null) put("mtime_ns", mtime)
    }

    @Test fun aRewriteToTheSameSizeFailsByItsModificationTime() = runTest {
        // Rewritten after the first piece: the second belongs to another file.
        var out = ByteArrayOutputStream()
        assertEquals(DownloadError.OTHER, failure {
            downloadChunks({ if (it == 0L) stamped("AAAABBBB", 1_700_000_000_000_000_001, it) else stamped("CCCCDDDD", 1_700_000_000_000_000_002, it) }, { out.write(it) })
        })
        assertEquals("AAAA", out.toString())
        // Rewritten after the last piece: the read that confirms the end sees it.
        out = ByteArrayOutputStream()
        assertEquals(DownloadError.OTHER, failure { downloadChunks({ stamped("AAAABBBB", if (it < 8) 1 else 2, it) }, { out.write(it) }) })
        assertEquals("AAAABBBB", out.toString())
        // A time that disappears is a change too.
        assertEquals(DownloadError.OTHER, failure { downloadChunks({ stamped("AAAABBBB", 1L.takeIf { _ -> it == 0L }, it) }, {}) })
        // Unchanged, or never given (chat.image, a first piece without one): the size alone decides.
        for (mtime in listOf<(Long) -> Long?>({ 7 }, { null }, { if (it == 0L) null else it })) {
            out = ByteArrayOutputStream()
            downloadChunks({ stamped("AAAABBBB", mtime(it), it) }, { out.write(it) })
            assertEquals("AAAABBBB", out.toString())
        }
    }

    @Test fun aSameSizeRewriteWhileThePickerIsOpenIsNeverPublished() = runTest {
        for (rewritten in listOf(true, false)) {
            var source = "AAAABBBB" to 1L
            val d = downloader { p -> stamped(source.first, source.second, p["offset"]!!.jsonPrimitive.long) }
            places(d)
            assertTrue(d.start("s1", "a.bin", null))
            runCurrent()
            // The first piece waits here while the user picks; meanwhile the file gets new content of the same size.
            if (rewritten) source = "CCCCDDDD" to 2L
            val sink = FakeSink()
            d.picked(sink)
            runCurrent()
            assertEquals(if (rewritten) "AAAA" else "AAAABBBB", sink.bytes.toString())
            assertEquals(!rewritten, sink.finished)
            assertTrue(sink.closed && sink.discarded)
            assertEquals(ChatDownload.Failed("a.bin", DownloadError.OTHER), d.state.value)
        }
    }

    @Test fun thePickerGetsTheTypeOfTheFirstReply() = runTest {
        for ((path, mime, name) in listOf(
            Triple("out/a.zip", "application/zip", "a.zip"),
            // A pasted image: the type chat.image gives, with the name that follows it.
            Triple("chat-image:o12:0|", "image/jpeg", "image.jpg"),
            Triple("chat-image:o12:0|", null, "image"),
        )) {
            pickerTypes.clear()
            val d = downloader { reply(3, ByteArray(3), mime) }
            val asked = places(d)
            assertTrue(d.start("s1", path, null))
            runCurrent()
            assertEquals(listOf(name), asked)
            assertEquals(listOf(mime ?: "application/octet-stream"), pickerTypes)
        }
    }

    @Test fun brokenRepliesFail() = runTest {
        assertEquals(DownloadError.OTHER, failure { downloadChunks({ reply(10, ByteArray(0)) }, {}) })
        assertEquals(DownloadError.OTHER, failure { downloadChunks({ reply(10, ByteArray(11)) }, {}) })
        assertEquals(DownloadError.OTHER, failure { downloadChunks({ buildJsonObject { put("data_base64", "") } }, {}) })
    }

    @Test fun gatewayMessagesMapToTheThreeReasons() {
        fun rpc(message: String) = Exception("RPC Error: JsonRpcError(code=-32602, message=$message, data=null)")
        assertEquals(DownloadError.TOO_LARGE, downloadError(rpc("file too large")))
        assertEquals(DownloadError.NOT_ACCESSIBLE, downloadError(rpc("file not accessible")))
        assertEquals(DownloadError.NOT_ACCESSIBLE, downloadError(rpc("image not found")))
        assertEquals(DownloadError.IMAGE_TOO_LARGE, downloadError(rpc("image too large")))
        // The Gateway's answer when the file changed while it was read.
        assertEquals(DownloadError.OTHER, downloadError(rpc("file changed")))
        assertEquals(DownloadError.GATEWAY_OUTDATED, downloadError(rpc("Method 'file.read' not implemented in gateway")))
        assertEquals(DownloadError.OTHER, downloadError(Exception("WebSocket disconnected")))
    }

    private class FakeSink : DownloadSink {
        val bytes = ByteArrayOutputStream()
        val names = mutableListOf<String>()
        val opened get() = names.size
        var closed = false
        var discarded = false
        var finished = false
        override fun open(name: String): OutputStream {
            names += name
            return object : OutputStream() {
                override fun write(b: Int) = bytes.write(b)
                override fun close() { closed = true }
            }
        }
        // android.net.Uri cannot be built in a JVM test, so the success path ends in this failure.
        override fun finish(): Nothing { finished = true; throw IllegalStateException("finish") }
        override fun discard() { discarded = true }
    }

    private val methods = mutableListOf<String>()

    private fun TestScope.downloader(supported: Boolean = true, rpc: suspend (JsonObject) -> JsonObject) = ChatDownloader(
        backgroundScope, { method, params, _ -> methods += method; rpc(params) }, { supported },
        StandardTestDispatcher(testScheduler),
    )

    /** The types that went to the picker with the names of [places]. */
    private val pickerTypes = mutableListOf<String>()

    /** The file names the downloader asked the "save as" picker for. */
    private fun TestScope.places(d: ChatDownloader) = mutableListOf<String>().also { asked ->
        backgroundScope.launch { d.places.collect { asked += it.name; pickerTypes += it.mime } }
    }

    private fun refused(message: String) = Exception("RPC Error: JsonRpcError(code=-32602, message=$message, data=null)")

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content

    @Test fun downloaderAsksForDownloadModeAndStreamsIntoTheSink() = runTest {
        val data = ByteArray(1_200_000) { it.toByte() }
        val requests = mutableListOf<JsonObject>()
        val d = downloader { p -> requests += p; serve(data, 524_288)(p["offset"]!!.jsonPrimitive.long) }
        val sink = FakeSink()
        d.start("s1", "out/app.apk", sink)
        runCurrent()
        assertArrayEquals(data, sink.bytes.toByteArray())
        assertEquals(List(4) { "file.read" }, methods)
        assertTrue(requests.all { it.text("download") == "true" && it.text("path") == "out/app.apk" && it.text("surface_id") == "s1" })
        assertEquals(1, sink.opened)
        // finish() threw: the stream is closed, the partial file removed, and the row says it failed.
        assertTrue(sink.closed && sink.discarded)
        assertEquals(ChatDownload.Failed("app.apk", DownloadError.OTHER), d.state.value)
        d.dismiss()
        assertNull(d.state.value)
    }

    @Test fun aRefusedDownloadCreatesNothingAndNamesTheReason() = runTest {
        val sink = FakeSink()
        val d = downloader { throw Exception("RPC Error: JsonRpcError(code=-32602, message=file too large)") }
        d.start("s1", "/big.iso", sink)
        runCurrent()
        assertEquals(0, sink.opened)
        assertEquals(ChatDownload.Failed("big.iso", DownloadError.TOO_LARGE), d.state.value)

        var calls = 0
        val old = downloader(supported = false) { calls++; reply(0, ByteArray(0)) }
        old.start("s1", "a.zip", FakeSink())
        runCurrent()
        assertEquals(0, calls)
        assertEquals(ChatDownload.Failed("a.zip", DownloadError.GATEWAY_OUTDATED), old.state.value)
    }

    @Test fun cancelRemovesThePartialFileAndASecondStartIsIgnored() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val d = downloader { calls++; if (calls == 2) gate.await(); reply(3_000, ByteArray(1_000)) }
        val sink = FakeSink()
        assertTrue(d.start("s1", "a.zip", sink))
        runCurrent()
        assertEquals(ChatDownload.Running("a.zip", 33), d.state.value)
        val second = FakeSink()
        assertFalse(d.start("s1", "b.zip", second))
        runCurrent()
        assertEquals(ChatDownload.Running("a.zip", 33), d.state.value)
        d.cancel()
        // Cancelled, but the partial file is not removed yet: still no room for another.
        assertFalse(d.start("s1", "b.zip", second))
        runCurrent()
        assertTrue(sink.closed && sink.discarded)
        assertEquals(0, second.opened)
        assertNull(d.state.value)
        assertTrue(d.start("s1", "b.zip", second))
    }

    @Test fun aFileThatGrewAtTheEndIsRemovedNotPublished() = runTest {
        val d = downloader { p -> reply(if (p["offset"]!!.jsonPrimitive.long < 1_000) 1_000 else 1_001, ByteArray(1_000)) }
        val sink = FakeSink()
        d.start("s1", "a.log", sink)
        runCurrent()
        assertEquals(1_000, sink.bytes.size())
        assertTrue(sink.closed && sink.discarded)
        assertEquals(ChatDownload.Failed("a.log", DownloadError.OTHER), d.state.value)
    }

    @Test fun aDownloadWithoutAPlaceReadsTheFirstPieceThenAsksWhereToWrite() = runTest {
        val requests = mutableListOf<JsonObject>()
        val d = downloader { p -> requests += p; reply(1, ByteArray(1)) }
        val asked = places(d)
        assertTrue(d.start("s1", "out/a.zip", null))
        assertEquals(ChatDownload.Running("a.zip", 0), d.state.value)
        // Waiting for the picker takes the one slot.
        assertFalse(d.start("s2", "b.zip", FakeSink()))
        runCurrent()
        // The first piece is here and is kept while the user picks.
        assertEquals(1, requests.size)
        assertEquals(listOf("a.zip"), asked)
        assertFalse(d.start("s2", "b.zip", null))
        val sink = FakeSink()
        d.picked(sink)
        runCurrent()
        // One more read: the one that confirms the size. The tab and the path are the ones asked for.
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.text("surface_id") == "s1" && it.text("path") == "out/a.zip" })
        assertEquals(1, sink.bytes.size())
        assertEquals(listOf("a.zip"), sink.names)
    }

    @Test fun anOutdatedGatewayIsNamedBeforeThePickerOpens() = runTest {
        var calls = 0
        val d = downloader(supported = false) { calls++; reply(0, ByteArray(0)) }
        val asked = places(d)
        assertTrue(d.start("s1", "a.zip", null))
        runCurrent()
        assertEquals(ChatDownload.Failed("a.zip", DownloadError.GATEWAY_OUTDATED), d.state.value)
        assertTrue(asked.isEmpty())
        assertEquals(0, calls)
        // So is a file the Mac refuses: nobody picks a place for nothing.
        val refusing = downloader { throw refused("file not accessible") }
        val askedToo = places(refusing)
        assertTrue(refusing.start("s1", "gone.zip", null))
        runCurrent()
        assertEquals(ChatDownload.Failed("gone.zip", DownloadError.NOT_ACCESSIBLE), refusing.state.value)
        assertTrue(askedToo.isEmpty())
    }

    @Test fun aPickedPlaceNobodyWaitsForIsRemoved() = runTest {
        val d = downloader { reply(1, ByteArray(1)) }
        val asked = places(d)
        // The app was restarted behind the picker.
        val orphan = FakeSink()
        d.picked(orphan)
        runCurrent()
        assertTrue(orphan.discarded)
        assertNull(d.state.value)
        assertTrue(methods.isEmpty())

        // Backing out of the picker frees the slot.
        assertTrue(d.start("s1", "a.zip", null))
        runCurrent()
        assertEquals(listOf("a.zip"), asked)
        d.picked(null)
        runCurrent()
        assertNull(d.state.value)

        // Cancelled while the picker was open: the document it still creates goes away.
        assertTrue(d.start("s1", "a.zip", null))
        runCurrent()
        d.cancel()
        runCurrent()
        assertNull(d.state.value)
        val late = FakeSink()
        d.picked(late)
        runCurrent()
        assertTrue(late.discarded)
        assertEquals(0, late.opened)

        // Picked, then cancelled before the download took the place over.
        assertTrue(d.start("s1", "a.zip", null))
        runCurrent()
        val raced = FakeSink()
        d.picked(raced)
        d.cancel()
        runCurrent()
        assertTrue(raced.discarded)
        assertEquals(0, raced.opened)
        assertNull(d.state.value)
        assertTrue(d.start("s1", "a.zip", FakeSink()))
    }

    @Test fun aPastedImageWhoseFileChangedOrIsTooLargeFailsInsteadOfTakingTheTranscriptCopy() = runTest {
        for ((message, error) in listOf(
            "file changed" to DownloadError.OTHER, "file too large" to DownloadError.TOO_LARGE, "Gateway request timed out" to DownloadError.OTHER,
        )) {
            methods.clear()
            // Refused at the very first piece.
            val d = downloader { p -> if (p.containsKey("ref")) fail("the copy is not the file: $message"); throw refused(message) }
            val asked = places(d)
            val sink = FakeSink()
            d.start("s1", "chat-image:o12:0|/up/shot.png", sink)
            runCurrent()
            assertEquals(message, listOf("file.read"), methods)
            assertEquals(0, sink.opened)
            assertEquals(ChatDownload.Failed("shot.png", error), d.state.value)

            // The same without a place yet: no picker for a download that already failed.
            assertTrue(d.start("s1", "chat-image:o12:0|/up/shot.png", null))
            runCurrent()
            assertEquals(ChatDownload.Failed("shot.png", error), d.state.value)
            assertTrue(asked.isEmpty())
        }
    }

    @Test fun aTranscriptImageIsNamedAfterWhatItReallyIs() = runTest {
        assertEquals("image.png", imageName("image", "image/png"))
        assertEquals("image.jpg", imageName("image", "image/jpeg"))
        assertEquals("image.gif", imageName("image", "image/gif"))
        assertEquals("image.webp", imageName("image", "image/webp"))
        assertEquals("shot.jpeg", imageName("shot.jpeg", "image/jpeg"))
        assertEquals("shot.JPG", imageName("shot.JPG", "image/jpeg"))
        assertEquals("shot.webp", imageName("shot.png", "image/webp"))
        assertEquals("my.shot.jpg", imageName("my.shot.png", "image/jpeg"))
        assertEquals("shot.png", imageName("shot", "image/png"))
        // An unknown type keeps what it has.
        assertEquals("shot.png", imageName("shot.png", "image/heic"))
        assertEquals("shot.png", imageName("shot.png", null))

        // Only in the transcript: image.<ext>, into a given place and through the picker.
        for (picker in listOf(false, true)) {
            methods.clear()
            val d = downloader { reply(3, ByteArray(3), "image/jpeg") }
            val asked = places(d)
            val sink = FakeSink()
            d.start("s1", "chat-image:o12:0|", sink.takeUnless { picker })
            assertEquals(ChatDownload.Running("image", 0), d.state.value)
            runCurrent()
            if (picker) {
                // The picker opens with the real name; the first piece is kept, not asked for again.
                assertEquals(listOf("image.jpg"), asked)
                assertEquals(ChatDownload.Running("image.jpg", 0), d.state.value)
                assertEquals(listOf("chat.image"), methods)
                d.picked(sink)
                runCurrent()
            }
            assertEquals(listOf("image.jpg"), sink.names)
            assertEquals(listOf("chat.image", "chat.image"), methods)
            assertEquals(3, sink.bytes.size())
            assertEquals(ChatDownload.Failed("image.jpg", DownloadError.OTHER), d.state.value) // the fake's finish()
        }

        // The file is gone and the copy in the transcript is another format: the extension follows the copy.
        val d = downloader { p -> if (p.containsKey("path")) throw refused("file not accessible"); reply(3, ByteArray(3), "image/webp") }
        val sink = FakeSink()
        d.start("s1", "chat-image:o12:0|/up/shot.png", sink)
        runCurrent()
        assertEquals(listOf("shot.webp"), sink.names)
        // The file itself keeps its name whatever the Mac calls its type.
        val fromFile = downloader { reply(3, ByteArray(3), "image/jpeg") }
        val kept = FakeSink()
        fromFile.start("s1", "chat-image:o12:0|/up/shot.png", kept)
        runCurrent()
        assertEquals(listOf("shot.png"), kept.names)

        // A pasted image past the transcript limit says so.
        val big = downloader { throw refused("image too large") }
        big.start("s1", "chat-image:o12:0|", FakeSink())
        runCurrent()
        assertEquals(ChatDownload.Failed("image", DownloadError.IMAGE_TOO_LARGE), big.state.value)
    }

    @Test fun aPastedImageFallsBackToTheTranscriptWhenItsFileIsGone() = runTest {
        val image = ByteArray(700_000) { it.toByte() }
        val requests = mutableListOf<JsonObject>()
        val d = downloader { p ->
            requests += p
            if (p.containsKey("path")) throw Exception("RPC Error: JsonRpcError(code=-32602, message=file not accessible)")
            serve(image, 524_288)(p["offset"]!!.jsonPrimitive.long)
        }
        val sink = FakeSink()
        d.start("s1", "chat-image:o12:0|/up/shot.png", sink)
        assertEquals(ChatDownload.Running("shot.png", 0), d.state.value)
        runCurrent()
        assertEquals(listOf("file.read", "chat.image", "chat.image", "chat.image"), methods)
        assertTrue(requests.drop(1).all { it.text("ref") == "o12:0" && it.text("surface_id") == "s1" && !it.containsKey("download") })
        assertArrayEquals(image, sink.bytes.toByteArray())
        assertEquals(1, sink.opened)
    }

    @Test fun aPastedImageWithoutAFileIsReadFromTheTranscriptEvenOnAnOldGateway() = runTest {
        for (path in listOf("chat-image:o12:0|", "chat-image:o12:0|/up/shot.png")) {
            methods.clear()
            val d = downloader(supported = path.endsWith("png")) { reply(3, ByteArray(3)) }
            val sink = FakeSink()
            d.start("s1", path, sink)
            assertEquals(ChatDownload.Running(if (path.endsWith("|")) "image" else "shot.png", 0), d.state.value)
            runCurrent()
            if (path.endsWith("|")) assertEquals(listOf("chat.image", "chat.image"), methods)
            assertEquals(3, sink.bytes.size())
        }
        // An old Gateway never sees file.read with download, pasted image or not.
        methods.clear()
        val old = downloader(supported = false) { reply(3, ByteArray(3)) }
        old.start("s1", "chat-image:o12:0|/up/shot.png", FakeSink())
        runCurrent()
        assertEquals(listOf("chat.image", "chat.image"), methods)
    }

    @Test fun aFileThatFailsMidwayDoesNotSwitchToTheTranscript() = runTest {
        var calls = 0
        val d = downloader { p ->
            if (p.containsKey("ref")) fail("must not mix the two sources")
            if (calls++ == 1) throw Exception("WebSocket disconnected")
            reply(2_000, ByteArray(1_000))
        }
        val sink = FakeSink()
        d.start("s1", "chat-image:o12:0|/up/shot.png", sink)
        runCurrent()
        assertTrue(sink.discarded)
        assertEquals(ChatDownload.Failed("shot.png", DownloadError.OTHER), d.state.value)
    }
}
