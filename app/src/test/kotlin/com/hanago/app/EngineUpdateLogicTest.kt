package com.hanago.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineUpdateLogicTest {

    private val manifest = """
        {
          "version": "1.6.74-beta",
          "tag": "v1.6.74-beta",
          "sha256": "fce6b2bf0000000000000000000000000000000000000000000000000000003c29",
          "size": 252528313,
          "notes": "- 从官方安装包构建\n- 数据迁移 81→94",
          "mirrors": [
            [
              "https://gitee.com/hana-go/hana-go-engine/releases/download/v1.6.74-beta/rootfs-arm64.payload.001",
              "https://gitee.com/hana-go/hana-go-engine/releases/download/v1.6.74-beta/rootfs-arm64.payload.002"
            ],
            ["https://github.com/hana-go/hana-go-engine/releases/download/v1.6.74-beta/rootfs-arm64.payload"]
          ]
        }
    """.trimIndent()

    @Test
    fun manifestIsParsed() {
        val info = parseEngineManifest(manifest)
        assertNotNull(info)
        info!!
        assertEquals("1.6.74-beta", info.version)
        assertEquals("v1.6.74-beta", info.tag)
        assertEquals(252528313L, info.size)
        assertTrue(info.notes.contains("官方安装包"))
        assertEquals(2, info.mirrors.size)
        assertEquals(2, info.mirrors[0].size)
        assertEquals(1, info.mirrors[1].size)
    }

    @Test
    fun invalidManifestIsNull() {
        assertNull(parseEngineManifest(""))
        assertNull(parseEngineManifest("<html>502</html>"))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta" """))
        // 缺 version / tag / sha256 / size
        assertNull(parseEngineManifest("""{"tag": "v1", "sha256": "ab", "size": 1, "mirrors": [["https://a/b"]]}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "sha256": "ab", "size": 1, "mirrors": [["https://a/b"]]}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "size": 1, "mirrors": [["https://a/b"]]}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 0, "mirrors": [["https://a/b"]]}"""))
        // sha256 是 null 不能被 optString 读成 "null"
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": null, "size": 1, "mirrors": [["https://a/b"]]}"""))
        // tag 带空格 / 斜杠 / ..
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v 1", "sha256": "ab", "size": 1, "mirrors": [["https://a/b"]]}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1/../x", "sha256": "ab", "size": 1, "mirrors": [["https://a/b"]]}"""))
    }

    @Test
    fun mirrorsAreValidated() {
        // 缺 mirrors / 空数组 / 非数组
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1, "mirrors": []}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1, "mirrors": "https://a/b"}"""))
        // 一堆里一条都不合法：整条镜像丢掉，没镜像就 null
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1, "mirrors": [["ftp://a/b"]]}"""))
        assertNull(parseEngineManifest("""{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1, "mirrors": [[]]}"""))
        // 某组里有一卷不合法 → 整组丢掉（半组拼出来是坏 payload）；别的组保留
        val info = parseEngineManifest(
            """{"version": "1.6.74-beta", "tag": "v1", "sha256": "ab", "size": 1,
               "mirrors": [["https://a/b", ""], ["https://c/d"]]}"""
        )
        assertNotNull(info)
        assertEquals(1, info!!.mirrors.size)
        assertEquals("https://c/d", info.mirrors[0][0])
    }

    @Test
    fun versionTripleAndCompare() {
        assertEquals(listOf(1, 6, 74), engineVersionTriple("1.6.74-beta"))
        assertEquals(listOf(1, 5, 118), engineVersionTriple("1.5.118-beta"))
        assertEquals(listOf(1, 7, 0), engineVersionTriple("1.7"))
        assertEquals(listOf(0, 0, 0), engineVersionTriple("unknown"))
        assertTrue(compareEngineVersions("1.6.74-beta", "1.5.118-beta") > 0)
        assertTrue(compareEngineVersions("1.5.118-beta", "1.6.74-beta") < 0)
        assertEquals(0, compareEngineVersions("1.6.74-beta", "1.6.74-rc"))
        assertEquals(0, compareEngineVersions("1.6.74-beta", "1.6.74-beta"))
    }

    @Test
    fun updateAvailableRules() {
        assertTrue(engineUpdateAvailable("1.6.74-beta", "1.5.118-beta"))
        assertFalse(engineUpdateAvailable("1.6.74-beta", "1.6.74-beta"))
        // 没装过不算可更新
        assertFalse(engineUpdateAvailable("1.6.74-beta", null))
        assertFalse(engineUpdateAvailable("1.6.74-beta", "  "))
        assertFalse(engineUpdateAvailable("", "1.5.118-beta"))
        // 清单比已装旧：不提示（不往回降）
        assertFalse(engineUpdateAvailable("1.5.118-beta", "1.6.74-beta"))
        // 数字段相同但串不同（同版本号 prerelease 变动）：算可更新
        assertTrue(engineUpdateAvailable("1.6.74-rc", "1.6.74-beta"))
    }
}
