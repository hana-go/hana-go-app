package com.hanago.app

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hanago.app.data.HanaClient
import com.hanago.app.data.HanaEvent
import com.hanago.app.data.HanaSession
import com.hanago.app.data.MessagesPage
import com.hanago.app.data.SessionMessage
import okhttp3.WebSocket
import kotlin.concurrent.thread

/** 时间线上的一项（历史消息和流式消息都归到这三种）。 */
sealed interface ChatItem {
    val key: String

    data class User(override val key: String, val text: String) : ChatItem
    data class Assistant(override val key: String, val text: String, val thinking: String) : ChatItem
    data class Tool(
        override val key: String,
        val name: String,
        val argsJson: String?,
        val status: String?,
        val ok: Boolean?,
        val error: String?,
    ) : ChatItem

    /** show_card 历史卡片（来自 messages 响应的 blocks[]），由 InlineCard 渲染。 */
    data class Card(
        override val key: String,
        val cardId: String,
        val title: String,
        val code: String?,
        val fileId: String?,
        val sessionId: String?,
        val sessionPath: String?,
    ) : ChatItem
}

data class LiveTool(
    val id: String,
    val name: String,
    val argsJson: String?,
    val status: String, // "running" | "succeeded" | "failed"
    val error: String? = null,
)

/** 已注册好的卡片文档：绝对 URL + 服务端返回的 initial state（JSON 串，可能为 null）。 */
data class CardDoc(val url: String, val initialStateJson: String?)

/** 正在流式接收的这一轮助手输出（跨多个 modelStep 累积）。 */
data class LiveTurn(
    val thinking: String = "",
    val text: String = "",
    val tools: List<LiveTool> = emptyList(),
)

enum class Phase { Checking, Login, Ready }

/**
 * 壳的原生会话控制器：登录态 → 会话列表 → 打开会话拉历史 → WS 事件流驱动消息流 → 发消息。
 * 状态是 Compose state，只能在主线程写；网络和 WS 都在后台线程，回主线程用 Handler.post。
 */
class ChatController(
    private val client: HanaClient,
) {
    private val main = Handler(Looper.getMainLooper())

    /** 本机 server 根地址（给表面 WebView 用）。 */
    val baseUrl: String get() = client.baseUrl

    var phase by mutableStateOf(Phase.Checking)
        private set
    var loginError by mutableStateOf<String?>(null)
        private set
    var banner by mutableStateOf<String?>(null)
        private set
    var sessions by mutableStateOf<List<HanaSession>>(emptyList())
        private set
    var current by mutableStateOf<HanaSession?>(null)
        private set
    var items by mutableStateOf<List<ChatItem>>(emptyList())
        private set
    var live by mutableStateOf<LiveTurn?>(null)
        private set
    var streaming by mutableStateOf(false)
        private set
    var connected by mutableStateOf(false)
        private set
    var loadingMessages by mutableStateOf(false)
        private set

    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var closed = false

    // 轮次代号：每次开新一轮（Status isStreaming=true）或收尾（finishTurn）都自增；
    // 异步回来的历史结果要核对代号与当前会话，防止陈旧结果覆盖新内容。
    private var turnGen = 0

    // 已注册的卡片文档缓存（cardId → doc），滚出视野再回来不重复 PUT。
    private val cardDocs = java.util.concurrent.ConcurrentHashMap<String, CardDoc>()

    // ---- 生命周期 ----

    /** 引擎端口就绪后调：先拿已保存的 cookie 试会话列表，不行就去登录页。 */
    fun start() {
        bg {
            try {
                val list = client.listSessions()
                main.post {
                    if (closed) return@post
                    sessions = list
                    phase = Phase.Ready
                    connectWs()
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed) return@post
                    phase = Phase.Login
                    loginError = null
                }
            }
        }
    }

    fun login(username: String, password: String) {
        loginError = null
        bg {
            try {
                client.login(username, password)
                val list = client.listSessions()
                main.post {
                    if (closed) return@post
                    sessions = list
                    phase = Phase.Ready
                    connectWs()
                }
            } catch (e: Throwable) {
                main.post { loginError = e.message ?: "登录失败" }
            }
        }
    }

    fun shutdown() {
        closed = true
        try { ws?.close(1000, null) } catch (_: Throwable) {}
        client.shutdown()
    }

    // ---- WS ----

    private fun connectWs() {
        bg {
            try {
                val ticket = client.requestWsTicket()
                if (closed) return@bg
                ws = client.openEventStream(
                    ticket = ticket,
                    onEvent = { e -> main.post { if (!closed) handleEvent(e) } },
                    onOpen = { main.post { if (!closed) connected = true } },
                    onClosed = { reason ->
                        main.post {
                            if (closed) return@post
                            if (connected) {
                                connected = false
                                // 断线后不能把发送按钮永远锁死；流式内容保留在 live 里。
                                streaming = false
                                banner = "连接已断开" + (reason?.let { "：$it" } ?: "")
                            }
                        }
                    },
                    onError = { /* 回调解析异常：吞掉，不让读线程崩 */ },
                )
            } catch (e: Throwable) {
                main.post { if (!closed) banner = "事件流连接失败：${e.message}" }
            }
        }
    }

    // ---- 会话 ----

    fun refreshSessions() {
        bg {
            try {
                val list = client.listSessions()
                main.post { if (!closed) sessions = list }
            } catch (_: Throwable) {
            }
        }
    }

    fun openSession(s: HanaSession) {
        current = s
        items = emptyList()
        live = null
        streaming = s.isStreaming
        banner = null
        loadingMessages = true
        bg {
            try {
                val page = client.getMessages(s.path, s.sessionId)
                main.post {
                    if (closed || current?.path != s.path) return@post
                    items = historyToItems(page)
                    loadingMessages = false
                    // 列表快照里的 isStreaming 可能已陈旧；没在收流就把“正在回复”归零
                    if (live == null) streaming = false
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed || current?.path != s.path) return@post
                    loadingMessages = false
                    banner = "读取消息失败：${e.message}"
                }
            }
        }
    }

    fun closeSession() {
        current = null
        items = emptyList()
        live = null
        streaming = false
        banner = null
        refreshSessions()
    }

    fun dismissBanner() {
        banner = null
    }

    /**
     * 为一张历史卡片向 server 注册文档（PUT /api/cards/:id），回调给出可直接装载的文档（URL + initial state）。
     * 桌面也是每次挂载先 PUT 再加载；本机按 cardId 缓存结果。
     */
    fun cardDocument(item: ChatItem.Card, onReady: (Result<CardDoc>) -> Unit) {
        cardDocs[item.cardId]?.let { onReady(Result.success(it)); return }
        bg {
            val result = try {
                val doc = client.registerCard(
                    cardId = item.cardId,
                    title = item.title,
                    code = item.code,
                    fileId = item.fileId,
                    sessionId = item.sessionId,
                    sessionPath = item.sessionPath,
                )
                val resolved = CardDoc(client.absoluteUrl(doc.documentPath), doc.initialStateJson)
                cardDocs[item.cardId] = resolved
                Result.success(resolved)
            } catch (e: Throwable) {
                Result.failure(e)
            }
            main.post { if (!closed) onReady(result) }
        }
    }

    /** 当前 cookie，给表面 WebView 同步用。 */
    fun webCookies(): List<Pair<String, String>> = client.cookies()

    fun send(text: String) {
        val s = current ?: return
        val socket = ws
        val body = text.trim()
        if (body.isEmpty()) return
        if (socket == null || !connected) {
            banner = "还没连上，发不出去"
            return
        }
        bg {
            val ok = client.sendPrompt(socket, s.path, s.sessionId, body)
            if (!ok) main.post { banner = "发送失败：连接不可用" }
        }
    }

    // ---- 事件处理（主线程） ----

    private fun handleEvent(e: HanaEvent) {
        val cur = current
        when (e) {
            is HanaEvent.Status -> {
                if (cur == null || e.sessionPath != cur.path) return
                if (e.isStreaming) {
                    turnGen++
                    streaming = true
                } else if (streaming) {
                    finishTurn()
                }
            }
            is HanaEvent.SessionListStatus -> {
                // 列表里的 streaming 标记跟着刷新；当前会话结束时收尾
                if (cur != null && e.sessionPath == cur.path && !e.isStreaming && streaming) finishTurn()
            }
            is HanaEvent.UserMessage -> {
                if (cur == null || e.sessionPath != cur.path) return
                val key = "u-${e.inputId ?: e.timestamp}"
                if (items.none { it.key == key }) items = items + ChatItem.User(key, e.text)
            }
            is HanaEvent.ThinkingStart -> {
                if (cur == null || e.sessionPath != cur.path) return
                if (live == null) live = LiveTurn()
            }
            is HanaEvent.ThinkingDelta -> {
                if (cur == null || e.sessionPath != cur.path) return
                val l = live ?: LiveTurn().also { live = it }
                live = l.copy(thinking = l.thinking + e.delta)
            }
            is HanaEvent.ThinkingEnd -> { /* 只是边界 */ }
            is HanaEvent.TextDelta -> {
                if (cur == null || e.sessionPath != cur.path) return
                val l = live ?: LiveTurn().also { live = it }
                live = l.copy(text = l.text + e.delta)
            }
            is HanaEvent.ToolStart -> {
                if (cur == null || e.sessionPath != cur.path) return
                val l = live ?: LiveTurn().also { live = it }
                live = l.copy(tools = l.tools + LiveTool(e.id, e.name, e.argsJson, "running"))
            }
            is HanaEvent.ToolEnd -> {
                if (cur == null || e.sessionPath != cur.path) return
                val l = live ?: return
                live = l.copy(
                    tools = l.tools.map { t ->
                        if (t.id == e.id) t.copy(status = e.status ?: if (e.ok) "succeeded" else "failed", error = e.error) else t
                    }
                )
            }
            is HanaEvent.TurnEnd -> { /* 每步一条，整轮结束看 status / list_status */ }
            is HanaEvent.MoodDelta -> { /* mood 是内部独白，不展示；历史里它会以 <mood> 前缀出现在 content */ }
            is HanaEvent.ErrorEvent -> {
                if (e.sessionPath == null || e.sessionPath == cur?.path) {
                    banner = "出错：${e.message ?: e.code ?: "未知错误"}"
                }
            }
            is HanaEvent.Other -> { /* session_title / session_metadata_updated 等：不关心 */ }
        }
    }

    /** 整轮结束：拉一次服务器历史替换本地的流式积累（服务端为准，顺便拿到 toolCalls 等）。 */
    private fun finishTurn() {
        streaming = false
        val s = current ?: return
        val gen = ++turnGen
        bg {
            try {
                val page = client.getMessages(s.path, s.sessionId)
                main.post {
                    if (closed || current?.path != s.path || gen != turnGen) return@post
                    items = historyToItems(page)
                    live = null
                }
            } catch (_: Throwable) {
                // 拉失败：把流式结果落成静态项，别让用户看到东西消失
                main.post {
                    if (closed || current?.path != s.path || gen != turnGen) return@post
                    val l = live
                    if (l != null) {
                        val extra = liveToItems(l, gen.toString())
                        items = items + extra
                        live = null
                    }
                }
            }
            if (!closed) refreshSessions()
        }
    }

    private fun bg(block: () -> Unit) {
        thread(name = "hana-io") { block() }
    }

    companion object {
        private val MOOD_RE = Regex("^\\s*<mood>[\\s\\S]*?</mood>\\s*")

        fun stripMood(content: String): String = content.replace(MOOD_RE, "").trim()

        fun historyToItems(page: MessagesPage): List<ChatItem> {
            val out = ArrayList<ChatItem>()
            val placed = HashSet<String>()
            var msgIndex = 0
            for ((pos, m) in page.messages.withIndex()) {
                val mkey = "${msgIndex++}-${m.entryId?.takeIf { it.isNotEmpty() } ?: m.id}"
                when (m.role) {
                    "user" -> out.add(ChatItem.User("u-$mkey", m.displayText ?: m.content))
                    "assistant" -> {
                        var idx = 0
                        for (t in m.toolCalls) {
                            out.add(
                                ChatItem.Tool(
                                    key = "t-$mkey-${t.id}-$idx",
                                    name = t.name,
                                    argsJson = t.argsJson,
                                    status = t.status,
                                    ok = t.success,
                                    error = t.error,
                                )
                            )
                            idx++
                        }
                        val text = stripMood(m.content)
                        val thinking = m.thinking.trim()
                        if (text.isNotEmpty() || thinking.isNotEmpty()) {
                            out.add(
                                ChatItem.Assistant(
                                    key = "a-$mkey",
                                    text = text,
                                    thinking = thinking,
                                )
                            )
                        }
                    }
                    else -> { /* custom 等：S1 不渲染 */ }
                }
                // blocks 的 afterIndex 由服务端重基为「页内消息下标」（不是消息的绝对 id）：
                // 超过 50 条的会话分页后 id 是绝对序号，会时不上。
                for (b in page.blocks) {
                    if (b.afterIndex == pos && placed.add(b.cardId)) out.add(cardItem(b))
                }
            }
            // afterIndex 对不上任何消息的块（分页截断等）：保底放到末尾，别丢
            for (b in page.blocks) {
                if (placed.add(b.cardId)) out.add(cardItem(b))
            }
            return out
        }

        private fun cardItem(b: com.hanago.app.data.CardBlock): ChatItem.Card = ChatItem.Card(
            key = "card-${b.cardId}",
            cardId = b.cardId,
            title = b.title,
            code = b.code,
            fileId = b.fileId,
            sessionId = b.sessionId,
            sessionPath = b.sessionPath,
        )

        fun liveToItems(l: LiveTurn, suffix: String = ""): List<ChatItem> {
            val out = ArrayList<ChatItem>()
            for (t in l.tools) {
                out.add(ChatItem.Tool("live-t-$suffix-${t.id}", t.name, t.argsJson, t.status, t.status == "succeeded", t.error))
            }
            if (l.text.isNotEmpty() || l.thinking.isNotEmpty()) {
                out.add(ChatItem.Assistant("live-a-$suffix", l.text, l.thinking))
            }
            return out
        }

        /** 会话列表里显示的标题。 */
        fun sessionTitle(s: HanaSession): String {
            val t = s.title?.trim().orEmpty()
            if (t.isNotEmpty()) return t
            val f = s.firstMessage.lineSequence().firstOrNull()?.trim().orEmpty()
            return f.ifEmpty { "（空会话）" }.take(40)
        }
    }
}
