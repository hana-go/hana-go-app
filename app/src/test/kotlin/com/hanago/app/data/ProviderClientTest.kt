package com.hanago.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderClientTest {

    @Test
    fun modelsUrlFollowsDialect() {
        assertEquals(
            "https://api.deepseek.com/models",
            ProviderClient.modelsUrl("https://api.deepseek.com/", "openai-completions"),
        )
        assertEquals(
            "https://api.deepseek.com/models",
            ProviderClient.modelsUrl("https://api.deepseek.com", "openai-responses"),
        )
        assertEquals(
            "https://api.minimaxi.com/anthropic/v1/models?limit=1000",
            ProviderClient.modelsUrl("https://api.minimaxi.com/anthropic", "anthropic-messages"),
        )
        // base 已带 /v1 时不再叠一层
        assertEquals(
            "https://x.example/v1/models?limit=1000",
            ProviderClient.modelsUrl("https://x.example/v1", "anthropic-messages"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models",
            ProviderClient.modelsUrl("https://generativelanguage.googleapis.com/v1beta", "google-generative-ai"),
        )
        assertNull(ProviderClient.modelsUrl("   ", "openai-completions"))
    }

    @Test
    fun parsesOpenAiStyleList() {
        val body = """
            {"object":"list","data":[
              {"id":"deepseek-chat","object":"model","context_window":128000},
              {"id":"deepseek-reasoner","object":"model"},
              {"object":"model"}
            ]}
        """.trimIndent()
        val list = ProviderClient.parseModels(body, "openai-completions")
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), list.map { it.id })
        assertEquals(128000L, list[0].context)
        assertNull(list[1].context)
    }

    @Test
    fun parsesAnthropicList() {
        val body = """
            {"data":[{"id":"claude-sonnet-4-5","display_name":"Claude Sonnet 4.5","type":"model"}]}
        """.trimIndent()
        val list = ProviderClient.parseModels(body, "anthropic-messages")
        assertEquals(1, list.size)
        assertEquals("claude-sonnet-4-5", list[0].id)
        assertEquals("Claude Sonnet 4.5", list[0].name)
    }

    @Test
    fun parsesGoogleListAndStripsModelsPrefix() {
        val body = """
            {"models":[{"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash","inputTokenLimit":1048576,"outputTokenLimit":65536}]}
        """.trimIndent()
        val list = ProviderClient.parseModels(body, "google-generative-ai")
        assertEquals(1, list.size)
        assertEquals("gemini-2.5-flash", list[0].id)
        assertEquals("Gemini 2.5 Flash", list[0].name)
        assertEquals(1048576L, list[0].context)
        assertEquals(65536L, list[0].maxOutput)
    }

    @Test
    fun parsesBareArrayAndDedupes() {
        val body = """[{"id":"a"},{"id":"a"},{"id":"b"}]"""
        val list = ProviderClient.parseModels(body, "openai-completions")
        assertEquals(listOf("a", "b"), list.map { it.id })
    }

    @Test
    fun badBodyGivesEmptyList() {
        assertTrue(ProviderClient.parseModels("not json", "openai-completions").isEmpty())
        assertTrue(ProviderClient.parseModels("", "openai-completions").isEmpty())
        assertTrue(ProviderClient.parseModels("{\"error\":\"nope\"}", "openai-completions").isEmpty())
    }

    @Test
    fun emptyBaseUrlFailsTestWithoutNetwork() {
        assertEquals("请先填写接口地址", ProviderClient.test("", "openai-completions", "sk-x"))
    }
}
