package com.hanago.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLogicTest {

    private val entries = listOf(
        SettingsEntry("appearance", "应用", "外观", listOf("theme", "深色", "玻璃")),
        SettingsEntry("models", "应用", "模型与服务商", listOf("model", "provider", "api key", "服务商")),
        SettingsEntry("about", "应用", "关于", listOf("about", "version")),
    )

    @Test
    fun blankQueryReturnsEverything() {
        assertEquals(entries, filterSettingsEntries(entries, ""))
        assertEquals(entries, filterSettingsEntries(entries, "   "))
    }

    @Test
    fun matchesTitleAndAliases() {
        assertEquals(listOf("appearance"), filterSettingsEntries(entries, "外观").map { it.id })
        assertEquals(listOf("appearance"), filterSettingsEntries(entries, "深色").map { it.id })
        assertEquals(listOf("models"), filterSettingsEntries(entries, "api key").map { it.id })
        assertEquals(listOf("models"), filterSettingsEntries(entries, "MODEL").map { it.id })
        assertEquals(listOf("about"), filterSettingsEntries(entries, "version").map { it.id })
        assertTrue(filterSettingsEntries(entries, "不存在的词").isEmpty())
    }

    @Test
    fun schemaFieldsCarryTypeTitleDescriptionAndEnum() {
        val schema = JSONObject(
            """
            {
              "type": "object",
              "properties": {
                "enabled": { "type": "boolean", "title": "启用", "description": "开关", "default": true },
                "interval": { "type": "number", "title": "间隔", "description": "分钟", "default": 10 },
                "mode": { "type": "string", "title": "时机", "enum": ["auto", "always", "off"], "default": "auto" },
                "token": { "type": "string", "title": "令牌", "sensitive": true, "default": "" }
              }
            }
            """.trimIndent()
        )
        val fields = parseSchemaFields(schema).associateBy { it.key }
        assertEquals(4, fields.size)
        assertEquals("boolean", fields.getValue("enabled").type)
        assertEquals("开关", fields.getValue("enabled").description)
        assertEquals("number", fields.getValue("interval").type)
        assertEquals(listOf("auto", "always", "off"), fields.getValue("mode").options)
        assertTrue(fields.getValue("token").sensitive)
        assertFalse(fields.getValue("enabled").sensitive)
    }

    @Test
    fun schemaWithoutPropertiesIsEmpty() {
        assertTrue(parseSchemaFields(null).isEmpty())
        assertTrue(parseSchemaFields(JSONObject("{}")).isEmpty())
    }
}
