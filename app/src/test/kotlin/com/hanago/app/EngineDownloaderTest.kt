package com.hanago.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class EngineDownloaderTest {

    @Test
    fun sha256MatchesKnownVector() {
        val f = File.createTempFile("hana-sha", ".bin")
        try {
            f.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                EngineDownloader.sha256(f),
            )
        } finally {
            f.delete()
        }
    }

    @Test
    fun downloadFailsCleanlyWhenAllSourcesFail() {
        val dest = File(File(System.getProperty("java.io.tmpdir")), "hana-dl-test-${System.nanoTime()}.bin")
        val part = File(dest.path + ".part")
        try {
            val err = runCatching {
                EngineDownloader.download(
                    dest = dest,
                    onLog = {},
                    onProgress = {},
                    mirrors = listOf(listOf("http://127.0.0.1:1/nope")),
                    expectedSha256 = "",
                )
            }.exceptionOrNull()
            assertTrue(err is IOException)
            assertTrue(!dest.exists())
            assertTrue(!part.exists())
        } finally {
            dest.delete()
            part.delete()
        }
    }

    @Test
    fun defaultMirrorsPutGiteeFirstThenGiteaThenGithub() {
        assertEquals(3, EngineDownloader.MIRRORS.size)
        assertEquals(4, EngineDownloader.MIRRORS[0].size)
        assertTrue(EngineDownloader.MIRRORS[0].all { it.contains("gitee.com") })
        assertTrue(EngineDownloader.MIRRORS[1].single().contains("hub.eventuath.com"))
        assertTrue(EngineDownloader.MIRRORS[2].single().contains("github.com"))
    }
}
