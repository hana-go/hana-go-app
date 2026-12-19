package com.hanago.app.data

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 活体冒烟：对着 adb forward 出来的真机 server 跑一遍 login → sessions → messages → ws-ticket → WS 打开。
 * 默认不跑；需要时设环境变量 HANA_LIVE_TEST=1，并确保手机端 20143 已 forward、服务在跑；
 * 用户名/口令用 HANA_LIVE_USER（默认 Local User）/ HANA_LIVE_PASSWORD 传入，口令不入库。
 * 不发 prompt（那会真触发一轮模型调用）。
 */
class HanaClientLiveTest {

    @Test
    fun liveRestAndWsOpen() {
        assumeTrue("set HANA_LIVE_TEST=1 to run", System.getenv("HANA_LIVE_TEST") == "1")
        val password = System.getenv("HANA_LIVE_PASSWORD").orEmpty()
        assumeTrue("set HANA_LIVE_PASSWORD", password.isNotEmpty())
        val base = System.getenv("HANA_LIVE_BASE") ?: "http://127.0.0.1:20143"
        val client = HanaClient(base)
        try {
            client.login(System.getenv("HANA_LIVE_USER") ?: "Local User", password)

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
    fun liveCookiePersistence() {
        assumeTrue("set HANA_LIVE_TEST=1 to run", System.getenv("HANA_LIVE_TEST") == "1")
        val password = System.getenv("HANA_LIVE_PASSWORD").orEmpty()
        assumeTrue("set HANA_LIVE_PASSWORD", password.isNotEmpty())
        val base = System.getenv("HANA_LIVE_BASE") ?: "http://127.0.0.1:20143"
        val store = ArrayList<String>()
        val persistence = object : CookiePersistence {
            override fun load(): List<String> = synchronized(store) { store.toList() }
            override fun save(serialized: List<String>) {
                synchronized(store) {
                    store.clear()
                    store.addAll(serialized)
                }
            }
        }
        val first = HanaClient(base, persistence)
        try {
            first.login(System.getenv("HANA_LIVE_USER") ?: "Local User", password)
            first.listSessions()
        } finally {
            first.shutdown()
        }
        assertTrue("cookies should be persisted", synchronized(store) { store.isNotEmpty() })
        // 第二个客户端不登录，直接用落盘的 cookie
        val second = HanaClient(base, persistence)
        try {
            val sessions = second.listSessions()
            assertTrue(sessions.isNotEmpty())
        } finally {
            second.shutdown()
        }
    }
}
