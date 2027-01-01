package com.hanago.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLogicTest {

    private val manifest = """
        {
          "channels": {
            "stable": null,
            "beta": {
              "versionCode": 5,
              "versionName": "0.5.0-alpha-1.5.118-beta",
              "prerelease": true,
              "tag": "v0.5.0-alpha-1.5.118-beta",
              "file": "hana-go-app-0.5.0-alpha-1.5.118-beta-arm64-online-debug.apk",
              "size": 103322392,
              "sha256": "e46a9735b0eeb69fc8abd4a387318c881981176929a1e9cf9bfa4c5cc40fa61a",
              "notes": "# 0.5.0\n- 修了点东西\n**注意**备份"
            }
          }
        }
    """.trimIndent()

    @Test
    fun betaEntryIsParsed() {
        val info = parseManifest(manifest, UpdateChannel.Beta)
        assertNotNull(info)
        info!!
        assertEquals(5, info.versionCode)
        assertEquals("0.5.0-alpha-1.5.118-beta", info.versionName)
        assertTrue(info.prerelease)
        assertEquals("v0.5.0-alpha-1.5.118-beta", info.tag)
        assertEquals("hana-go-app-0.5.0-alpha-1.5.118-beta-arm64-online-debug.apk", info.fileName)
        assertEquals(103322392L, info.size)
        assertEquals("e46a9735b0eeb69fc8abd4a387318c881981176929a1e9cf9bfa4c5cc40fa61a", info.sha256)
        assertTrue(info.notes.contains("0.5.0"))
    }

    @Test
    fun nullOrMissingChannelIsNoEntry() {
        assertNull(parseManifest(manifest, UpdateChannel.Stable))
        // 缺 channels 键
        assertNull(parseManifest("{}", UpdateChannel.Beta))
        assertNull(parseManifest("""{"channels": {}}""", UpdateChannel.Beta))
        // 缺具体渠道键
        assertNull(parseManifest("""{"channels": {"beta": null}}""", UpdateChannel.Stable))
    }

    @Test
    fun invalidJsonIsNull() {
        assertNull(parseManifest("", UpdateChannel.Beta))
        assertNull(parseManifest("<html>502 Bad Gateway</html>", UpdateChannel.Beta))
        assertNull(parseManifest("""{"channels": """, UpdateChannel.Beta))
    }

    @Test
    fun incompleteEntryIsNull() {
        // 缺 versionCode
        assertNull(parseManifest("""{"channels": {"beta": {"versionName": "1.0.0", "tag": "v1.0.0", "file": "a.apk", "sha256": "ab"}}}""", UpdateChannel.Beta))
        // versionCode <= 0
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 0, "versionName": "1.0.0", "tag": "v1.0.0", "file": "a.apk", "sha256": "ab"}}}""", UpdateChannel.Beta))
        // 缺 file
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 5, "versionName": "1.0.0", "tag": "v1.0.0", "sha256": "ab"}}}""", UpdateChannel.Beta))
        // 空 file
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 5, "versionName": "1.0.0", "tag": "v1.0.0", "file": "  ", "sha256": "ab"}}}""", UpdateChannel.Beta))
        // 缺 sha256
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 5, "versionName": "1.0.0", "tag": "v1.0.0", "file": "a.apk"}}}""", UpdateChannel.Beta))
        // sha256 是 null（不能被 optString 读成 "null"）
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 5, "versionName": "1.0.0", "tag": "v1.0.0", "file": "a.apk", "sha256": null}}}""", UpdateChannel.Beta))
        // 缺 tag（拼不出下载 URL）
        assertNull(parseManifest("""{"channels": {"beta": {"versionCode": 5, "versionName": "1.0.0", "file": "a.apk", "sha256": "ab"}}}""", UpdateChannel.Beta))
    }

    @Test
    fun notesAreOptional() {
        val info = parseManifest(
            """{"channels": {"stable": {"versionCode": 7, "versionName": "1.0.0-1.5.118-beta", "prerelease": false, "tag": "v1.0.0", "file": "a.apk", "size": 10, "sha256": "ab"}}}""",
            UpdateChannel.Stable,
        )
        assertNotNull(info)
        info!!
        assertEquals("", info.notes)
        assertFalse(info.prerelease)
    }

    @Test
    fun ownPrereleaseLooksOnlyAtOwnSegment() {
        assertTrue(parseOwnPrerelease("0.4.0-alpha-1.5.118-beta"))
        assertFalse(parseOwnPrerelease("1.0.0-1.5.118-beta"))
        assertTrue(parseOwnPrerelease("0.5.0-beta-1.5.118-beta"))
        assertTrue(parseOwnPrerelease("0.6.0-rc-2.0.0-beta"))
        assertFalse(parseOwnPrerelease("0.5.0"))
        // 带 v 前缀 / 空串
        assertTrue(parseOwnPrerelease("v0.4.0-alpha-1.5.118-beta"))
        assertFalse(parseOwnPrerelease(""))
    }

    @Test
    fun updateAvailableComparesVersionCode() {
        val info = sample(versionCode = 5)
        assertTrue(updateAvailable(info, 4))
        assertFalse(updateAvailable(info, 5))
        assertFalse(updateAvailable(info, 6))
    }

    @Test
    fun cleanNotesStripsMarkdown() {
        val lines = cleanNotes("# 0.5.0\n\n- 修了点东西\n**注意**备份\n> 引用\n1. 第一步")
        assertEquals(listOf("0.5.0", "修了点东西", "注意备份", "引用", "第一步"), lines)
    }

    @Test
    fun historyIsParsedNewestFirst() {
        val list = parseHistory(
            """{"history": [
                {"versionCode": 5, "versionName": "0.5.0-alpha-1.5.118-beta", "prerelease": true, "tag": "v0.5.0-alpha-1.5.118-beta", "notes": "- 修了点东西"},
                {"versionCode": 4, "versionName": "0.4.0-alpha-1.5.118-beta", "prerelease": true, "tag": "v0.4.0-alpha-1.5.118-beta", "notes": "旧版"}
            ]}""",
        )
        assertEquals(2, list.size)
        assertEquals(5, list[0].versionCode)
        assertEquals("0.5.0-alpha-1.5.118-beta", list[0].versionName)
        assertTrue(list[0].prerelease)
        assertEquals("v0.5.0-alpha-1.5.118-beta", list[0].tag)
        assertEquals("- 修了点东西", list[0].notes)
        assertEquals(4, list[1].versionCode)
        assertEquals("旧版", list[1].notes)
    }

    @Test
    fun historyDedupesByVersionCodeKeepingFirst() {
        val list = parseHistory(
            """{"history": [
                {"versionCode": 5, "versionName": "先出现的", "prerelease": true, "tag": "v5", "notes": "a"},
                {"versionCode": 4, "versionName": "0.4.0", "prerelease": false, "tag": "v4", "notes": "b"},
                {"versionCode": 5, "versionName": "后出现的", "prerelease": true, "tag": "v5", "notes": "c"}
            ]}""",
        )
        assertEquals(listOf(5, 4), list.map { it.versionCode })
        assertEquals("先出现的", list[0].versionName)
        assertEquals("a", list[0].notes)
    }

    @Test
    fun historySkipsIncompleteEntries() {
        val list = parseHistory(
            """{"history": [
                {"versionCode": 0, "versionName": "0.0.0", "tag": "v0", "notes": ""},
                {"versionCode": -1, "versionName": "负的", "tag": "vx", "notes": ""},
                {"versionCode": 3, "tag": "v3", "notes": ""},
                {"versionCode": 2, "versionName": "   ", "tag": "v2", "notes": ""},
                {"versionName": "缺 versionCode", "tag": "v9", "notes": ""},
                "not an object",
                42,
                {"versionCode": 1, "versionName": "0.1.0", "prerelease": true, "tag": "v1", "notes": "ok"}
            ]}""",
        )
        assertEquals(listOf(1), list.map { it.versionCode })
        assertEquals("ok", list[0].notes)
    }

    @Test
    fun historyOptionalFieldsDefault() {
        val list = parseHistory("""{"history": [{"versionCode": 2, "versionName": "0.2.0", "notes": null}]}""")
        assertEquals(1, list.size)
        assertFalse(list[0].prerelease)
        assertEquals("", list[0].tag)
        // null 要当空串，不能是 "null"
        assertEquals("", list[0].notes)
        // 缺 notes 键
        val list2 = parseHistory("""{"history": [{"versionCode": 3, "versionName": "0.3.0"}]}""")
        assertEquals("", list2[0].notes)
    }

    @Test
    fun historyMissingOrInvalidIsEmpty() {
        assertEquals(0, parseHistory("").size)
        assertEquals(0, parseHistory("<html>502 Bad Gateway</html>").size)
        assertEquals(0, parseHistory("""{"history": [""").size)
        // 缺 history 键 / history 不是数组
        assertEquals(0, parseHistory("""{"channels": {}}""").size)
        assertEquals(0, parseHistory("""{"history": {}}""").size)
        assertEquals(0, parseHistory("""{"history": null}""").size)
    }

    @Test
    fun historyIsCappedAt20() {
        val items = (30 downTo 1).joinToString(",") { i ->
            """{"versionCode": $i, "versionName": "0.0.$i", "tag": "v$i", "notes": ""}"""
        }
        val list = parseHistory("""{"history": [$items]}""")
        assertEquals(20, list.size)
        // 新的在前：留下的是 30..11
        assertEquals(30, list.first().versionCode)
        assertEquals(11, list.last().versionCode)
    }

    private fun sample(versionCode: Int) = UpdateInfo(
        versionCode = versionCode,
        versionName = "0.5.0-alpha-1.5.118-beta",
        prerelease = true,
        tag = "v0.5.0-alpha-1.5.118-beta",
        fileName = "a.apk",
        size = 10L,
        sha256 = "ab",
        notes = "",
    )
}
