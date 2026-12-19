package com.hanago.app.data

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * cookie 的落盘钩子：壳层用 SharedPreferences 实现，登录一次后重启 App 不用再登录。
 * 存的是 OkHttp Cookie.toString() 的字符串列表（能被 Cookie.parse 读回去）。
 */
interface CookiePersistence {
    fun load(): List<String>
    fun save(serialized: List<String>)
}

/**
 * Hana server 1.5.118-beta 的会话数据客户端：REST（登录 / 会话列表 / 历史消息 / ws-ticket）
 * 加一条 WS 事件流（发送 prompt、接收流式事件）。
 *
 * 都是阻塞调用（内部 execute()），调用方自己放在后台线程或协程里。
 * 一个 [HanaClient] 对应一台 server 的一次登录会话（cookie 默认存内存，可传入 [CookiePersistence] 落盘）。
 */
class HanaClient(
    baseUrl: String,
    private val persistence: CookiePersistence? = null,
) {

    private val base = baseUrl.trimEnd('/')

    /** 本机 server 的根地址（http://127.0.0.1:<port>）。 */
    val baseUrl: String get() = base
    private val baseHttp: HttpUrl = base.toHttpUrl()
    private val jar = MemoryCookieJar(persistence, base)
    private val http: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(jar)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val wsHttp: OkHttpClient = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    // 活着的 WS 引用：shutdown() 要先 cancel 掉，不然读线程/连接不会随线程池一起消失。
    private val openSockets: MutableSet<WebSocket> = Collections.synchronizedSet(HashSet())

    // ---- REST ----

    /** 密码登录。成功（200）后 cookie 自动进 [jar]，后续请求与 WS 握手都带着。 */
    fun login(username: String, password: String) {
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("clientKind", "mobile")
            .toString()
        call("POST", "$base/api/web-auth/login", body)
    }

    /** GET /api/sessions：会话列表（最近修改在前，服务器给的顺序）。 */
    fun listSessions(): List<HanaSession> {
        val arr = JSONArray(call("GET", "$base/api/sessions"))
        return ArrayList<HanaSession>(arr.length()).also { out ->
            for (i in 0 until arr.length()) out.add(parseSession(arr.getJSONObject(i)))
        }
    }

    /** GET /api/sessions/messages?path=…&sessionId=…：历史消息，按时间序。服务端默认会分批，hasMore 为真时表示还有更早的。 */
    fun getMessages(sessionPath: String, sessionId: String? = null): MessagesPage {
        val url = "$base/api/sessions/messages".toHttpUrl().newBuilder()
            .addQueryParameter("path", sessionPath)
            .apply { if (!sessionId.isNullOrEmpty()) addQueryParameter("sessionId", sessionId) }
            .build()
        return parseMessagesPage(JSONObject(call("GET", url.toString())))
    }

    // ---- 卡片（show_card）----

    /**
     * PUT /api/cards/:cardId 注册卡片，返回可装载的文档路径（相对 base）：
     * - 包卡（有 fileId）：响应带 documentPath（/api/cards/:id/t/<ticket>/）；
     * - 代码卡：响应无 documentPath，走 /api/cards/:id。
     * varsCss 带上与桌面一致的新暖纸主题变量，卡片内 :root 就能拿到。
     */
    fun registerCard(
        cardId: String,
        title: String,
        code: String? = null,
        fileId: String? = null,
        sessionId: String? = null,
        sessionPath: String? = null,
        varsCss: String = HANA_CARD_VARS_CSS,
    ): CardDocument {
        val o = JSONObject()
            .put("title", title)
            .put("varsCss", varsCss)
        if (!fileId.isNullOrEmpty()) {
            o.put("fileId", fileId)
            if (!sessionId.isNullOrEmpty()) o.put("sessionId", sessionId)
            if (!sessionPath.isNullOrEmpty()) o.put("sessionPath", sessionPath)
        } else {
            o.put("code", code.orEmpty())
        }
        val text = call("PUT", "$base/api/cards/${enc(cardId)}", o.toString())
        val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
        val docPath = json.str("documentPath")?.takeIf { it.isNotBlank() } ?: "/api/cards/${enc(cardId)}"
        val initialState = json.optJSONObject("initialState")?.toString()
        return CardDocument(docPath, initialState)
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** 把相对路径补成带主机端口的完整地址；任何指向非本机 server 的绝对 URL 一律拒绝。 */
    fun absoluteUrl(pathOrUrl: String): String {
        val abs = when {
            pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://") -> pathOrUrl
            pathOrUrl.startsWith("/") -> base + pathOrUrl
            else -> "$base/$pathOrUrl"
        }
        val u = abs.toHttpUrlOrNull() ?: throw IOException("invalid card url")
        if (u.scheme != baseHttp.scheme || u.host != baseHttp.host || u.port != baseHttp.port) {
            throw IOException("card url is not on this server")
        }
        return u.toString()
    }

    /** 当前 cookie（给 WebView 的 CookieManager 同步用）。 */
    fun cookies(): List<Pair<String, String>> = jar.snapshot()

    /** POST /api/ws-ticket：拿一次性的 WS 票据。 */
    fun requestWsTicket(): String {
        val json = JSONObject(call("POST", "$base/api/ws-ticket", "{}"))
        return json.str("ticket") ?: throw IOException("ws-ticket response has no ticket")
    }

    // ---- WS ----

    /**
     * 连接 /ws 并开始收事件。onOpen 后会自动发 `ui_context_register`（服务端要求客户端先登记）。
     * 回调都在 OkHttp 的读线程上，调用方自己切线程。
     * onClosed 保证只调一次（无论对端发来的是 onClosing 还是直接断开/失败）。
     */
    fun openEventStream(
        ticket: String,
        onEvent: (HanaEvent) -> Unit,
        onOpen: () -> Unit = {},
        onClosed: (reason: String?) -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ): WebSocket {
        val url = "$base/ws".toHttpUrl().newBuilder().addQueryParameter("wsTicket", ticket).build()
        // 用 ws:// 而不是 http://：OkHttp 对两者都接受，但显式写 ws 更不容易被中间层误当成 HTTP。
        val wsUrl = url.toString().replaceFirst("^http", "ws")
        val request = Request.Builder().url(wsUrl).build()
        val closedOnce = AtomicBoolean(false)
        return wsHttp.newWebSocket(request, object : WebSocketListener() {
            private fun finish(webSocket: WebSocket, reason: String?) {
                openSockets.remove(webSocket)
                if (closedOnce.compareAndSet(false, true)) onClosed(reason)
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.add(webSocket)
                webSocket.send(uiContextRegisterJson())
                onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // 回调异常不能穿回 OkHttp 的读线程（那样会直接炸掉进程、事件也不再投递）。
                try {
                    onEvent(parseEvent(text))
                } catch (t: Throwable) {
                    try { onError(t) } catch (_: Throwable) {}
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(webSocket, reason.ifEmpty { null })
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(webSocket, reason.ifEmpty { null })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(webSocket, t.message ?: t.javaClass.simpleName)
            }
        })
    }

    fun sendUiContextRegister(ws: WebSocket, supported: Boolean = true, version: Int = 1) {
        ws.send(JSONObject().put("type", "ui_context_register").put("supported", supported).put("version", version).toString())
    }

    /** 发一轮对话。sessionId 与 sessionPath 都带（服务端解析身份时两者任认其一，实测缺了会报 session identity required）。 */
    fun sendPrompt(
        ws: WebSocket,
        sessionPath: String,
        sessionId: String,
        text: String,
        clientMessageId: String? = null,
    ): Boolean = ws.send(promptJson(sessionPath, sessionId, text, clientMessageId))

    /**
     * 中止当前流。**载荷形状未实测验证**（按 abort 的常规字段拼的）：
     * 一轮跨多个 modelStep 时 streamId 会变而 requestId 不变，用 streamId 可能只中止某一步。第 3 步真要用之前先抓样本确认。
     */
    fun sendAbort(ws: WebSocket, sessionPath: String, sessionId: String, streamId: String): Boolean {
        val o = JSONObject()
            .put("type", "abort")
            .put("sessionPath", sessionPath)
            .put("sessionId", sessionId)
            .put("streamId", streamId)
        return ws.send(o.toString())
    }

    /** 停掉连接池；会先 cancel 掉本客户端开着的 WS。应在界面/服务销毁时调。 */
    fun shutdown() {
        synchronized(openSockets) {
            openSockets.toList().forEach { it.cancel() }
            openSockets.clear()
        }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    // ---- 内部 ----

    private fun call(method: String, url: String, body: String? = null): String {
        val rb = Request.Builder().url(url).header("Accept", "application/json")
        when (method) {
            "GET" -> rb.get()
            "DELETE" -> rb.delete()
            else -> rb.method(method, (body ?: "{}").toRequestBody(JSON_MEDIA))
        }
        http.newCall(rb.build()).execute().use { res ->
            val text = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("HTTP ${res.code} ${res.request.url.encodedPath}: ${text.take(300)}")
            }
            return text
        }
    }

    private fun uiContextRegisterJson(): String =
        JSONObject().put("type", "ui_context_register").put("supported", true).put("version", 1).toString()

    private class MemoryCookieJar(
        private val persistence: CookiePersistence?,
        private val baseUrl: String,
    ) : CookieJar {
        // 只面向单个 host（本机 server，127.0.0.1:<动态端口>）设计：按名字存，不做 domain/path 过滤；
        // cookie 不分端口，所以动态端口不影响。过期时间仍要过滤。
        private val store = ConcurrentHashMap<String, Cookie>()
        private val baseHttp: HttpUrl? = baseUrl.toHttpUrlOrNull()

        init {
            val url = baseHttp
            if (url != null && persistence != null) {
                for (line in persistence.load()) {
                    val c = Cookie.parse(url, line) ?: continue
                    if (c.expiresAt >= System.currentTimeMillis()) store[c.name] = c
                }
            }
        }

        fun snapshot(): List<Pair<String, String>> {
            val now = System.currentTimeMillis()
            store.values.removeAll { it.expiresAt < now }
            return store.values.map { it.name to it.value }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) store[c.name] = c
            persistence?.let { p ->
                try { p.save(store.values.map { it.toString() }) } catch (_: Throwable) {}
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            store.values.removeAll { it.expiresAt < now }
            return store.values.toList()
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 与桌面端「新暖纸」主题一致的卡片 CSS 变量（桌面 InteractiveCard.tsx 的 THEME_VARS 集）。 */
        val HANA_CARD_VARS_CSS: String = """
            :root {
              --bg: #F5EFE4;
              --bg-card: #FBF7EE;
              --bg-secondary: #FBF7EE;
              --bg-hover: rgba(42, 38, 34, 0.04);
              --sidebar-bg: #EFE8DB;
              --text: #2A2622;
              --hana-text: #2A2622;
              --text-primary: #2A2622;
              --text-secondary: #4A433C;
              --text-light: #4A433C;
              --text-muted: #6B6158;
              --border: #D8CFBE;
              --border-light: rgba(0, 0, 0, 0.08);
              --shadow: rgba(42, 38, 34, 0.04);
              --tool-bg: rgba(42, 38, 34, 0.03);
              --tool-text: #6B6158;
              --user-bg: rgba(83, 125, 150, 0.08);
              --overlay-subtle: rgba(42, 38, 34, 0.03);
              --overlay-light: rgba(42, 38, 34, 0.04);
              --overlay-medium: rgba(42, 38, 34, 0.08);
              --overlay-strong: rgba(42, 38, 34, 0.15);
              --accent: #537D96;
              --accent-hover: #3F6179;
              --accent-light: rgba(83, 125, 150, 0.08);
              --accent-rgb: 83, 125, 150;
              --green: #4A6B4A;
              --danger: #8B2C1F;
              --radius-sm: 2px;
              --radius-md: 3px;
              --radius-lg: 4px;
              --radius-input: 2px;
              --radius-card: 3px;
              --radius-chat-surface: 6px;
              --radius-chat-card: 4px;
              --radius-chat-card-inner: 2px;
              --space-xs: 4px;
              --space-sm: 8px;
              --space-md: 12px;
              --space-lg: 16px;
              --font-ui: system-ui, -apple-system, 'Helvetica Neue', sans-serif;
              --font-serif: 'Noto Serif SC', 'Source Han Serif SC', serif;
              --font-mono: ui-monospace, monospace;
            }
        """.trimIndent()

        internal fun JSONObject.str(key: String): String? {
            val v = opt(key)
            return if (v == null || v === JSONObject.NULL) null else v.toString()
        }

        internal fun promptJson(sessionPath: String, sessionId: String, text: String, clientMessageId: String? = null): String {
            val o = JSONObject()
                .put("type", "prompt")
                .put("sessionPath", sessionPath)
                .put("sessionId", sessionId)
                .put("text", text)
            if (!clientMessageId.isNullOrEmpty()) o.put("clientMessageId", clientMessageId)
            return o.toString()
        }

        fun parseMessagesPage(json: JSONObject): MessagesPage {
            val arr = json.optJSONArray("messages") ?: JSONArray()
            val msgs = ArrayList<SessionMessage>(arr.length())
            for (i in 0 until arr.length()) msgs.add(parseMessage(arr.getJSONObject(i)))
            return MessagesPage(
                messages = msgs,
                revision = json.str("revision"),
                hasMore = json.optBoolean("hasMore", false),
                blocks = parseBlocks(json.optJSONArray("blocks")),
            )
        }

        fun parseBlocks(arr: JSONArray?): List<CardBlock> {
            if (arr == null) return emptyList()
            val out = ArrayList<CardBlock>()
            for (i in 0 until arr.length()) {
                val b = arr.optJSONObject(i) ?: continue
                if (b.str("type") != "interactive_card") continue
                val cardId = b.str("cardId").orEmpty()
                if (cardId.isEmpty()) continue
                val ref = b.optJSONObject("packageRef")
                out.add(
                    CardBlock(
                        cardId = cardId,
                        title = b.str("title").orEmpty(),
                        code = b.str("code"),
                        fileId = ref?.str("fileId"),
                        sessionId = ref?.str("sessionId"),
                        sessionPath = ref?.str("sessionPath"),
                        afterIndex = if (b.has("afterIndex") && !b.isNull("afterIndex")) b.optInt("afterIndex") else null,
                    )
                )
            }
            return out
        }

        fun parseSession(o: JSONObject): HanaSession {
            val ls = o.optJSONObject("listStatus")
            return HanaSession(
                sessionId = o.str("sessionId").orEmpty(),
                path = o.str("path").orEmpty(),
                title = o.str("title"),
                firstMessage = o.str("firstMessage").orEmpty(),
                modified = o.str("modified"),
                messageCount = o.optInt("messageCount", 0),
                cwd = o.str("cwd"),
                agentId = o.str("agentId"),
                agentName = o.str("agentName"),
                isStreaming = ls?.optBoolean("isStreaming", false) ?: false,
                unreadStreamId = ls?.str("unreadStreamId"),
            )
        }

        fun parseMessage(o: JSONObject): SessionMessage {
            val calls = ArrayList<ToolCallInfo>()
            o.optJSONArray("toolCalls")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    calls.add(
                        ToolCallInfo(
                            id = t.str("id").orEmpty(),
                            name = t.str("name").orEmpty(),
                            argsJson = t.optJSONObject("args")?.toString() ?: t.str("args"),
                            status = t.str("status"),
                            success = if (t.has("success")) t.optBoolean("success") else null,
                            error = t.str("error"),
                        )
                    )
                }
            }
            return SessionMessage(
                id = o.str("id").orEmpty(),
                entryId = o.str("entryId"),
                role = o.str("role").orEmpty(),
                content = o.str("content").orEmpty(),
                displayText = o.str("displayText"),
                thinking = o.str("thinking").orEmpty(),
                timestamp = o.str("timestamp"),
                toolCalls = calls,
            )
        }

        fun parseEvent(raw: String): HanaEvent {
            val o = try { JSONObject(raw) } catch (_: Throwable) { return HanaEvent.Other("invalid", raw) }
            val type = o.str("type") ?: "unknown"
            val sessionPath = o.str("sessionPath")
            val sessionId = o.str("sessionId")
            val streamId = o.str("streamId")
            return when (type) {
                "status" -> HanaEvent.Status(
                    sessionPath = sessionPath,
                    sessionId = sessionId,
                    streamId = streamId,
                    requestId = o.str("requestId"),
                    modelStep = o.optInt("modelStep", 0),
                    isStreaming = o.optBoolean("isStreaming", false),
                )
                "session_list_status" -> {
                    val ls = o.optJSONObject("listStatus")
                    HanaEvent.SessionListStatus(
                        sessionPath = sessionPath,
                        sessionId = sessionId,
                        revision = ls?.optLong("revision", 0) ?: 0,
                        isStreaming = ls?.optBoolean("isStreaming", false) ?: false,
                        unreadStreamId = ls?.str("unreadStreamId"),
                    )
                }
                "session_user_message" -> {
                    val msg = o.optJSONObject("message")
                    HanaEvent.UserMessage(
                        sessionPath = sessionPath,
                        sessionId = sessionId,
                        streamId = streamId,
                        inputId = o.str("inputId"),
                        clientMessageId = o.str("clientMessageId"),
                        text = msg?.str("text") ?: "",
                        timestamp = msg?.optLong("timestamp", 0) ?: 0,
                    )
                }
                "thinking_start" -> HanaEvent.ThinkingStart(sessionPath, streamId)
                "thinking_delta" -> HanaEvent.ThinkingDelta(sessionPath, streamId, o.str("requestId"), o.str("delta") ?: "")
                "thinking_end" -> HanaEvent.ThinkingEnd(sessionPath, streamId)
                "text_delta" -> HanaEvent.TextDelta(sessionPath, streamId, o.str("requestId"), o.str("delta") ?: "")
                "tool_start" -> HanaEvent.ToolStart(
                    sessionPath = sessionPath,
                    streamId = streamId,
                    requestId = o.str("requestId"),
                    id = o.str("id").orEmpty(),
                    name = o.str("name").orEmpty(),
                    argsJson = o.opt("args")?.let { if (it === JSONObject.NULL) null else it.toString() },
                )
                "tool_end" -> {
                    val status = o.str("status")
                    // 有的版本可能只带 status 不带 success，别因此误判成失败。
                    val ok = if (o.has("success")) o.optBoolean("success", false) else status == "succeeded"
                    HanaEvent.ToolEnd(
                        sessionPath = sessionPath,
                        streamId = streamId,
                        requestId = o.str("requestId"),
                        id = o.str("id").orEmpty(),
                        name = o.str("name").orEmpty(),
                        status = status,
                        ok = ok,
                        error = o.str("error"),
                    )
                }
                "stream_turn_end" -> HanaEvent.TurnEnd(
                    sessionPath = sessionPath,
                    sessionId = sessionId,
                    streamId = streamId,
                    requestId = o.str("requestId"),
                    modelStep = o.optInt("modelStep", 0),
                    assistantEntryId = o.str("assistantEntryId"),
                    userEntryId = o.str("userEntryId"),
                )
                "mood_text" -> HanaEvent.MoodDelta(sessionPath, o.str("delta") ?: "")
                "error" -> HanaEvent.ErrorEvent(
                    code = o.str("code"),
                    message = o.str("message") ?: o.str("error"),
                    clientMessageId = o.str("clientMessageId"),
                    sessionPath = sessionPath,
                )
                else -> HanaEvent.Other(type, raw)
            }
        }
    }
}
