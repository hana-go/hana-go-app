package com.hanago.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拿 2026-12-19 真机 1.5.118-beta 实测抓到的原始 JSON 的结构（字段名与取值形态原样）验解析；
 * 里面的会话 id、路径、对话文本换成合成值，真实标识不入库。
 */
class HanaClientParseTest {

    private val sessionPath = "/root/.hanako/agents/hanako/sessions/2026-01-01T00-00-00-000Z_00000000-0000-0000-0000-000000000000.jsonl"
    private val sessionId = "sess_test_000000000000000000000000"

    @Test
    fun parsesStatusAndTurnEnd() {
        val status = HanaClient.parseEvent(
            """{"type":"status","requestId":"s_test_1","modelStep":1,"isStreaming":true,"sessionPath":"$sessionPath","streamId":"s_test_1","studioId":"studio_test"}"""
        )
        assertTrue(status is HanaEvent.Status)
        status as HanaEvent.Status
        assertEquals(1, status.modelStep)
        assertTrue(status.isStreaming)
        assertEquals("s_test_1", status.streamId)

        val end = HanaClient.parseEvent(
            """{"type":"stream_turn_end","turnInputEntryId":"u1","userEntryId":"u1","assistantEntryId":"a1","sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_step2","seq":116,"requestId":"s_test_1","modelStep":2,"studioId":"studio_test"}"""
        )
        assertTrue(end is HanaEvent.TurnEnd)
        end as HanaEvent.TurnEnd
        assertEquals("a1", end.assistantEntryId)
        assertEquals("u1", end.userEntryId)
        assertEquals(2, end.modelStep)
        assertEquals("s_test_1", end.requestId)
    }

    @Test
    fun parsesTextThinkingAndMoodDeltas() {
        val text = HanaClient.parseEvent(
            """{"type":"text_delta","delta":"收到","sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_1","requestId":"s_test_1","seq":113}"""
        ) as HanaEvent.TextDelta
        assertEquals("收到", text.delta)
        assertEquals("s_test_1", text.requestId)

        val thinking = HanaClient.parseEvent(
            """{"type":"thinking_delta","delta":"The","sessionPath":"$sessionPath","streamId":"s_test_1","requestId":"s_test_1","seq":3}"""
        ) as HanaEvent.ThinkingDelta
        assertEquals("The", thinking.delta)

        val mood = HanaClient.parseEvent(
            """{"type":"mood_text","delta":"Vibe","sessionPath":"$sessionPath","sessionId":"$sessionId"}"""
        ) as HanaEvent.MoodDelta
        assertEquals("Vibe", mood.delta)

        assertTrue(HanaClient.parseEvent("""{"type":"thinking_start","sessionPath":"$sessionPath","streamId":"s_test_1"}""") is HanaEvent.ThinkingStart)
        assertTrue(HanaClient.parseEvent("""{"type":"thinking_end","sessionPath":"$sessionPath","streamId":"s_test_1"}""") is HanaEvent.ThinkingEnd)
    }

    @Test
    fun parsesToolStartAndEnd() {
        val start = HanaClient.parseEvent(
            """{"type":"tool_start","id":"call_1","name":"exec_command","args":{"cmd":"ls -la /tmp"},"sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_1","requestId":"s_test_1","seq":44}"""
        ) as HanaEvent.ToolStart
        assertEquals("call_1", start.id)
        assertEquals("exec_command", start.name)
        assertNotNull(start.argsJson)
        assertTrue(start.argsJson!!.contains("ls -la"))
        assertEquals("s_test_1", start.requestId)

        val end = HanaClient.parseEvent(
            """{"type":"tool_end","id":"call_2","name":"ls","status":"succeeded","success":true,"sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_step2","seq":13,"requestId":"s_test_1","modelStep":2}"""
        ) as HanaEvent.ToolEnd
        assertEquals("ls", end.name)
        assertEquals("succeeded", end.status)
        assertTrue(end.ok)
        assertEquals(null, end.error)

        val failed = HanaClient.parseEvent(
            """{"type":"tool_end","id":"call_1","name":"exec_command","status":"failed","success":false,"error":"[Command failed: EXEC_COMMAND_EXIT_NONZERO] sandbox","sessionPath":"$sessionPath"}"""
        ) as HanaEvent.ToolEnd
        assertFalse(failed.ok)
        assertTrue(failed.error!!.startsWith("[Command failed"))

        // 只带 status 不带 success 时按 status 判定，不能误判成失败
        val statusOnly = HanaClient.parseEvent(
            """{"type":"tool_end","id":"call_3","name":"ls","status":"succeeded","sessionPath":"$sessionPath"}"""
        ) as HanaEvent.ToolEnd
        assertTrue(statusOnly.ok)
        assertEquals("succeeded", statusOnly.status)
    }

    @Test
    fun parsesUserMessageAndListStatus() {
        val user = HanaClient.parseEvent(
            """{"type":"session_user_message","clientMessageId":"client-user-1","inputId":"input-1","message":{"text":"你好","timestamp":1797673411672,"deskContext":null,"source":"desktop"},"sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_1","seq":1}"""
        ) as HanaEvent.UserMessage
        assertEquals("你好", user.text)
        assertEquals(1797673411672L, user.timestamp)
        assertEquals("input-1", user.inputId)
        assertEquals("client-user-1", user.clientMessageId)

        val ls = HanaClient.parseEvent(
            """{"type":"session_list_status","sessionPath":"$sessionPath","sessionId":"$sessionId","listStatus":{"epoch":"e1","revision":15,"isStreaming":true,"hasActiveBackgroundWork":false,"unreadStreamId":null},"studioId":"studio_test"}"""
        ) as HanaEvent.SessionListStatus
        assertEquals(15L, ls.revision)
        assertTrue(ls.isStreaming)
        assertEquals(null, ls.unreadStreamId)
    }

    @Test
    fun parsesErrorInvalidAndUnknown() {
        val err = HanaClient.parseEvent(
            """{"type":"error","code":"internal_contract","message":"session identity required","sessionPath":"$sessionPath"}"""
        ) as HanaEvent.ErrorEvent
        assertEquals("internal_contract", err.code)
        assertEquals("session identity required", err.message)

        val invalid = HanaClient.parseEvent("not json at all")
        assertTrue(invalid is HanaEvent.Other)
        assertEquals("invalid", (invalid as HanaEvent.Other).type)

        val other = HanaClient.parseEvent("""{"type":"session_title","sessionPath":"$sessionPath","title":"x"}""")
        assertTrue(other is HanaEvent.Other)
        assertEquals("session_title", (other as HanaEvent.Other).type)
    }

    @Test
    fun parsesStreamResume() {
        val raw = """{"type":"stream_resume","sessionPath":"$sessionPath","sessionId":"$sessionId","streamId":"s_test_1","sinceSeq":586,"nextSeq":643,"reset":false,"truncated":false,"isStreaming":true,"runtimeIsStreaming":true,"events":[{"seq":587,"ts":1797673411672,"event":{"type":"text_delta","delta":"好"}},{"seq":588,"event":{"type":"tool_start","id":"call_1","name":"ls","args":{"path":"/tmp"}}}]}"""
        val r = HanaClient.parseEvent(raw) as HanaEvent.StreamResume
        assertEquals("s_test_1", r.streamId)
        assertEquals(586L, r.sinceSeq)
        assertEquals(643L, r.nextSeq)
        assertFalse(r.reset)
        assertFalse(r.truncated)
        assertTrue(r.isStreaming)
        assertTrue(r.runtimeIsStreaming == true)
        assertEquals(2, r.events.size)
        val first = r.events[0]
        assertEquals(587L, first.seq)
        assertNotNull(first.ts)
        // 重放的内层事件本身不带信封，解析时要补上外层的 sessionPath / streamId
        val delta = first.event as HanaEvent.TextDelta
        assertEquals("好", delta.delta)
        assertEquals(sessionPath, delta.sessionPath)
        assertEquals("s_test_1", delta.streamId)
        val tool = r.events[1].event as HanaEvent.ToolStart
        assertEquals("ls", tool.name)
        assertEquals(sessionPath, tool.sessionPath)
    }

    @Test
    fun parsesFrameWithEnvelopeSeq() {
        val f = HanaClient.parseFrame(
            """{"type":"text_delta","delta":"x","sessionPath":"$sessionPath","streamId":"s_test_1","seq":113}"""
        )
        assertEquals(113L, f.seq)
        assertEquals("s_test_1", f.streamId)
        assertEquals(sessionPath, f.sessionPath)
        assertTrue(f.event is HanaEvent.TextDelta)

        val none = HanaClient.parseFrame("""{"type":"thinking_start","sessionPath":"$sessionPath"}""")
        assertEquals(null, none.seq)
        assertEquals(null, none.streamId)

        val invalid = HanaClient.parseFrame("not json")
        assertEquals(null, invalid.seq)
        assertTrue(invalid.event is HanaEvent.Other)
    }

    @Test
    fun buildsPromptJson() {
        val o = JSONObject(HanaClient.promptJson(sessionPath, sessionId, "你好"))
        assertEquals("prompt", o.getString("type"))
        assertEquals(sessionPath, o.getString("sessionPath"))
        assertEquals(sessionId, o.getString("sessionId"))
        assertEquals("你好", o.getString("text"))
        assertFalse(o.has("clientMessageId"))

        val withId = JSONObject(HanaClient.promptJson(sessionPath, sessionId, "hi", "client-user-1"))
        assertEquals("client-user-1", withId.getString("clientMessageId"))

        val refs = listOf(UploadedFile(fileId = "sf_1", label = "a.txt", sessionId = sessionId, sessionPath = sessionPath))
        val withFiles = JSONObject(HanaClient.promptJson(sessionPath, sessionId, "看这个", fileRefs = refs))
        val arr = withFiles.getJSONArray("sessionFileRefs")
        assertEquals(1, arr.length())
        val one = arr.getJSONObject(0)
        assertEquals("sf_1", one.getString("fileId"))
        assertEquals("attachment", one.getString("kind"))
        assertEquals(sessionId, one.getString("sessionId"))
        assertEquals(sessionPath, one.getString("sessionPath"))
        assertEquals("a.txt", one.getString("label"))
    }

    @Test
    fun parsesSessionListEntry() {
        val s = HanaClient.parseSession(
            JSONObject(
                """{"path":"$sessionPath","sessionId":"$sessionId","title":null,"firstMessage":"","modified":"2026-12-19T09:38:13.086Z","revision":"425:1797673093209.6038","messageCount":0,"cwd":"/root/OH-WorkSpace/hanako","agentId":"hanako","agentName":"Hanako","listStatus":{"epoch":"e1","revision":1,"isStreaming":false,"hasActiveBackgroundWork":false,"unreadStreamId":null},"namespace":"home","relation":"root"}"""
            )
        )
        assertEquals(sessionId, s.sessionId)
        assertEquals(null, s.title)
        assertEquals("Hanako", s.agentName)
        assertFalse(s.isStreaming)
    }

    @Test
    fun parsesMessagesPageWithToolCalls() {
        val page = HanaClient.parseMessagesPage(
            JSONObject(
                """{"messages":[
                  {"id":"0","sourceIndex":1,"entryId":"u1","role":"user","content":"你好","timestamp":"2026-12-19T09:43:31.715Z","inputId":"input-1"},
                  {"id":"3","sourceIndex":5,"entryId":"a1","role":"assistant","content":"","thinking":"","toolCalls":[{"id":"call_2","name":"ls","args":{"path":"/tmp"},"status":"succeeded","success":true}],"timestamp":"2026-12-19T09:44:00.000Z"}
                ],"blocks":[],"todos":null,"hasMore":true,"sessionFiles":[],"revision":"2896:1797673413553.6038"}"""
            )
        )
        assertEquals("2896:1797673413553.6038", page.revision)
        assertTrue(page.hasMore)
        assertEquals(2, page.messages.size)
        val user = page.messages[0]
        assertEquals("user", user.role)
        assertEquals("你好", user.content)
        val assistant = page.messages[1]
        assertEquals("assistant", assistant.role)
        assertEquals(1, assistant.toolCalls.size)
        assertEquals("ls", assistant.toolCalls[0].name)
        assertEquals(true, assistant.toolCalls[0].success)
        assertTrue(assistant.toolCalls[0].argsJson!!.contains("/tmp"))
    }

    @Test
    fun parsesEmptyOrMissingMessagesPage() {
        val empty = HanaClient.parseMessagesPage(JSONObject("""{"messages":[],"hasMore":false}"""))
        assertEquals(0, empty.messages.size)
        assertFalse(empty.hasMore)
        assertEquals(null, empty.revision)

        val missing = HanaClient.parseMessagesPage(JSONObject("""{}"""))
        assertEquals(0, missing.messages.size)
        assertFalse(missing.hasMore)
        assertEquals(0, missing.blocks.size)
    }

    @Test
    fun parsesCardBlocks() {
        val page = HanaClient.parseMessagesPage(
            JSONObject(
                """{"messages":[{"id":"1","role":"assistant","content":"ok"}],"blocks":[
                  {"type":"interactive_card","cardId":"c_pkg","title":"标题卡","packageRef":{"fileId":"sf_1","sessionId":"$sessionId","sessionPath":"$sessionPath","entryName":"index.html"},"afterIndex":1,"sourceIndex":2},
                  {"type":"interactive_card","cardId":"c_code","title":"代码卡","code":"<div>hi</div>"},
                  {"type":"some_other_block","cardId":"ignored"},
                  {"type":"interactive_card","title":"没有 cardId 的忽略"}
                ]}"""
            )
        )
        assertEquals(2, page.blocks.size)
        val pkg = page.blocks[0]
        assertEquals("c_pkg", pkg.cardId)
        assertEquals("标题卡", pkg.title)
        assertTrue(pkg.isPackage)
        assertEquals("sf_1", pkg.fileId)
        assertEquals(sessionId, pkg.sessionId)
        assertEquals(sessionPath, pkg.sessionPath)
        assertEquals(1, pkg.afterIndex)
        assertEquals(null, pkg.code)

        val code = page.blocks[1]
        assertEquals("c_code", code.cardId)
        assertFalse(code.isPackage)
        assertEquals("<div>hi</div>", code.code)
        assertEquals(null, code.afterIndex)
    }

    @Test
    fun parsesSessionConfirmationAndResolved() {
        // 1.5.118 实测：session_confirmation 装在 content_block 里；文本与路径换成合成值
        val ev = HanaClient.parseEvent(
            """{"type":"content_block","block":{"type":"session_confirmation","confirmId":"cf_test_1","kind":"tool_action_approval","surface":"input","status":"pending","title":"允许 Hana 执行这次操作","body":"当前会话处于先问模式，这次操作会改变本地或外部状态。","subject":{"label":"write","detail":"path: /root/x/approval-probe.txt"},"severity":"elevated","actions":{"confirmLabel":"同意","rejectLabel":"拒绝"}},"sessionPath":"$sessionPath","sessionId":"$sessionId","seq":64}"""
        ) as HanaEvent.SessionConfirmation
        assertEquals("cf_test_1", ev.confirmId)
        assertEquals("tool_action_approval", ev.kind)
        assertEquals("允许 Hana 执行这次操作", ev.title)
        assertEquals("write", ev.subjectLabel)
        assertEquals("path: /root/x/approval-probe.txt", ev.subjectDetail)
        assertEquals("同意", ev.confirmLabel)
        assertEquals("拒绝", ev.rejectLabel)
        assertEquals(sessionPath, ev.sessionPath)

        // 不是 session_confirmation 的 content_block 仍然进 Other
        val other = HanaClient.parseEvent("""{"type":"content_block","block":{"type":"x"}}""")
        assertTrue(other is HanaEvent.Other)

        val resolved = HanaClient.parseEvent(
            """{"type":"confirmation_resolved","confirmId":"cf_test_1","action":"confirmed","sessionPath":"$sessionPath"}"""
        ) as HanaEvent.ConfirmationResolved
        assertEquals("cf_test_1", resolved.confirmId)
        assertEquals("confirmed", resolved.action)
    }
}
