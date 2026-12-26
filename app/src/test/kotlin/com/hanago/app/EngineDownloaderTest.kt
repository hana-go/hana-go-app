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
                    sources = listOf("http://127.0.0.1:1/nope"),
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
    fun defaultSourcesPutGithubBeforeGitea() {
        assertEquals(2, EngineDownloader.SOURCES.size)
        assertTrue(EngineDownloader.SOURCES[0].contains("github.com"))
        assertTrue(EngineDownloader.SOURCES[1].contains("hub.eventuath.com"))
    }
}
