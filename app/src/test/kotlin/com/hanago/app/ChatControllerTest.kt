package com.hanago.app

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
}
