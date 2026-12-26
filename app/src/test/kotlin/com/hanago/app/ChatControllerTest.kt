package com.hanago.app

import com.hanago.app.data.CardBlock
import com.hanago.app.data.MessagesPage
import com.hanago.app.data.SessionMessage
import com.hanago.app.data.ToolCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatControllerTest {

    private fun msg(
        id: String,
        role: String,
        content: String = "",
        displayText: String? = null,
        thinking: String = "",
        tools: List<ToolCallInfo> = emptyList(),
    ) = SessionMessage(
        id = id,
        entryId = "e$id",
        role = role,
        content = content,
        displayText = displayText,
        thinking = thinking,
        timestamp = null,
        toolCalls = tools,
    )

    @Test
    fun stripsMoodPrefix() {
        assertEquals("收到", ChatController.stripMood("<mood>\nVibe: 简单\nSparks:\n  - 一条\n</mood>\n\n收到"))
        assertEquals("正常文本", ChatController.stripMood("正常文本"))
        assertEquals("", ChatController.stripMood("<mood>only mood</mood>"))
    }

    @Test
    fun splitsSessionFileMarkers() {
        val withText = ChatController.splitSessionFileMarkers("[SessionFile] {\"fileId\":\"sf_1\",\"label\":\"a.txt\"}\n看看这个")
        assertEquals("看看这个", withText.first)
        assertEquals(listOf("a.txt"), withText.second)

        val onlyAttach = ChatController.splitSessionFileMarkers("[SessionFile] {\"fileId\":\"sf_1\",\"label\":\"a.txt\"}")
        assertEquals("", onlyAttach.first)
        assertEquals(listOf("a.txt"), onlyAttach.second)

        val plain = ChatController.splitSessionFileMarkers("普通消息")
        assertEquals("普通消息", plain.first)
        assertTrue(plain.second.isEmpty())
    }

    @Test
    fun mapsHistoryToItems() {
        val page = MessagesPage(
            messages = listOf(
                msg(id = "1", role = "user", content = "[SessionFile] {...}\n看看这张图", displayText = "看看这张图"),
                msg(
                    id = "2",
                    role = "assistant",
                    content = "",
                    tools = listOf(
                        ToolCallInfo("call_1", "ls", """{"path":"/tmp"}""", "succeeded", true, null),
                        ToolCallInfo("call_2", "read", """{"file":"a.md"}""", "failed", false, "no such file"),
                    ),
                ),
                msg(id = "3", role = "assistant", content = "<mood>\nVibe: x\n</mood>\n\n目录里有一个文件。", thinking = "先列一下目录"),
                msg(id = "4", role = "custom", content = "meta"),
            ),
            revision = "r1",
            hasMore = false,
        )
        val items = ChatController.historyToItems(page)
        assertEquals(4, items.size)

        val u = items[0] as ChatItem.User
        assertEquals("看看这张图", u.text)

        val t1 = items[1] as ChatItem.Tool
        assertEquals("ls", t1.name)
        assertEquals(true, t1.ok)
        assertEquals("succeeded", t1.status)

        val t2 = items[2] as ChatItem.Tool
        assertEquals("read", t2.name)
        assertEquals(false, t2.ok)
        assertEquals("no such file", t2.error)

        val a = items[3] as ChatItem.Assistant
        assertEquals("目录里有一个文件。", a.text)
        assertEquals("先列一下目录", a.thinking)
        assertTrue(items.none { it is ChatItem.Assistant && it.text.contains("<mood>") })
    }

    @Test
    fun mapsLiveTurnOnFetchFailure() {
        val live = LiveTurn(
            thinking = "想想",
            text = "先说一句",
            tools = listOf(LiveTool("call_9", "ls", "{}", "succeeded")),
        )
        val items = ChatController.liveToItems(live)
        assertEquals(2, items.size)
        val t = items[0] as ChatItem.Tool
        assertEquals("ls", t.name)
        assertEquals(true, t.ok)
        val a = items[1] as ChatItem.Assistant
        assertEquals("先说一句", a.text)
        assertEquals("想想", a.thinking)
    }

    @Test
    fun emptyHistoryGivesEmptyList() {
        assertTrue(ChatController.historyToItems(MessagesPage(emptyList(), null, false)).isEmpty())
    }

    @Test
    fun mapsCardBlocksAfterAnchorMessage() {
        // afterIndex 是页内下标（0-based），不是消息的绝对 id：这里消息 id 用 10/11/12 区分。
        val page = MessagesPage(
            messages = listOf(
                msg(id = "10", role = "user", content = "画张卡"),
                msg(
                    id = "11",
                    role = "assistant",
                    tools = listOf(ToolCallInfo("call_show", "show_card", "{}", "succeeded", true, null)),
                ),
                msg(id = "12", role = "assistant", content = "画好了"),
            ),
            revision = null,
            hasMore = false,
            blocks = listOf(
                CardBlock(
                    cardId = "c_1",
                    title = "标题卡",
                    code = null,
                    fileId = "sf_1",
                    sessionId = "sess_x",
                    sessionPath = "/p/s.jsonl",
                    afterIndex = 2,
                ),
                CardBlock(
                    cardId = "c_orphan",
                    title = "孤儿卡",
                    code = "<div>x</div>",
                    fileId = null,
                    sessionId = null,
                    sessionPath = null,
                    afterIndex = 999,
                ),
            ),
        )
        val items = ChatController.historyToItems(page)
        assertEquals(5, items.size)
        assertTrue(items[0] is ChatItem.User)
        assertTrue(items[1] is ChatItem.Tool)
        assertTrue(items[2] is ChatItem.Assistant)
        val c1 = items[3] as ChatItem.Card
        assertEquals("c_1", c1.cardId)
        assertEquals("sf_1", c1.fileId)
        val orphan = items[4] as ChatItem.Card
        assertEquals("c_orphan", orphan.cardId)
        assertEquals("<div>x</div>", orphan.code)
        assertEquals(items.map { it.key }.distinct().size, items.size)
    }
}
