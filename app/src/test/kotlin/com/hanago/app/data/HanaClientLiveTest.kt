package com.hanago.app.data

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 活体冒烟：对着 adb forward 出来的真机 server 跑一遍 token → sessions → messages → ws-ticket → WS 打开。
 * 默认不跑；需要时设环境变量 HANA_LIVE_TEST=1，并确保手机端 20143 已 forward、服务在跑；
 * token 用 HANA_LIVE_TOKEN 传入（手机 /root/.hanako/server-info.json 里的 token），不入库。
 * 不发 prompt（那会真触发一轮模型调用）。
 */
class HanaClientLiveTest {

    private fun token(): String {
        val t = System.getenv("HANA_LIVE_TOKEN").orEmpty()
        assumeTrue("set HANA_LIVE_TOKEN", t.isNotEmpty())
        return t
    }

    @Test
    fun liveRestAndWsOpen() {
        assumeTrue("set HANA_LIVE_TEST=1 to run", System.getenv("HANA_LIVE_TEST") == "1")
        val base = System.getenv("HANA_LIVE_BASE") ?: "http://127.0.0.1:20143"
        val client = HanaClient(base, token())
        try {
            val sessions = client.listSessions()
            assertTrue("session list should not be empty", sessions.isNotEmpty())
            val withMessages = sessions.firstOrNull { it.messageCount > 0 } ?: sessions.first()
            val page = client.getMessages(withMessages.path, withMessages.sessionId)
            assertTrue("messages should be non-empty for $withMessages", page.messages.isNotEmpty())

            val ticket = client.requestWsTicket()
            val opened = CountDownLatch(1)
            val closedReason = arrayOfNulls<String>(1)
            val ws = client.openEventStream(
                ticket = ticket,
                onEvent = {},
                onOpen = { opened.countDown() },
                onClosed = { closedReason[0] = it },
            )
            val ok = opened.await(15, TimeUnit.SECONDS)
            ws.close(1000, null)
            assertTrue("ws failed to open: ${closedReason[0]}", ok)
        } finally {
            client.shutdown()
        }
    }

    @Test
    fun liveOnboardingQueries() {
        assumeTrue("set HANA_LIVE_TEST=1 to run", System.getenv("HANA_LIVE_TEST") == "1")
        val base = System.getenv("HANA_LIVE_BASE") ?: "http://127.0.0.1:20143"
        val client = HanaClient(base, token())
        try {
            val id = client.onboardingAgentId()
            assertTrue("should find an onboarding agent", !id.isNullOrBlank())
            // 只读：配置能取到（含 models 段）
            val cfg = client.getAgentConfig(id!!)
            assertTrue("agent config should be an object", cfg.length() > 0)
            // loopback token 换 Web 会话 cookie（给卡片 WebView）
            assertTrue("web session exchange should succeed", client.exchangeWebSession())
            assertTrue("hana_session cookie should be present", client.cookies().any { it.first == "hana_session" })
        } finally {
            client.shutdown()
        }
    }
}
