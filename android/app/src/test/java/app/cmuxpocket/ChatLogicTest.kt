package app.cmuxpocket

import app.cmuxpocket.chat.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import app.cmuxpocket.protocol.SurfaceInfo
import app.cmuxpocket.ui.SurfaceAgentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLogicTest {
    private fun user(id: String, t: String) = ChatItem(id, "user", text = t)
    private fun text(id: String, t: String) = ChatItem(id, "text", text = t)
    private fun think(id: String, secs: Int?, t: String? = null) = ChatItem(id, "thinking", seconds = secs, text = t)
    private fun tool(id: String, name: String = "Bash", summary: String = "ls") =
        ChatItem(id, "tool", toolId = "t-$id", name = name, summary = summary, input = "{}")
    private fun result(id: String, forTool: String, ok: Boolean = true, t: String = "out") =
        ChatItem(id, "tool_result", toolId = "t-$forTool", ok = ok, text = t, lines = 1)

    @Test fun slashMenuListsPrefixMatchesThenNamesContainingTheQuery() {
        val cmds = listOf("pr-comments", "copy", "help", "compact").map { SlashCommand(it, "") }
        assertEquals(listOf("copy", "compact", "pr-comments"), slashMatches("/co", cmds).map { it.name })
        assertEquals(listOf("copy", "compact", "pr-comments"), slashMatches("/CO", cmds).map { it.name })
        assertEquals(cmds, slashMatches("/", cmds))
        val co = slashMatches("/co").map { it.name }
        assertTrue(co.containsAll(listOf("compact", "copy", "context")) && co.all { it.startsWith("co") })
    }

    @Test fun slashMenuClosesWithoutAMatchOrAfterAWord() {
        listOf("", "co", "hi /co", "/zzz", "//co", "/compact ", "/co\n", " /co").forEach {
            assertTrue(it, slashMatches(it).isEmpty())
        }
    }

    @Test fun fileToolDiffReachesTheToolRowAndIsOptional() {
        val json = Json { ignoreUnknownKeys = true }
        val edit = json.decodeFromString<ChatItem>(
            """{"id":"a:0","kind":"tool","tool_id":"t1","name":"Edit","summary":"c.rs","input":"/a/c.rs",""" +
                """"diff":{"add":2,"del":1,"lines":[" x","-y","+z","@","+w"],"more":4}}""",
        )
        assertEquals(ChatDiff(2, 1, listOf(" x", "-y", "+z", "@", "+w"), 4), edit.diff)
        // Gateways before diffs send none; diffs of old items keep only the counts.
        assertNull(json.decodeFromString<ChatItem>("""{"id":"b:0","kind":"tool","name":"Edit","input":"{}"}""").diff)
        val old = json.decodeFromString<ChatItem>("""{"id":"c:0","kind":"tool","name":"Write","diff":{"add":3,"del":0,"more":3}}""")
        assertEquals(ChatDiff(add = 3, more = 3), old.diff)
        val tool = (buildChatRows(listOf(edit), SurfaceAgentStatus.IDLE, emptyList()).single() as ChatRow.Tools).tools.single()
        assertEquals(edit.diff, tool.diff)
        assertEquals("修改檔案：c.rs", toolLabel(tool))
        assertEquals("修改檔案：m.rs", toolLabel(tool.copy(name = "MultiEdit", summary = "m.rs")))
    }

    @Test fun foldedPromptCannotBeAnswered() {
        val long = (1..PROMPT_BODY_LINES + 1).joinToString("\n") { "line $it" }
        assertFalse(promptAnswerable(long, expanded = false))
        assertTrue(promptAnswerable(long, expanded = true))
        assertTrue(promptAnswerable((1..PROMPT_BODY_LINES).joinToString("\n"), expanded = false))
        assertTrue(promptAnswerable("", expanded = false))
    }

    @Test fun onlyARefusedAnswerToTheSameQuestionAndBodyKeepsTheCardOpen() {
        fun prompt(id: String, question: String = "Do you want to proceed?", body: String = "rm -r build") = ChatPrompt(id, question, body, emptyList())
        val old = prompt("p1")
        assertEquals("p1", promptFoldKey(null, null, old, refused = false))
        // The next dialog after an accepted answer starts folded, even with the same question.
        assertEquals("p2", promptFoldKey(old, "p1", prompt("p2"), refused = false))
        assertEquals("p1", promptFoldKey(old, "p1", prompt("p2"), refused = true))
        assertEquals("p2", promptFoldKey(old, "p1", prompt("p2", "Do you want to create a.md?"), refused = true))
        // Every Bash dialog asks the same question; another command must be read first.
        assertEquals("p2", promptFoldKey(old, "p1", prompt("p2", body = "rm -r src"), refused = true))
        // The same text wrapped at another width is still the same text.
        assertEquals("p1", promptFoldKey(old, "p1", prompt("p2", "Do you want to\n proceed?", "rm -r\n  build"), refused = true))
        // Reading the kept dialog again does not fold it.
        assertEquals("p1", promptFoldKey(prompt("p2"), "p1", prompt("p2"), refused = false))
        assertNull(promptFoldKey(old, "p1", null, refused = true))
    }

    @Test fun mergeDedupesAndKeepsOrder() {
        val cur = listOf(user("a", "1"), text("b", "2"))
        val out = mergeChatItems(cur, listOf(text("b", "2x"), text("c", "3")), reset = false)
        assertEquals(listOf("a", "b", "c"), out.map { it.id })
        assertEquals("2x", out[1].text)
        assertEquals(listOf("c"), mergeChatItems(cur, listOf(text("c", "3")), reset = true).map { it.id })
    }

    @Test fun toolsMergeAndThinkingSums() {
        val items = listOf(
            user("u", "go"), think("k1", 2, "a"), tool("t1"), result("r1", "t1"),
            think("k2", 3, "b"), tool("t2"), result("r2", "t2", ok = false), text("x", "done"),
        )
        val rows = buildChatRows(items, SurfaceAgentStatus.IDLE, emptyList())
        assertEquals(4, rows.size)
        val th = rows[1] as ChatRow.Thinking
        assertEquals(5, th.seconds)
        assertEquals("a\n\nb", th.text)
        val tools = rows[2] as ChatRow.Tools
        assertEquals(listOf(ChatToolState.DONE, ChatToolState.FAILED), tools.tools.map { it.state })
    }

    @Test fun compactSummaryIsItsOwnRowAndUnknownKindsAreDropped() {
        val wire = """[{"id":"c:0","kind":"compactSummary","text":"# S","timestamp":"2026-12-04T09:43:09.885Z"},
            {"id":"n:0","kind":"futureKind","text":"x","extra":{"a":1}}]"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<List<ChatItem>>(wire)
        val items = listOf(think("k1", 1), tool("t1")) + decoded + listOf(think("k2", 2), tool("t2"), result("r2", "t2"))
        val rows = buildChatRows(items, SurfaceAgentStatus.IDLE, emptyList())
        assertEquals(
            listOf(ChatRow.Thinking::class, ChatRow.Tools::class, ChatRow.Summary::class, ChatRow.Thinking::class, ChatRow.Tools::class),
            rows.map { it::class },
        )
        assertEquals(ChatRow.Summary("c:0#summary", "# S", "2026-12-04T09:43:09.885Z"), rows[2])
        // The summary ends the tool run before it: the earlier tool has no result, so it stopped.
        assertEquals(ChatToolState.STOPPED, (rows[1] as ChatRow.Tools).tools.single().state)
    }

    @Test fun narrationIsItsOwnRowBetweenToolRuns() {
        val items = listOf(
            think("k1", 2, "a"), tool("t1"), result("r1", "t1"),
            ChatItem("n", "narration", text = "A 完成，接著做 B。"),
            think("k2", 3), tool("t2"), result("r2", "t2"), text("x", "done"),
        )
        val rows = buildChatRows(items, SurfaceAgentStatus.IDLE, emptyList())
        assertEquals(
            listOf(ChatRow.Thinking::class, ChatRow.Tools::class, ChatRow.Narration::class, ChatRow.Thinking::class, ChatRow.Tools::class, ChatRow.Assistant::class),
            rows.map { it::class },
        )
        assertEquals(ChatRow.Narration("n#narration", "A 完成，接著做 B。"), rows[2])
        // Not merged into either thinking line, and each tool run keeps its own tool.
        assertEquals(listOf("a", ""), listOf(rows[0], rows[3]).map { (it as ChatRow.Thinking).text })
        assertEquals(listOf("t-t1", "t-t2"), listOf(rows[1], rows[4]).map { (it as ChatRow.Tools).tools.single().id })
        // A narration is not the reply that ends the turn.
        assertEquals(setOf("x#text"), finishedReplyKeys(rows, SurfaceAgentStatus.IDLE))
    }

    @Test fun thinkingWithoutSecondsIsNull() {
        val rows = buildChatRows(listOf(think("k", null, "x")), SurfaceAgentStatus.IDLE, emptyList())
        assertNull((rows[0] as ChatRow.Thinking).seconds)
    }

    @Test fun runningToolSplitsOutAndStatesDependOnStatus() {
        val items = listOf(user("u", "go"), tool("t1"), result("r1", "t1"), tool("t2"))
        val working = buildChatRows(items, SurfaceAgentStatus.WORKING, emptyList())
        assertEquals(3, working.size)
        assertEquals(ChatToolState.RUNNING, (working[2] as ChatRow.Tools).tools.single().state)
        val needs = buildChatRows(items, SurfaceAgentStatus.NEEDS_INPUT, emptyList())
        assertEquals(ChatToolState.WAITING, (needs[2] as ChatRow.Tools).tools.single().state)
        val idle = buildChatRows(items, SurfaceAgentStatus.IDLE, emptyList())
        assertEquals(ChatToolState.STOPPED, (idle[2] as ChatRow.Tools).tools.single().state)
    }

    @Test fun statusFlapsNeverMoveRows() {
        val turn = listOf(user("u", "go"), text("a", "1"), think("k", 1), tool("t1"), result("r1", "t1"), tool("t2"), result("r2", "t2"), text("b", "2"))
        for (n in 1..turn.size) {
            val layouts = SurfaceAgentStatus.entries.map { st ->
                val rows = buildChatRows(turn.take(n), st, listOf("queued"))
                rows.map { it.key to (it as? ChatRow.Tools)?.tools?.size } to replyFooterKeys(rows)
            }
            assertEquals("after $n items", 1, layouts.toSet().size)
        }
    }

    @Test fun toolCallsKeepTwoLinesUntilTheSegmentEnds() {
        val items = mutableListOf(tool("t1"), result("r1", "t1", t = "saved /tmp/a.png"))
        val keys = mutableSetOf<List<String>>()
        for (i in 2..4) for (item in listOf(tool("t$i"), result("r$i", "t$i", t = "saved /tmp/$i.png"))) {
            items += item
            val rows = buildChatRows(items, SurfaceAgentStatus.WORKING, emptyList())
            keys += rows.map { it.key }
            assertEquals(items.count { it.kind == "tool_result" }, (rows[0] as ChatRow.Tools).files.size)
        }
        assertEquals(setOf(listOf("t1#tools", "t1#last")), keys)
        val ended = buildChatRows(items + text("x", "done"), SurfaceAgentStatus.WORKING, emptyList())
        assertEquals(listOf("t1#tools", "x#text"), ended.map { it.key })
    }

    @Test fun copyRowSpaceFollowsTheRowsOnly() {
        val items = listOf(user("u1", "go"), text("a", "1"), tool("t1"), text("b", "2"), user("u2", "more"), text("c", "3"))
        fun footers(list: List<ChatItem>) = replyFooterKeys(buildChatRows(list, SurfaceAgentStatus.WORKING, listOf("queued")))
        assertEquals(setOf("b#text", "c#text"), footers(items))
        assertEquals(setOf("b#text"), footers(items + tool("t2")))
    }

    @Test fun earlierUnfinishedToolIsStoppedEvenWhenWorking() {
        val items = listOf(tool("t1"), text("x", "hi"), user("u", "more"), tool("t2"))
        val rows = buildChatRows(items, SurfaceAgentStatus.WORKING, emptyList())
        assertEquals(ChatToolState.STOPPED, (rows[0] as ChatRow.Tools).tools.single().state)
        assertEquals(ChatToolState.RUNNING, (rows.last() as ChatRow.Tools).tools.single().state)
    }

    @Test fun onlyTheLastTextOfAFinishedTurnGetsActions() {
        val items = listOf(user("u1", "go"), text("a", "1"), tool("t1"), result("r1", "t1"), text("b", "2"), user("u2", "more"), text("c", "3"))
        fun keys(status: SurfaceAgentStatus, pending: List<String> = emptyList()) =
            finishedReplyKeys(buildChatRows(items, status, pending), status)
        assertEquals(setOf("b#text", "c#text"), keys(SurfaceAgentStatus.IDLE))
        assertEquals(setOf("b#text"), keys(SurfaceAgentStatus.WORKING))
        assertEquals(setOf("b#text"), keys(SurfaceAgentStatus.WORKING, listOf("queued")))
        assertEquals(setOf("b#text"), keys(SurfaceAgentStatus.UNKNOWN))
    }

    @Test fun keysStayStableAndUniqueWhenAppending() {
        val base = listOf(user("u", "go"), think("k", 1), tool("t1"), result("r1", "t1"), tool("t2"))
        val before = buildChatRows(base, SurfaceAgentStatus.WORKING, listOf("p"))
        val after = buildChatRows(
            base + result("r2", "t2") + tool("t3") + text("x", "hi"), SurfaceAgentStatus.WORKING, emptyList(),
        )
        assertEquals(after.size, after.map { it.key }.toSet().size)
        assertEquals(before.size, before.map { it.key }.toSet().size)
        val stable = before.dropLast(1).map { it.key }.filter { it != "t1#last" }
        assertTrue(after.map { it.key }.containsAll(stable))
    }

    @Test fun pendingBecomesTrailingUserRow() {
        val rows = buildChatRows(listOf(user("u", "a")), SurfaceAgentStatus.IDLE, listOf("p1", "p2"))
        assertEquals(listOf(false, true, true), rows.map { (it as ChatRow.User).pending })
    }

    @Test fun toolFilesSkipListingTools() {
        val items = listOf(
            tool("t1", "Bash"), result("r1", "t1", t = "saved /tmp/out.png"),
            tool("t2", "Read"), result("r2", "t2", t = "see /tmp/skip.png"),
            text("x", "report in docs/a.md"),
        )
        val rows = buildChatRows(items, SurfaceAgentStatus.IDLE, emptyList())
        assertEquals(listOf("/tmp/out.png"), (rows[0] as ChatRow.Tools).files)
        assertEquals(listOf("docs/a.md"), (rows[1] as ChatRow.Assistant).files)
    }

    private fun d(t: String) = detectFilePaths(t, 12, 3)

    @Test fun detectsPathForms() {
        assertEquals(listOf("/a/b.PNG", "~/c.jpg", "./d.md", "e.webp"), d("/a/b.PNG ~/c.jpg ./d.md e.webp"))
        assertEquals(listOf("/tmp/圖片.png"), d("產出在/tmp/圖片.png。"))
        assertEquals(listOf("我的 報告.md"), d("看 `我的 報告.md` 吧"))
        assertEquals(listOf("my shot.png"), d("![x](my shot.png)"))
        assertEquals(listOf("/a/b.md"), d("在 /a/b.md:12 裡，或（/a/b.md）"))
        assertEquals(listOf("a.png"), d("**a.png**"))
    }

    @Test fun detectsWrappedMarkdownPaths() {
        assertEquals(listOf("docs/plan.md"), d("見 [計畫](docs/plan.md)。"))
        assertEquals(listOf("docs/plan.md"), d("[plan](docs/plan.md#step-2) and [p](docs/plan.md \"Plan\")"))
        assertEquals(listOf("my notes.md"), d("[n](<my notes.md>)"))
        assertEquals(listOf("/w/STATUS.md"), d("已改成完成（`/w/STATUS.md`）。"))
        assertEquals(listOf("STATUS.md"), d("work_dir 降到 18G，STATUS.md 已改成完成。"))
        assertEquals(listOf("a/b.md"), d("(see a/b.md) 「c/d.txt」"))
        assertEquals(listOf("x.md", "y.md"), d("【x.md】《y.md》"))
        assertEquals(listOf("README.md"), d("[GIT:origin/main:README.md]"))
    }

    @Test fun markdownPreviewTitleFallsBackToNull() {
        assertEquals("Plan v2", markdownPreview("intro\n\n## **Plan** `v2`\nbody").first)
        assertNull(markdownPreview("no heading here\n(").first)
        assertNull(markdownPreview("#\n# ").first)
    }

    @Test fun promptMatchingIgnoresAttachmentsAndImageTags() {
        val up = "/Users/me/Library/Caches/cmux-pocket/uploads/20990101/7.jpg"
        assertTrue(promptMatches("好\n$up", "[Image #1]好"))
        assertTrue(promptMatches("hello   there", "hello there"))
        assertTrue(promptMatches(up, "[Image #1]"))
        assertTrue(promptMatches("long prompt text", "prompt"))
        assertTrue(!promptMatches("好", "[Image #1]"))
        assertTrue(!promptMatches("yes", "no"))
    }

    @Test fun uploadedImagesMoveFromTextToThumbnails() {
        val up = "/x/cmux-pocket/uploads/20990101/7.jpg"
        assertEquals("好" to listOf(up), splitUploadImages("好\n$up"))
        assertEquals("see /x/uploads/a.md" to emptyList<String>(), splitUploadImages("see /x/uploads/a.md"))
        val items = listOf(ChatItem("u", "user", "好", images = listOf(ChatImageRef("o9:1", "/p/a.png"), ChatImageRef("o9:2"))))
        val row = buildChatRows(items, SurfaceAgentStatus.IDLE, listOf("hi\n$up"))
        assertEquals(listOf("chat-image:o9:1|/p/a.png", "chat-image:o9:2|"), (row[0] as ChatRow.User).files)
        assertEquals(ChatRow.User("pending:0", "hi", true, listOf(up)), row[1])
        assertTrue(isImagePath("chat-image:o9:2|"))
    }

    @Test fun rejectsNonFiles() {
        assertTrue(d("see https://x.com/a.png and http://y/b.md").isEmpty())
        assertTrue(d("![](https://x.com/a.png)").isEmpty())
        assertTrue(d("rm *.png and **/x.png and `docs/*.md`").isEmpty())
        assertTrue(d("foo.md.bak a.pngx").isEmpty())
    }

    @Test fun limitsAndDedupes() {
        val text = (1..5).joinToString(" ") { "/i$it.png" } + " /i1.png /d1.md /d2.md /d3.md"
        assertEquals(listOf("/i1.png", "/i2.png", "/d1.md"), detectFilePaths(text, 2, 1))
        assertEquals(2, detectFilePaths(text, 2, 1).count { isImagePath(it) })
        assertTrue(isMarkdownPath("A.MD"))
    }

    @Test fun middleEllipsisKeepsExtension() {
        assertEquals("a.md", middleEllipsis("a.md", 10))
        val out = middleEllipsis("fg-introduction-final-report.md", 18)
        assertEquals(18, out.length)
        assertTrue(out.endsWith("report.md") && out.contains("…") && out.startsWith("fg-"))
    }

    @Test fun markdownPreviewSkipsFrontMatterAndCode() {
        val md = "---\ntitle: x\n---\n```\n# not me\n```\n# Real Title\n\nSome **bold** [link](http://x) text.\nmore\n\nsecond"
        val (title, summary) = markdownPreview(md)
        assertEquals("Real Title", title)
        assertEquals("Some bold link text. more", summary)
        assertNull(markdownPreview("just text").first)
        assertEquals(120, markdownPreview("# T\n" + "x".repeat(300)).second.length)
    }

    @Test fun truncatedToolTextIsCountedInCodePoints() {
        assertEquals(true, toolTextTruncated("x".repeat(4_000)))
        assertEquals(true, toolTextTruncated("😀".repeat(200)))
        assertEquals(false, toolTextTruncated("ls -l"))
        assertEquals(false, toolTextTruncated("x".repeat(201)))
    }

    @Test fun toolLabels() {
        fun t(name: String, st: ChatToolState) = ChatTool("i", name, "s", "", st)
        assertEquals("讀取檔案：s", toolLabel(t("Read", ChatToolState.DONE)))
        assertEquals("正在執行指令：s", toolLabel(t("Bash", ChatToolState.RUNNING)))
        assertEquals("正在執行：s", toolLabel(t("WebFetch", ChatToolState.RUNNING)))
        assertEquals("等你許可：修改檔案", toolLabel(t("Edit", ChatToolState.WAITING)))
        assertEquals("等你許可：WebFetch", toolLabel(t("WebFetch", ChatToolState.WAITING)))
        assertEquals("s", toolLabel(t("WebFetch", ChatToolState.DONE)))
    }

    @Test fun composeMessageAppendsPaths() {
        assertEquals("hi\n/a.png\n/b.md", composeMessage("hi", listOf("/a.png", "/b.md")))
        assertEquals("/a.png", composeMessage("  ", listOf("/a.png")))
    }

    @Test fun defaultChatModeOnlyForClaude() {
        fun s(kind: String?, state: String?, dead: Boolean = false) =
            SurfaceInfo(id = "s", agentKind = kind, agentState = state, dead = dead)
        assertTrue(defaultChatMode(s("claude", "working")))
        assertTrue(defaultChatMode(s("claude", "idle")))
        // A lifecycle the Gateway has not merged yet still defaults to chat; only a dead agent does not.
        assertTrue(defaultChatMode(s("claude", null)))
        assertTrue(defaultChatMode(s("claude", "unrecognised")))
        assertFalse(defaultChatMode(s("claude", "working", dead = true)))
        assertFalse(defaultChatMode(s("codex", "working")))
        assertFalse(defaultChatMode(s(null, "working")))
    }

    @Test fun modelAliasAndModelSetResult() {
        assertEquals("sonnet", modelAlias("claude-sonnet-5-5"))
        assertEquals("opus[1m]", modelAlias("claude-opus-5-5[1m]"))
        assertEquals(listOf("opus", "opus[1m]", "sonnet", "haiku", "fable"), MODEL_OPTIONS)
        assertEquals("opus[1m]", currentModelOption("claude-opus-5-5", "opus[1m]"))
        assertEquals("opus", currentModelOption("claude-opus-5-5", "opus"))
        assertNull(currentModelOption("claude-opus-5-5", null))
        assertNull(currentModelOption("claude-opus-5-5", "sonnet[1m]"))
        assertEquals("haiku", currentModelOption("claude-haiku-5-5", null))
        assertEquals("Opus（1M）", modelOptionLabel("opus[1m]"))
        assertEquals("Haiku", modelOptionLabel("haiku"))
        assertNull(modelAlias("gpt"))
        assertNull(modelAlias(null))
        val r = kotlinx.serialization.json.buildJsonObject { put("model", "claude-haiku-5"); put("effort", kotlinx.serialization.json.JsonNull) }
        assertEquals("claude-haiku-5" to "max", modelSetResult(r, "max"))
        val r2 = kotlinx.serialization.json.buildJsonObject { put("model", "m"); put("effort", "low") }
        assertEquals("m" to "low", modelSetResult(r2, "max"))
    }

    @Test fun catalogModelsDecodeAndMatchTheTranscriptId() {
        val models = Json { ignoreUnknownKeys = true }.decodeFromString<List<ChatModel>>(
            """[{"id":"claude-opus-5","name":"Opus 5"},{"id":"claude-opus-5-6","name":"Opus 5.6","efforts":["low","xhigh"],"default_effort":"low","new":1},{"id":"claude-haiku-4-5-20251001"}]""",
        )
        assertEquals(ChatModel("claude-opus-5", "Opus 5"), models[0])
        assertEquals("low", models[1].defaultEffort)
        assertEquals("claude-haiku-4-5-20251001", models[2].name)
        fun match(id: String?) = currentModel(models, id)?.id
        assertEquals("claude-opus-5", match("claude-opus-5"))
        assertEquals("claude-opus-5-6", match("claude-opus-5-6[1m]"))
        assertEquals("claude-opus-5-6", match("claude-opus-5-6-20261101[1m]"))
        assertEquals("claude-haiku-4-5-20251001", match("claude-haiku-4-5"))
        assertNull(match("claude-opus-5-7"))
        assertNull(currentModel(models.drop(1), "claude-opus-5"))
        assertNull(match(null))
        assertEquals(listOf("Low", "Medium", "High", "Extra", "Max", "turbo"), (EFFORTS + "turbo").map(::effortLabel))
    }

    @Test fun mcpServersParseAndReconnectability() {
        val o = Json.parseToJsonElement("""{"servers":[{"name":"a","status":"connected","detail":"26 tools"},{"name":"b","status":"needs_auth"},{"status":"x"}]}""").jsonObject
        assertEquals(listOf(McpServer("a", "connected", "26 tools"), McpServer("b", "needs_auth", "")), parseMcpServers(o))
        assertTrue(mcpCanReconnect("failed") && mcpCanReconnect("connected") && mcpCanReconnect("pending"))
        assertFalse(mcpCanReconnect("needs_auth") || mcpCanReconnect("disabled"))
    }

    @Test fun downloadablePathsAreFilesNotCommandsOrUrls() {
        assertEquals("/Users/me/out.zip", downloadablePath("/Users/me/out.zip"))
        assertEquals("~/notes/todo", downloadablePath("~/notes/todo"))
        assertEquals("a/b.zip", downloadablePath("a/b.zip"))
        assertEquals("build.gradle", downloadablePath(" build.gradle "))
        assertEquals("src/Main.kt", downloadablePath("src/Main.kt:42"))
        assertEquals("src/Main.kt", downloadablePath("src/Main.kt:42:7"))
        assertEquals("/Users/me/My File.zip", downloadablePath("/Users/me/My File.zip"))
        assertEquals("app/(tabs)/[id].tsx", downloadablePath("app/(tabs)/[id].tsx"))
        for (no in listOf(
            "https://example.com/a.zip", "localhost:3000/x.js", "src/**/*.kt", "*.md", "git status", "cd a/b.sh",
            "/clear", "/loop 5m", "feat/chat-tab", ".env", ".git/config", "a/.ssh/id.pub", "--no-daemon",
            "@types/node.js", "v1.2", "src/", "foo.bar()", "a=b.txt", "", "~",
        )) assertFalse(no, isDownloadablePath(no))
    }

    @Test fun downloadablePathAtReadsThePathUnderTheFinger() {
        assertEquals("/tmp/a.zip", downloadablePathAt("看 /tmp/a.zip 這個", 5))
        assertNull(downloadablePathAt("看 /tmp/a.zip 這個", 0))
        assertNull(downloadablePathAt("看 /tmp/a.zip 這個", 13))
        // Chinese text stuck to both ends of the path.
        assertEquals("/tmp/a.zip", downloadablePathAt("檔案在/tmp/a.zip裡", 6))
        assertEquals("~/out/app.apk", downloadablePathAt("放在~/out/app.apk。", 5))
        assertEquals("src/Main.kt", downloadablePathAt("見 src/Main.kt:42 那行", 4))
        assertEquals("report.pdf", downloadablePathAt("打開 report.pdf 看", 5))
        assertNull(downloadablePathAt("見 https://example.com/a.zip", 12))
        assertNull(downloadablePathAt("比對 src/*.kt 全部", 5))
        assertNull(downloadablePathAt("e.g. this and/or that", 1))
        assertNull(downloadablePathAt("e.g. this and/or that", 12))
    }

    @Test fun downloadablePathAtTakesOneLetterExtensionsAndBracketsInNames() {
        assertEquals("main.c", downloadablePathAt("編譯 main.c 看看", 4))
        assertEquals("util.h", downloadablePathAt("see util.h.", 6))
        for (prose in listOf("e.g", "i.e.", "a.k.a", "U.S.A")) assertNull(prose, downloadablePathAt("the $prose thing", 5))

        // Any character of the name gives the whole path, the brackets included.
        for ((text, path) in listOf(
            "放在 /tmp/a(b).zip 裡" to "/tmp/a(b).zip",
            "檔案在/tmp/a(b).zip裡" to "/tmp/a(b).zip",
            "(見 /tmp/a(b).zip)" to "/tmp/a(b).zip",
            "(/tmp/a(b).zip)." to "/tmp/a(b).zip",
            "改 app/(tabs)/[id].tsx:12 那行" to "app/(tabs)/[id].tsx",
            "存成 report[1].pdf。" to "report[1].pdf",
        )) {
            val start = text.indexOf(path)
            for (i in start until start + path.length) assertEquals("$text @$i", path, downloadablePathAt(text, i))
        }
        // Brackets around a path, or before it, are not part of it.
        assertEquals("/tmp/a.zip", downloadablePathAt("(/tmp/a.zip)", 3))
        assertEquals("/tmp/a.zip", downloadablePathAt("[/tmp/a.zip]", 3))
        assertEquals("config.json", downloadablePathAt("讀取(config.json)", 5))
        assertEquals("/tmp/a.zip", downloadablePathAt("open(/tmp/a.zip)", 8))
        assertNull(downloadablePathAt("f(x) and [1]", 1))
    }

    @Test fun downloadablePathAtNeverCutsAPathAtABracket() {
        // Every character of the word, the text around the path included, gives the whole path.
        for ((text, path) in listOf(
            "存成(/tmp/a(b).zip)" to "/tmp/a(b).zip",
            "存成[/tmp/a[b].zip]" to "/tmp/a[b].zip",
            "存成(/tmp/a[b].zip)吧" to "/tmp/a[b].zip",
            "(存成[/tmp/a(b).zip])." to "/tmp/a(b).zip",
            "(~/out/a(1)/b[2].tar.gz)" to "~/out/a(1)/b[2].tar.gz",
            "open(/tmp/a.zip)" to "/tmp/a.zip",
            "Read(src/main(1).kt)" to "src/main(1).kt",
            "[notes](docs/a(1).md)" to "docs/a(1).md",
            "讀取(config.json)後" to "config.json",
            "報告(1).pdf" to "報告(1).pdf",
            "a.c" to "a.c",
        )) for (i in text.indices) assertEquals("$text @$i", path, downloadablePathAt(text, i))

        // Inside a sentence: the path at every character of it, and never a piece of it anywhere.
        for ((text, path) in listOf(
            "已經 存成(/tmp/a(b).zip) 了" to "/tmp/a(b).zip",
            "已經存成[/tmp/a[b].zip]，請看" to "/tmp/a[b].zip",
            "(see /tmp/a(b).zip)" to "/tmp/a(b).zip",
            "編譯 a.c 看看" to "a.c",
            "改 lib/a.c:12。" to "lib/a.c",
        )) {
            val start = text.indexOf(path)
            for (i in text.indices) {
                val got = downloadablePathAt(text, i)
                if (i in start until start + path.length) assertEquals("$text @$i", path, got) else assertTrue("$text @$i: $got", got == null || got == path)
            }
        }

        // Unclear is no menu: an open bracket, a note stuck behind the name, a path in front of the brackets.
        for (text in listOf("存成(/tmp/a(b).zip", "存成[~/a.zip", "a.zip(3MB)", "dir/x(y.zip)", "f(a)(b)", "存成(/tmp/a[b).zip]")) {
            for (i in text.indices) assertNull("$text @$i", downloadablePathAt(text, i))
        }

        // One letter on each side of the dot: a file, unless it is a known abbreviation or a dot follows.
        for (prose in listOf("e.g", "e.g.", "i.e", "i.e.,", "a.k.a", "A.K.A.", "U.S", "p.m", "a.c.")) {
            for (i in 4 until 4 + prose.length) assertNull("$prose @$i", downloadablePathAt("the $prose thing", i))
        }
        assertEquals("x.h", downloadablePathAt("include x.h, then", 9))
    }

    @Test fun downloadablePathAtTakesTheTappedOfSeveralBracketedPaths() {
        // Each path at every character of its own bracket pair (the brackets too), and no menu anywhere else in the word.
        for ((text, paths) in listOf(
            "輸出(a.zip)(b.zip)" to listOf("a.zip", "b.zip"),
            "(a.zip)(b.zip)" to listOf("a.zip", "b.zip"),
            "(a.zip)(b.zip)." to listOf("a.zip", "b.zip"),
            "見(/tmp/a.zip)[b.zip](c/d(1).kt)吧" to listOf("/tmp/a.zip", "b.zip", "c/d(1).kt"),
            "(輸出(a.zip)(b.zip))" to listOf("a.zip", "b.zip"),
            "(見(a.zip)(b.zip)" to listOf("a.zip", "b.zip"),
            "f(a.zip)(b)" to listOf("a.zip"),
            // A file name in front of the bracket: only the tapped one, never the other.
            "a.zip(b.zip)" to listOf("b.zip"),
            // Something other than Chinese behind, or a path in front: unclear.
            "(a.zip)x(b.zip)" to listOf("b.zip"),
            "dir/x(a.zip)(b.zip)" to emptyList(),
            // Unclear inside its pair: no menu there, never the neighbour.
            "輸出(a.zip(b.zip))(c.zip)" to listOf("b.zip", "c.zip"),
        )) for (i in text.indices) {
            val expected = paths.firstOrNull { p -> text.lastIndexOf(p).let { i in it - 1..it + p.length } }
            assertEquals("$text @$i", expected, downloadablePathAt(text, i))
        }
        // One bracketed path that ends the word still speaks for all of it, a link's label included.
        for (i in "[notes](docs/a.md)".indices) assertEquals("docs/a.md", downloadablePathAt("[notes](docs/a.md)", i))
    }

    @Test fun realFilePathOfTranscriptImages() {
        assertEquals("/up/a.png", realFilePath(chatImagePath(ChatImageRef("r1", "/up/a.png"))))
        assertEquals("", realFilePath(chatImagePath(ChatImageRef("r1"))))
        assertEquals("a/b.zip", realFilePath("a/b.zip"))
    }
}
