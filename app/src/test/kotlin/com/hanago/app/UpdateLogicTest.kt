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
