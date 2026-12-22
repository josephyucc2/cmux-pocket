package app.cmuxpocket

import app.cmuxpocket.chat.*
import app.cmuxpocket.ui.SurfaceAgentStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerTest {
    // advanceUntilIdle ignores backgroundScope work, so step virtual time instead.
    private suspend fun TestScope.settle() { runCurrent(); advanceTimeBy(700); runCurrent() }

    private class Call(val method: String, val params: JsonObject)

    private class Fixture(scope: TestScope) {
        val calls = mutableListOf<Call>()
        val handlers = mutableMapOf<String, suspend (JsonObject) -> JsonElement>()
        val updates = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
        val controller = ChatController(
            scope.backgroundScope,
            { m, p, _ -> calls += Call(m, p); (handlers[m] ?: error("no handler $m"))(p) },
            updates,
            { null },
            StandardTestDispatcher(scope.testScheduler),
            now = { scope.testScheduler.currentTime },
        )
        fun count(method: String) = calls.count { it.method == method }
        fun inputs() = calls.filter { it.method == "mobile.terminal.input" }.map { it.params["text"]!!.jsonPrimitive.content }
    }

    private fun history(sid: String, vararg items: JsonObject, session: String? = "s1", reset: Boolean = true) = buildJsonObject {
        put("surface_id", sid); put("session_id", session); put("cursor", "$session:10"); put("reset", reset)
        put("items", JsonArray(items.toList()))
    }

    private fun userItem(id: String, t: String) = buildJsonObject { put("id", id); put("kind", "user"); put("text", t) }
    private fun menu(id: String = "p1", question: String = "ok?", body: String = "") = buildJsonObject {
        put("prompt", buildJsonObject {
            put("prompt_id", id); put("question", question); put("body", body)
            put("options", JsonArray(listOf(buildJsonObject { put("key", "1"); put("label", "Yes") })))
        })
        put("input_ready", false)
    }
    private val ready = buildJsonObject { put("prompt", JsonNull); put("input_ready", true) }
    private val ok = buildJsonObject { put("status", "ok") }

    private fun Fixture.standard(prompt: JsonObject = ready) {
        handlers["chat.history"] = { p -> history(p["surface_id"]!!.jsonPrimitive.content) }
        handlers["chat.prompt"] = { prompt }
        handlers["mobile.terminal.input"] = { ok }
        handlers["chat.answer"] = { ok }
        handlers["chat.unwatch"] = { ok }
    }

    @Test fun leavingTheChatViewUnwatchesButADisconnectDoesNot() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.bind("a", false, true, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals(0, f.count("chat.unwatch"))
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.bind("a", true, false, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals(1, f.count("chat.unwatch"))
        // Coming back right away: history is only asked after the unwatch completed.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.handlers["chat.unwatch"] = { gate.await(); ok }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.bind("a", true, false, SurfaceAgentStatus.IDLE)
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals("chat.unwatch", f.calls.last { it.method != "chat.commands" && it.method != "chat.models" }.method)
        gate.complete(Unit)
        settle()
        assertEquals("chat.history", f.calls.last { it.method != "chat.prompt" }.method)
    }

    @Test fun loadsHistoryOnBindAndRefetchesWithCursorOnReconnect() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["chat.history"] = { history("a", userItem("u1", "hello")) }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals(1, f.controller.state.value.rows.size)
        assertFalse(f.controller.state.value.loading)
        f.controller.bind("a", false, true, SurfaceAgentStatus.IDLE)
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals(2, f.count("chat.history"))
        assertEquals("s1:10", f.calls.last { it.method == "chat.history" }.params["after"]!!.jsonPrimitive.content)
    }

    @Test fun retriesEveryThreeSecondsUntilItWorks() = runTest {
        val f = Fixture(this); f.standard()
        var n = 0
        f.handlers["chat.history"] = { if (n++ < 2) error("down") else history("a") }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        advanceTimeBy(6_100); runCurrent()
        assertEquals(3, f.count("chat.history"))
        assertFalse(f.controller.state.value.loading)
    }

    @Test fun lateResponseDoesNotLandOnAnotherSurface() = runTest {
        val f = Fixture(this); f.standard()
        val gate = CompletableDeferred<Unit>()
        f.handlers["chat.history"] = { p ->
            val sid = p["surface_id"]!!.jsonPrimitive.content
            if (sid == "a") gate.await()
            history(sid, userItem("u-$sid", "from $sid"))
        }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        runCurrent()
        f.controller.bind("b", true, true, SurfaceAgentStatus.IDLE)
        runCurrent()
        gate.complete(Unit); runCurrent()
        val s = f.controller.state.value
        assertEquals("b", s.surfaceId)
        assertEquals("from b", (s.rows.single() as ChatRow.User).text)
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertEquals("from a", (f.controller.state.value.rows.single() as ChatRow.User).text)
    }

    @Test fun updatesForOtherSurfacesAreIgnored() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.updates.emit(history("zzz", userItem("x", "no"), reset = false))
        f.updates.emit(history("a", userItem("y", "yes"), reset = false))
        runCurrent()
        assertEquals(listOf("yes"), f.controller.state.value.rows.map { (it as ChatRow.User).text })
    }

    @Test fun draftsAreIndependentPerSurface() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        f.controller.setDraft("draft a")
        f.controller.bind("b", true, true, SurfaceAgentStatus.IDLE)
        assertEquals("", f.controller.state.value.draft)
        f.controller.setDraft("draft b")
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        assertEquals("draft a", f.controller.state.value.draft)
        settle()
    }

    @Test fun sendTypesTextThenEnterAndTracksPending() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.setDraft("hello there")
        f.controller.send(); f.controller.send()
        settle()
        assertEquals(listOf("hello there", "\r"), f.inputs())
        var s = f.controller.state.value
        assertEquals("", s.draft)
        assertTrue((s.rows.last() as ChatRow.User).pending)
        f.updates.emit(history("a", userItem("u9", "hello   there"), reset = false))
        runCurrent()
        s = f.controller.state.value
        assertEquals(listOf(false), s.rows.map { (it as ChatRow.User).pending })
    }

    @Test fun sendKeepsDraftEditedDuringSend() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.setDraft("one")
        f.controller.send()
        runCurrent()
        f.controller.setDraft("one two")
        settle()
        assertEquals("one two", f.controller.state.value.draft)
    }

    @Test fun sendRefusedWhileMenuIsOpen() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.setDraft("hi")
        f.controller.send()
        settle()
        assertTrue(f.inputs().isEmpty())
        val s = f.controller.state.value
        assertTrue(s.awaitingChoice)
        assertEquals("p1", s.prompt?.promptId)
        assertEquals("Claude 正在等你選擇，訊息還沒送出", s.error)
        assertEquals("hi", s.draft)
    }

    @Test fun sendRefusedWhenNeedsInputButNotReadyAndWhenPromptRpcFails() = runTest {
        val f = Fixture(this); f.standard(buildJsonObject { put("prompt", JsonNull); put("input_ready", false) })
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        f.controller.setDraft("hi")
        runCurrent()
        assertTrue(f.controller.state.value.awaitingChoice)
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        f.handlers["chat.prompt"] = { error("down") }
        f.controller.send()
        runCurrent()
        assertTrue(f.inputs().isEmpty())
    }

    @Test fun inputReadyUnlocksComposerWhenAgentSaysNeedsInput() = runTest {
        val f = Fixture(this); f.standard(ready)
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        assertTrue(f.controller.state.value.awaitingChoice)
        runCurrent()
        assertFalse(f.controller.state.value.awaitingChoice)
        f.controller.setDraft("go")
        assertTrue(f.controller.state.value.canSend)
        f.controller.send()
        runCurrent(); advanceTimeBy(300); runCurrent()
        assertEquals(listOf("go", "\r"), f.inputs())
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        assertFalse(f.controller.state.value.awaitingChoice)
    }

    @Test fun answerIsSentOnceAndRereadsMenu() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        val opt = f.controller.state.value.prompt!!.options.first()
        f.controller.answer(opt); f.controller.answer(opt)
        assertTrue(f.controller.state.value.answering)
        f.handlers["chat.prompt"] = { ready }
        runCurrent(); advanceTimeBy(600); runCurrent()
        assertEquals(1, f.count("chat.answer"))
        assertEquals("p1", f.calls.first { it.method == "chat.answer" }.params["prompt_id"]!!.jsonPrimitive.content)
        val s = f.controller.state.value
        assertFalse(s.answering)
        assertFalse(s.awaitingChoice)
    }

    @Test fun anAnswerThatLeadsToTheNextQuestionKeepsTheCardOpen() = runTest {
        val f = Fixture(this); f.standard(menu("q1", "Which color?"))
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        assertEquals("q1", f.controller.state.value.prompt?.promptId)
        // Claude moves on to the next question and the agent state says "working" while it draws it.
        f.handlers["chat.prompt"] = { menu("q2", "Which fruit?") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        assertEquals("q2", f.controller.state.value.prompt?.promptId)
        assertTrue(f.controller.state.value.awaitingChoice)
        assertFalse(f.controller.state.value.answering)
        // Answering again lands on the Submit page of the same dialog.
        f.handlers["chat.prompt"] = { menu("submit", "Send these answers?") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        settle()
        assertEquals("submit", f.controller.state.value.prompt?.promptId)
        // The last answer is in and the screen shows the ordinary input box: the card goes away.
        f.handlers["chat.prompt"] = { ready }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        settle()
        assertNull(f.controller.state.value.prompt)
        assertFalse(f.controller.state.value.awaitingChoice)
    }

    @Test fun aScreenStillBetweenPagesHoldsTheCardOnlyForTheGraceWindow() = runTest {
        val f = Fixture(this); f.standard(menu("q1"))
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        // Claude is redrawing: the read finds neither a menu nor the input box.
        f.handlers["chat.prompt"] = { buildJsonObject { put("prompt", JsonNull); put("input_ready", false) } }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        assertNull(f.controller.state.value.prompt)
        assertTrue(f.controller.state.value.awaitingChoice)
        // Still nothing to answer after the grace window: the next poll stops locking the composer.
        advanceTimeBy(15_100 + 2_100); runCurrent()
        assertFalse(f.controller.state.value.awaitingChoice)
    }

    private val refusal = Exception("RPC Error: {\"code\":-32602,\"message\":\"the menu has changed\"}")

    @Test fun refusedAnswerSaysSoAndKeepsTheSameQuestionOpen() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        assertEquals("p1", f.controller.state.value.promptKey)
        f.handlers["chat.answer"] = { throw refusal }
        f.handlers["chat.prompt"] = { menu("p2") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        runCurrent()
        // Still so after the two-second poll read the same dialog again.
        repeat(2) {
            val s = f.controller.state.value
            assertEquals("p2", s.prompt?.promptId)
            assertEquals("p1", s.promptKey)
            assertTrue(s.promptChanged)
            assertFalse(s.answering)
            assertNull(s.error)
            advanceTimeBy(2_100); runCurrent()
        }
        // The second try carries the new id; the dialog after it starts folded again, without the notice.
        f.handlers["chat.answer"] = { ok }
        f.handlers["chat.prompt"] = { menu("p3") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        settle()
        assertEquals("p2", f.calls.last { it.method == "chat.answer" }.params["prompt_id"]!!.jsonPrimitive.content)
        assertEquals("p3", f.controller.state.value.promptKey)
        assertFalse(f.controller.state.value.promptChanged)
    }

    @Test fun refusedAnswerToAnotherCommandLocksTheCardAgain() = runTest {
        fun command(last: String) = (1..PROMPT_BODY_LINES).joinToString("\n") { "line $it" } + "\n$last"
        for ((newBody, open) in listOf(command("rm -r src") to false, command("rm -r\n  build") to true)) {
            val f = Fixture(this); f.standard(menu(body = command("rm -r build")))
            f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
            runCurrent()
            // What the card does when the user opens it.
            val expanded = mapOf(f.controller.state.value.promptKey to true)
            f.handlers["chat.answer"] = { throw refusal }
            f.handlers["chat.prompt"] = { menu("p2", body = newBody) }
            f.controller.answer(f.controller.state.value.prompt!!.options.first())
            runCurrent()
            val s = f.controller.state.value
            assertEquals(open, promptAnswerable(s.prompt!!.body, expanded[s.promptKey] == true))
            assertTrue(s.promptChanged)
        }
    }

    @Test fun refusedAnswerToAnotherQuestionFoldsAndAVanishedMenuIsReported() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        f.handlers["chat.answer"] = { throw refusal }
        f.handlers["chat.prompt"] = { menu("p2", "other?") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        runCurrent()
        assertEquals("p2", f.controller.state.value.promptKey)
        assertTrue(f.controller.state.value.promptChanged)
        f.handlers["chat.prompt"] = { ready }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        runCurrent()
        assertNull(f.controller.state.value.prompt)
        assertFalse(f.controller.state.value.promptChanged)
        assertEquals("選單已變動，請再看一次", f.controller.state.value.error)
        f.controller.consumeError()
        assertNull(f.controller.state.value.error)
    }

    @Test fun lostConnectionKeepsTheCard() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.NEEDS_INPUT)
        runCurrent()
        f.handlers["chat.answer"] = { error("timeout") }
        f.handlers["chat.prompt"] = { error("timeout") }
        f.controller.answer(f.controller.state.value.prompt!!.options.first())
        runCurrent()
        val s = f.controller.state.value
        assertEquals("沒有收到回應，請確認對話框是否還在", s.error)
        assertEquals("p1", s.prompt?.promptId)
        assertEquals("p1", s.promptKey)
        assertFalse(s.promptChanged)
        assertFalse(s.answering)
    }

    @Test fun unreadableScreenIsNeverTypedIntoWhileWorking() = runTest {
        val f = Fixture(this); f.standard(buildJsonObject { put("prompt", JsonNull); put("input_ready", false) })
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        f.controller.setDraft("hi"); f.controller.send()
        settle()
        assertEquals(emptyList<String>(), f.inputs())
        assertEquals("hi", f.controller.state.value.draft)
        assertFalse(f.controller.state.value.awaitingChoice)
    }

    @Test fun menuFoundBeforeAgentStateUpdatesCanBeAnsweredAndUnlocks() = runTest {
        val f = Fixture(this); f.standard(menu())
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        f.controller.setDraft("hi"); f.controller.send()
        settle()
        assertTrue(f.controller.state.value.awaitingChoice)
        f.controller.answer(f.controller.state.value.prompt!!.options[0])
        runCurrent()
        f.handlers["chat.prompt"] = { ready }
        settle()
        assertEquals(1, f.count("chat.answer"))
        assertFalse(f.controller.state.value.awaitingChoice)
        assertFalse(f.controller.state.value.answering)
    }

    @Test fun stopSendsEscapeKey() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        f.controller.stop()
        settle()
        assertEquals(listOf("\u001b"), f.inputs())
        assertEquals("key", f.calls.last().params["input_kind"]!!.jsonPrimitive.content)
    }

    private val sendNowKeys = listOf("\u0018", "\u0013")

    /** Two messages queued behind a working agent; the recorded calls start empty. */
    private suspend fun TestScope.queueTwo(f: Fixture) {
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        for (t in listOf("one", "two")) { f.controller.setDraft(t); f.controller.send(); settle() }
        f.calls.clear()
    }

    private fun Fixture.pendingTexts() = controller.state.value.rows.filterIsInstance<ChatRow.User>().filter { it.pending }.map { it.text }

    @Test fun sendNowPressesTheChordOnceAndEndsWhenTheQueueIsTaken() = runTest {
        val f = Fixture(this); f.standard(); queueTwo(f)
        assertTrue(f.controller.state.value.canSendNow)
        f.controller.sendNow(); f.controller.sendNow()
        assertTrue(f.controller.state.value.sendingNow)
        settle()
        assertEquals(sendNowKeys, f.inputs())
        assertTrue(f.calls.filter { it.method == "mobile.terminal.input" }.all { it.params["input_kind"]!!.jsonPrimitive.content == "key" })
        f.updates.emit(history("a", userItem("u1", "one"), userItem("u2", "two"), reset = false))
        settle()
        val s = f.controller.state.value
        assertFalse(s.sendingNow || s.canSendNow)
        assertNull(s.error)
    }

    @Test fun sendNowNeverTypesWhenTheInputBoxIsNotConfirmed() = runTest {
        val unreadable = buildJsonObject { put("prompt", JsonNull); put("input_ready", false) }
        val cases = listOf<Pair<suspend (JsonObject) -> JsonElement, String>>(
            Pair({ menu() }, "Claude 正在等你選擇，訊息仍在排隊中"),
            Pair({ unreadable }, "終端現在不是輸入狀態，訊息仍在排隊中，請到終端確認"),
            Pair({ error("down") }, "無法確認終端狀態，訊息仍在排隊中"),
        )
        for ((handler, message) in cases) {
            val f = Fixture(this); f.standard(); queueTwo(f)
            f.handlers["chat.prompt"] = handler
            f.controller.sendNow()
            settle()
            assertEquals(emptyList<String>(), f.inputs())
            assertEquals(message, f.controller.state.value.error)
            assertEquals(listOf("one", "two"), f.pendingTexts())
            assertFalse(f.controller.state.value.sendingNow)
        }
    }

    @Test fun sendNowFailuresKeepTheMessagesQueued() = runTest {
        val f = Fixture(this); f.standard(); queueTwo(f)
        f.handlers["mobile.terminal.input"] = { error("down") }
        f.controller.sendNow()
        settle()
        assertEquals("立即送出失敗，訊息仍在排隊中", f.controller.state.value.error)
        f.controller.consumeError()
        f.handlers["mobile.terminal.input"] = { ok }
        f.controller.sendNow()
        advanceTimeBy(11_000); runCurrent()
        assertEquals("Claude 還沒收下訊息，仍在排隊中", f.controller.state.value.error)
        assertEquals(listOf("one", "two"), f.pendingTexts())
        assertTrue(f.controller.state.value.canSendNow)
    }

    @Test fun sendNowSkipsTheKeysWhenTheQueueWasJustTaken() = runTest {
        val f = Fixture(this); f.standard(); queueTwo(f)
        val gate = CompletableDeferred<Unit>()
        f.handlers["chat.prompt"] = { gate.await(); ready }
        f.controller.sendNow()
        runCurrent()
        f.updates.emit(history("a", userItem("u1", "one"), userItem("u2", "two"), reset = false))
        runCurrent()
        gate.complete(Unit)
        settle()
        assertEquals(emptyList<String>(), f.inputs())
        assertNull(f.controller.state.value.error)
    }

    @Test fun sendNowIsOfferedOnlyForReallyQueuedMessages() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.setDraft("hi"); f.controller.send()
        settle()
        // Sent while idle: Claude starts on it at once and only the echo is missing.
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        assertFalse(f.controller.state.value.canSendNow)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(f.controller.state.value.canSendNow)
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        assertFalse(f.controller.state.value.canSendNow)
        assertFalse(canSendNow(SurfaceAgentStatus.WORKING, true, listOf(true)))
        assertFalse(canSendNow(SurfaceAgentStatus.WORKING, false, emptyList()))
    }

    @Test fun uploadSplitsIntoOneMegabyteChunks() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["file.upload"] = { buildJsonObject { put("path", "/up/x.bin"); put("size", 1) } }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.upload("a", "id1", "x.bin", ByteArrayInputStream(ByteArray(2_621_440)))
        val ups = f.calls.filter { it.method == "file.upload" }
        assertEquals(3, ups.size)
        assertNull(ups[0].params["path"])
        assertEquals("/up/x.bin", ups[2].params["path"]!!.jsonPrimitive.content)
        assertEquals(1_048_576, Base64.getDecoder().decode(ups[0].params["data_base64"]!!.jsonPrimitive.content).size)
        assertEquals(524_288, Base64.getDecoder().decode(ups[2].params["data_base64"]!!.jsonPrimitive.content).size)
    }

    @Test fun uploadHandlesEmptyFileAndExactChunkMultiples() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["file.upload"] = { buildJsonObject { put("path", "/up/x"); put("size", 0) } }
        f.controller.upload("a", "id", "e", ByteArrayInputStream(ByteArray(0)))
        assertEquals(1, f.count("file.upload"))
        f.controller.upload("a", "id", "e", ByteArrayInputStream(ByteArray(1_048_576)))
        assertEquals(2, f.count("file.upload"))
    }

    @Test fun readFileFetchesInChunks() = runTest {
        val f = Fixture(this); f.standard()
        val data = ByteArray(600_000) { it.toByte() }
        f.handlers["file.read"] = { p ->
            val off = p["offset"]!!.jsonPrimitive.int
            val len = p["length"]!!.jsonPrimitive.int
            val part = data.copyOfRange(off, minOf(data.size, off + len))
            buildJsonObject { put("size", data.size); put("data_base64", Base64.getEncoder().encodeToString(part)) }
        }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertTrue(data.contentEquals(f.controller.readFile("/x.png")))
        assertEquals(2, f.count("file.read"))
        f.handlers["file.read"] = { buildJsonObject { put("size", 10); put("data_base64", "") } }
        assertNull(f.controller.readFile("/x.png"))
        f.handlers["file.read"] = { error("denied") }
        assertNull(f.controller.readFile("/x.png"))
    }

    @Test fun readFileSendsMaxPxOnlyWhenAsked() = runTest {
        val f = Fixture(this); f.standard()
        val seen = mutableListOf<Boolean>()
        f.handlers["file.read"] = { p ->
            seen += p.containsKey("max_px")
            buildJsonObject { put("size", 1); put("data_base64", Base64.getEncoder().encodeToString(ByteArray(1))) }
        }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.readFile("/x.png", 512)
        f.controller.readFile("/x.png")
        assertEquals(listOf(true, false), seen)
    }

    @Test fun cacheBytesIsSixteenthOfHeapWithFloor() {
        assertEquals(32 shl 20, app.cmuxpocket.chat.ui.cacheBytes(512L shl 20))
        assertEquals(8 shl 20, app.cmuxpocket.chat.ui.cacheBytes(16L shl 20))
    }

    @Test fun readFileReturnsNullWhenSizeChangesMidway() = runTest {
        val f = Fixture(this); f.standard()
        var n = 0
        f.handlers["file.read"] = {
            buildJsonObject { put("size", if (n++ == 0) 600_000 else 700_000); put("data_base64", Base64.getEncoder().encodeToString(ByteArray(524_288))) }
        }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        assertNull(f.controller.readFile("/x.png"))
    }

    private fun Fixture.sendWithImage(text: String) {
        controller.setDraft(text)
        controller.send()
    }

    @Test fun pendingClearsWhenTranscriptSwapsPathForImageTag() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        f.sendWithImage("好\n/Users/me/Library/Caches/cmux-pocket/uploads/20990101/1.jpg")
        settle()
        assertTrue((f.controller.state.value.rows.last() as ChatRow.User).pending)
        f.updates.emit(history("a", userItem("u1", "[Image #1]好"), reset = false))
        runCurrent()
        assertEquals(listOf(false), f.controller.state.value.rows.map { (it as ChatRow.User).pending })
    }

    @Test fun unmatchedPendingClearsOnIdleAfterNewerUserMessage() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        f.sendWithImage("first")
        settle()
        f.updates.emit(history("a", userItem("u1", "[Pasted text #1 +3 lines]"), reset = false))
        runCurrent()
        assertTrue(f.controller.state.value.rows.any { (it as ChatRow.User).pending })
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        assertTrue(f.controller.state.value.rows.none { (it as ChatRow.User).pending })
    }

    @Test fun unmatchedPendingClearsAfterFiveMinutesOnceIdle() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.WORKING)
        settle()
        f.sendWithImage("never echoed")
        settle()
        advanceTimeBy(6 * 60_000L); runCurrent()
        // Still working (a long tool run): the queued bubble must stay.
        assertTrue(f.controller.state.value.rows.any { (it as ChatRow.User).pending })
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        advanceTimeBy(31_000L); runCurrent()
        assertTrue(f.controller.state.value.rows.isEmpty())
    }

    @Test fun chatImageRefsReadByRefWhenTheFileIsGone() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.handlers["file.read"] = { error("denied") }
        f.handlers["chat.image"] = { p ->
            assertEquals("o5:1", p["ref"]!!.jsonPrimitive.content)
            buildJsonObject { put("size", 3); put("data_base64", Base64.getEncoder().encodeToString("abc".toByteArray())) }
        }
        assertEquals("abc", f.controller.readFile("chat-image:o5:1|/gone.png")!!.decodeToString())
        assertEquals(1, f.count("file.read"))
        assertEquals("abc", f.controller.readFile("chat-image:o5:1|")!!.decodeToString())
        assertEquals(1, f.count("file.read"))
    }

    @Test fun sessionChangeClearsPending() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.setDraft("abc")
        f.controller.send()
        settle()
        assertEquals(1, f.controller.state.value.rows.size)
        f.updates.emit(history("a", userItem("n1", "other"), session = "s2", reset = true))
        runCurrent()
        assertEquals(listOf("other"), f.controller.state.value.rows.map { (it as ChatRow.User).text })
    }

    @Test fun permissionModeIsReadSetAndAnUnsupportedOneRemembered() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["chat.history"] = { JsonObject(history("a") + mapOf("model" to JsonPrimitive("claude-opus-5-5"), "effort" to JsonPrimitive("high"))) }
        f.handlers["chat.mode.get"] = { buildJsonObject { put("mode", "manual") } }
        f.handlers["chat.mode.set"] = { p ->
            if (p["mode"]!!.jsonPrimitive.content == "auto") throw Exception("RPC Error: {\"code\":-32041,\"message\":\"不支援\"}")
            ok
        }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.refreshMode(); settle()
        assertEquals("manual", f.controller.state.value.mode)
        f.controller.setMode(PermissionMode.MANUAL); settle()
        assertEquals(0, f.count("chat.mode.set"))
        f.controller.setMode(PermissionMode.PLAN); settle()
        assertEquals("plan", f.controller.state.value.mode)
        f.controller.setMode(PermissionMode.AUTO); settle()
        assertEquals(setOf("auto"), f.controller.state.value.unsupportedModes)
        assertEquals("不支援", f.controller.state.value.error)
        // An update without a reply in it keeps the model.
        f.updates.emit(history("a", userItem("u", "x"), reset = false)); settle()
        assertEquals("claude-opus-5-5" to "high", f.controller.state.value.run { model to effort })
    }

    @Test fun slashCommandsComeFromTheGatewayOrFallBackToTheBuiltIns() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(SLASH_COMMANDS, f.controller.state.value.slashCommands) // old Gateway: no handler, RPC error
        val g = Fixture(this); g.standard()
        g.handlers["chat.commands"] = { buildJsonObject { put("commands", JsonArray(listOf(buildJsonObject { put("name", "game-release"); put("description", "d"); put("extra", 1) }))) } }
        g.controller.bind("a", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(listOf(SlashCommand("game-release", "d")), g.controller.state.value.slashCommands)
    }

    private fun catalog(source: String = "catalog") = buildJsonObject {
        put("source", source); put("account", ".claude-b"); put("fetched_at", JsonNull)
        put("models", JsonArray(listOf(buildJsonObject { put("id", "claude-opus-5-6"); put("name", "Opus 5.6") })))
    }

    @Test fun modelCatalogIsSharedByAccountAndSetById() = runTest {
        val f = Fixture(this); f.standard()
        var source = "catalog"
        var reply = true
        f.handlers["chat.models"] = { if (!reply) error("down"); catalog(source) }
        val expected = listOf(ChatModel("claude-opus-5-6", "Opus 5.6"))
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(expected, f.controller.state.value.models)
        assertEquals(1, f.count("chat.models"))
        // A second surface of the same account has it even if its own fetch fails.
        f.controller.bind("b", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(expected, f.controller.state.value.models)
        reply = false
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(expected, f.controller.state.value.models)
        f.handlers["chat.model.set"] = { buildJsonObject { put("model", "claude-opus-5-6"); put("effort", JsonNull) } }
        f.controller.setModel("claude-opus-5-6", null); settle()
        assertEquals("claude-opus-5-6", f.calls.last { it.method == "chat.model.set" }.params["model"]!!.jsonPrimitive.content)
        // A new session in the same tab asks again.
        reply = true; source = "fallback"
        f.updates.emit(history("a", session = "s2")); settle()
        assertNull(f.controller.state.value.models)
    }

    @Test fun anOldGatewayLeavesTheAliasList() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE); settle()
        assertEquals(1, f.count("chat.models"))
        assertNull(f.controller.state.value.models)
    }

    @Test fun modelSetMcpListAndReconnectGoThroughTheGateway() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["chat.history"] = { JsonObject(history("a") + mapOf("model" to JsonPrimitive("claude-opus-5-5"), "effort" to JsonPrimitive("high"))) }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.handlers["chat.model.set"] = { buildJsonObject { put("model", "claude-sonnet-5-5"); put("effort", JsonNull) } }
        f.controller.setModel("sonnet", "low")
        settle()
        assertEquals(Triple("claude-sonnet-5-5", "low", 1), f.controller.state.value.run { Triple(model, effort, modelApplied) })
        assertEquals("sonnet", f.calls.last().params["model"]!!.jsonPrimitive.content)
        assertEquals("low", f.calls.last().params["effort"]!!.jsonPrimitive.content)
        // Effort only: no model key, so the Gateway does not type /model.
        f.handlers["chat.model.set"] = { buildJsonObject { put("model", JsonNull); put("effort", "max") } }
        f.controller.setModel(null, "max")
        settle()
        assertFalse(f.calls.last().params.containsKey("model"))
        assertEquals("claude-sonnet-5-5" to "max", f.controller.state.value.run { model to effort })
        f.handlers["chat.model.set"] = { throw Exception("RPC Error: {\"code\":-1,\"message\":\"Claude 工作中，完成後再試\"}") }
        f.controller.setModel("haiku", null)
        settle()
        assertEquals("Claude 工作中，完成後再試", f.controller.state.value.modelError)
        assertFalse(f.calls.last().params.containsKey("effort"))
        assertEquals("claude-sonnet-5-5", f.controller.state.value.model)

        var listed = listOf("failed")
        f.handlers["chat.mcp.list"] = { buildJsonObject { put("servers", JsonArray(listed.map { st -> buildJsonObject { put("name", "x"); put("status", st) } })) } }
        f.controller.loadMcp()
        settle()
        assertEquals(McpPanel(loaded = true, servers = listOf(McpServer("x", "failed", ""))), f.controller.state.value.mcp)
        f.handlers["chat.mcp.reconnect"] = { listed = listOf("connected"); buildJsonObject { put("message", "Reconnected to x") } }
        f.controller.reconnectMcp(listOf("x"))
        settle()
        assertEquals(McpPanel(loaded = true, servers = listOf(McpServer("x", "connected", "")), message = "Reconnected to x"), f.controller.state.value.mcp)
        f.handlers["chat.mcp.reconnect"] = { throw Exception("RPC Error: {\"code\":-1,\"message\":\"重新連線失敗：x\"}") }
        f.controller.reconnectMcp(listOf("x"))
        settle()
        assertEquals("重新連線失敗：x", f.controller.state.value.mcp.message)
    }

    @Test fun modelAndMcpCallsOutliveTheSheetAndRunOnceAtATime() = runTest {
        val f = Fixture(this); f.standard()
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        val gate = CompletableDeferred<Unit>()
        f.handlers["chat.model.set"] = { gate.await(); buildJsonObject { put("model", "claude-haiku-5-5"); put("effort", "low") } }
        f.controller.setModel("haiku", "low")
        settle()
        assertTrue(f.controller.state.value.modelBusy)
        // A second apply while one runs is not sent.
        f.controller.setModel("opus", null)
        settle()
        assertEquals(1, f.calls.count { it.method == "chat.model.set" })
        // A message sent meanwhile waits for the model switch: it must not be typed into the same box.
        f.controller.setDraft("hi")
        f.controller.send()
        settle()
        val afterSet = f.calls.drop(f.calls.indexOfFirst { it.method == "chat.model.set" } + 1)
        assertFalse(afterSet.any { it.method == "mobile.terminal.input" || it.method == "chat.prompt" })
        gate.complete(Unit)
        settle()
        assertEquals(Triple("claude-haiku-5-5", false, 1), f.controller.state.value.run { Triple(model, modelBusy, modelApplied) })
    }

    @Test fun mcpReconnectOnOneSurfaceDoesNotBlockAnother() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["mobile.terminal.input"] = { ok }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        val gate = CompletableDeferred<Unit>()
        f.handlers["chat.mcp.reconnect"] = { gate.await(); buildJsonObject { put("message", "done") } }
        f.handlers["chat.mcp.list"] = { buildJsonObject { put("servers", JsonArray(emptyList())) } }
        f.controller.reconnectMcp(listOf("x"))
        settle()
        f.controller.bind("b", true, true, SurfaceAgentStatus.IDLE)
        settle()
        f.controller.stop()
        f.controller.setDraft("hi")
        f.controller.send()
        settle()
        assertTrue(f.calls.any { it.method == "mobile.terminal.input" && it.params["surface_id"]!!.jsonPrimitive.content == "b" })
        assertFalse(gate.isCompleted)
        gate.complete(Unit)
        settle()
    }

    @Test fun repeatedStopWhileLockedSendsOneEsc() = runTest {
        val f = Fixture(this); f.standard()
        f.handlers["mobile.terminal.input"] = { ok }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        val gate = CompletableDeferred<Unit>()
        f.handlers["chat.mcp.reconnect"] = { gate.await(); buildJsonObject { put("message", "done") } }
        f.handlers["chat.mcp.list"] = { buildJsonObject { put("servers", JsonArray(emptyList())) } }
        f.controller.reconnectMcp(listOf("x"))
        settle()
        repeat(4) { f.controller.stop() }
        settle()
        gate.complete(Unit)
        settle()
        assertEquals(1, f.inputs().count { it == "\u001b" })
    }

    @Test fun unreadablePermissionModeShowsAsUnknown() = runTest {
        val f = Fixture(this); f.standard()
        var reply: suspend (JsonObject) -> JsonElement = { buildJsonObject { put("mode", "plan") } }
        f.handlers["chat.mode.get"] = { reply(it) }
        f.controller.bind("a", true, true, SurfaceAgentStatus.IDLE)
        settle()
        for (unreadable in listOf<suspend (JsonObject) -> JsonElement>({ buildJsonObject { put("mode", JsonNull) } }, { error("offline") })) {
            f.controller.refreshMode(); settle()
            assertEquals("plan", f.controller.state.value.mode)
            val readable = reply
            reply = unreadable
            f.controller.refreshMode(); settle()
            assertNull(f.controller.state.value.mode)
            assertNull(f.controller.state.value.error)
            reply = readable
        }
        assertEquals(R.string.chat_permission_unknown, app.cmuxpocket.chat.ui.otherModeLabel(null))
    }
}
