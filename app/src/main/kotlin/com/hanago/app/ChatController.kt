package com.hanago.app

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hanago.app.data.AgentInfo
import com.hanago.app.data.HanaClient
import com.hanago.app.data.HanaEvent
import com.hanago.app.data.HanaSession
import com.hanago.app.data.MessagesPage
import com.hanago.app.data.SessionMessage
import com.hanago.app.data.UploadedFile
import com.hanago.app.data.WsFrame
import okhttp3.WebSocket
import org.json.JSONObject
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

enum class Phase { Checking, Ready, Failed }

/** 审批条内容（WS session_confirmation 里要求的字段）。 */
data class ConfirmUi(
    val confirmId: String,
    val title: String,
    val body: String,
    val subjectLabel: String,
    val subjectDetail: String,
    val confirmLabel: String,
    val rejectLabel: String,
)

/**
 * 壳的原生会话控制器：会话列表 → 打开会话拉历史 → WS 事件流驱动消息流 → 发消息。
 * 鉴权靠本机 loopback token（HanaClient 里的 Bearer），没有登录页。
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
    var failure by mutableStateOf<String?>(null)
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
    var creatingSession by mutableStateOf(false)
        private set
    var pendingAttachments by mutableStateOf<List<UploadedFile>>(emptyList())
        private set
    var uploading by mutableStateOf(0)
        private set
    /** 当前挂着的审批（tool_action_approval 等）；null = 没有。 */
    var pendingConfirm by mutableStateOf<ConfirmUi?>(null)
        private set
    /** 审批 POST 在飞：按钮置灰，防连点。 */
    var confirming by mutableStateOf(false)
        private set
    /** 新会话页用的助手列表（GET /api/agents?fresh=1）。 */
    var agents by mutableStateOf<List<AgentInfo>>(emptyList())
        private set
    /** 新会话页当前选中的助手 id。 */
    var selectedAgentId by mutableStateOf<String?>(null)
        private set

    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var closed = false

    // 断线重连：每连一个新 WS 就把代号 +1，旧连接晚到的回调直接丢弃。
    private var wsGen = 0
    private var reconnectAttempt = 0
    private var reconnectPending = false

    // 当前会话正在收的流：streamId + 已见到的最大 seq（给 resume_stream 用）。
    private var liveStreamId: String? = null
    private var liveSeq: Long = -1L

    // 轮次代号：每次开新一轮（Status isStreaming=true）或收尾（finishTurn）都自增；
    // 异步回来的历史结果要核对代号与当前会话，防止陈旧结果覆盖新内容。
    private var turnGen = 0

    // 已注册的卡片文档缓存（cardId → doc），滚出视野再回来不重复 PUT。
    private val cardDocs = java.util.concurrent.ConcurrentHashMap<String, CardDoc>()

    // ---- 生命周期 ----

    /** 引擎端口就绪后调：先换一份 Web 会话 cookie（给卡片 WebView），再拉会话列表。 */
    fun start() {
        bg {
            try {
                if (!client.exchangeWebSession()) EngineHost.log("[chat] Web 会话 cookie 换取失败")
                val list = client.listSessions()
                val agentList = try {
                    client.listAgents()
                } catch (_: Throwable) {
                    emptyList()
                }
                main.post {
                    if (closed) return@post
                    sessions = list
                    agents = agentList
                    if (selectedAgentId == null) {
                        selectedAgentId = (agentList.firstOrNull { it.isCurrent } ?: agentList.firstOrNull { it.isPrimary } ?: agentList.firstOrNull())?.id
                    }
                    phase = Phase.Ready
                    connectWs()
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed) return@post
                    phase = Phase.Failed
                    failure = e.message ?: "连接失败"
                }
            }
        }
    }

    fun retry() {
        if (phase == Phase.Checking) return
        phase = Phase.Checking
        failure = null
        start()
    }

    fun shutdown() {
        closed = true
        reconnectPending = false
        main.removeCallbacksAndMessages(null)
        try { ws?.close(1000, null) } catch (_: Throwable) {}
        client.shutdown()
    }

    // ---- WS ----

    private fun connectWs() {
        val gen = ++wsGen
        // 旧连接（如果有）先取消；它的回调带旧 gen，会被丢掉。
        try { ws?.cancel() } catch (_: Throwable) {}
        ws = null
        bg {
            try {
                val ticket = client.requestWsTicket()
                if (closed || gen != wsGen) return@bg
                ws = client.openEventStream(
                    ticket = ticket,
                    onFrame = { f -> main.post { if (!closed && gen == wsGen) handleFrame(f) } },
                    onOpen = { main.post { if (!closed && gen == wsGen) onWsOpen() } },
                    onClosed = { reason ->
                        main.post {
                            if (!closed && gen == wsGen) onWsClosed(reason)
                        }
                    },
                    onError = { /* 回调解析异常：吞掉，不让读线程崩 */ },
                )
            } catch (e: Throwable) {
                main.post {
                    if (closed || gen != wsGen) return@post
                    connected = false
                    banner = "事件流连接失败：${e.message ?: "网络错误"}，正在重试…"
                    scheduleReconnect()
                }
            }
        }
    }

    private fun onWsOpen(resumeTry: Int = 0) {
        connected = true
        reconnectAttempt = 0
        reconnectPending = false
        clearConnectionBanner()
        val s = current
        if (s != null) {
            if (streaming || liveStreamId != null) {
                // 掉线时正在收流：带上 streamId 和已见到的最大 seq，让服务端补发缺的事件
                val sock = ws
                val streamId = liveStreamId
                val seq = liveSeq.coerceAtLeast(0)
                if (sock != null) {
                    bg {
                        val ok = client.sendResumeStream(sock, s.path, s.sessionId, streamId, seq)
                        // 没发出去（socket 正在关）：取消掉走 onClosed 重连，别把 streaming 挂死
                        if (!ok) {
                            try { sock.cancel() } catch (_: Throwable) {}
                        }
                    }
                } else if (resumeTry < 5) {
                    // onOpen 回调可能比 bg 线程上 `ws = openEventStream(...)` 的赋值先到：稍等再取，别把 resume 吞掉
                    main.postDelayed({ if (!closed) onWsOpen(resumeTry + 1) }, 50)
                }
            } else {
                reloadCurrent(s)
            }
        } else {
            refreshSessions()
        }
    }

    /** 用户气泡的展示文本：附件标签 + 正文（剥掉服务端加的 [SessionFile] 行）。历史与实时/重放三处共用。 */
    private fun shownUserText(text: String, attachmentNames: List<String>): String {
        val (clean, markerLabels) = splitSessionFileMarkers(text)
        val labels = if (attachmentNames.isNotEmpty()) attachmentNames else markerLabels
        return buildString {
            if (labels.isNotEmpty()) append(labels.joinToString("  ") { "📎 $it" })
            if (clean.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(clean)
            }
        }.ifEmpty { text }
    }

    /** 只清连接类的 banner，不动业务错误提示。 */
    private fun clearConnectionBanner() {
        val b = banner
        if (b != null && (b.startsWith("连接已断开") || b.startsWith("事件流连接失败"))) banner = null
    }

    private fun onWsClosed(reason: String?) {
        connected = false
        banner = if (reason != null) "连接已断开（$reason），正在重连…" else "连接已断开，正在重连…"
        scheduleReconnect()
    }

    /** 退避重连：1s → 2s → 4s → 8s → 15s（封顶），成功后归零。 */
    private fun scheduleReconnect() {
        if (closed || reconnectPending) return
        reconnectPending = true
        val delay = RECONNECT_DELAYS[minOf(reconnectAttempt, RECONNECT_DELAYS.size - 1)]
        reconnectAttempt++
        main.postDelayed({
            reconnectPending = false
            if (!closed && !connected) connectWs()
        }, delay)
    }

    /** 重连后没在流式：静静把当前会话的消息重新拉一遍，把掉线期间的变化补回来。 */
    private fun reloadCurrent(s: HanaSession) {
        bg {
            try {
                val page = client.getMessages(s.path, s.sessionId)
                main.post {
                    if (closed || current?.path != s.path) return@post
                    items = historyToItems(page)
                }
            } catch (_: Throwable) {
            }
        }
        refreshSessions()
    }

    /** 一帧下行：交给 handleEvent，再按最新状态记 seq / streamId（断了好续）。
     * 只有还在流式时才记：回合结束后迟到的帧（服务端补发的 deferred 事件）不能把
     * liveStreamId 涂回去，否则下次重连会去续一个已结束的流而不是重拉历史。 */
    private fun handleFrame(f: WsFrame) {
        val curPath = current?.path
        handleEvent(f.event)
        val seq = f.seq ?: return
        val s = current ?: return
        val sp = f.sessionPath ?: curPath
        if (sp != s.path || !streaming) return
        val sid = f.streamId ?: liveStreamId
        if (sid != null && sid != liveStreamId) {
            liveStreamId = sid
            liveSeq = seq
        } else if (seq > liveSeq) {
            liveSeq = seq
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
        liveStreamId = s.unreadStreamId
        liveSeq = -1L
        pendingAttachments = emptyList()
        pendingConfirm = null
        confirming = false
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
        liveStreamId = null
        liveSeq = -1L
        pendingAttachments = emptyList()
        pendingConfirm = null
        confirming = false
        banner = null
        refreshSessions()
    }

    /**
     * 新建会话（POST /api/sessions/new）→ 刷新列表 → 直接打开新会话。
     * 新会话在列表里还拿不到（或列表请求失败）时用响应自带的 path / sessionId 也能先开。
     */
    fun newSession() {
        if (creatingSession) return
        creatingSession = true
        bg {
            try {
                val created = client.createSession()
                val listed = try {
                    client.listSessions()
                } catch (_: Throwable) {
                    null
                }
                val s = listed?.firstOrNull { it.path == created.path } ?: created
                main.post {
                    if (closed) return@post
                    creatingSession = false
                    if (listed != null) sessions = listed
                    openSession(s)
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed) return@post
                    creatingSession = false
                    banner = "新建会话失败：${e.message}"
                }
            }
        }
    }

    fun dismissBanner() {
        banner = null
    }

    /** 新会话页点助手横条：切换接下来新会话用哪个助手。 */
    fun selectAgent(id: String) {
        selectedAgentId = id
    }

    /** 新会话页点发送：按选中的助手建会话（POST /api/sessions/new {agentId}），建好后打开并立刻把这句发出去。 */
    fun startNewSession(text: String) {
        if (creatingSession) return
        val body = text.trim()
        if (body.isEmpty()) return
        if (!connected) {
            banner = "还没连上，发不出去"
            return
        }
        creatingSession = true
        val agentId = selectedAgentId
        bg {
            try {
                val created = client.createSession(agentId)
                val listed = try {
                    client.listSessions()
                } catch (_: Throwable) {
                    null
                }
                val s = listed?.firstOrNull { it.path == created.path } ?: created
                main.post {
                    if (closed) return@post
                    creatingSession = false
                    if (listed != null) sessions = listed
                    openSession(s)
                    send(body)
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed) return@post
                    creatingSession = false
                    banner = "新建会话失败：${e.message}"
                }
            }
        }
    }

    /** 审批条上的同意 / 拒绝：POST /api/confirm/:confirmId；成功后本地先撤条，失败回 banner。 */
    fun resolveConfirm(confirmed: Boolean) {
        val c = pendingConfirm ?: return
        if (confirming) return
        confirming = true
        bg {
            try {
                client.resolveConfirmation(c.confirmId, confirmed)
                main.post {
                    confirming = false
                    if (!closed && pendingConfirm?.confirmId == c.confirmId) pendingConfirm = null
                }
            } catch (e: Throwable) {
                main.post {
                    confirming = false
                    if (!closed) banner = "审批没发出去：${e.message ?: "网络错误"}"
                }
            }
        }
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

    /** 把选中的附件（已经读成字节）传到当前会话的 session-files，成功后挂到待发送列表。 */
    fun attach(name: String, mimeType: String, bytes: ByteArray) {
        val s = current ?: return
        if (bytes.isEmpty()) return
        uploading++
        bg {
            try {
                val f = client.uploadBlob(s.path, name, mimeType, bytes)
                main.post {
                    uploading = (uploading - 1).coerceAtLeast(0)
                    // 上传期间换了会话：结果丢掉，不能把它算到新会话头上
                    if (!closed && current?.path == s.path) pendingAttachments = pendingAttachments + f
                }
            } catch (e: Throwable) {
                main.post {
                    uploading = (uploading - 1).coerceAtLeast(0)
                    if (!closed) banner = "附件上传失败：${e.message ?: "网络错误"}"
                }
            }
        }
    }

    fun removeAttachment(fileId: String) {
        pendingAttachments = pendingAttachments.filterNot { it.fileId == fileId }
    }

    /** 给界面用：选文件/读文件失败之类的小提示。 */
    fun reportBanner(text: String) {
        banner = text
    }

    fun send(text: String) {
        val s = current ?: return
        val socket = ws
        val body = text.trim()
        val refs = pendingAttachments
        if (body.isEmpty() && refs.isEmpty()) return
        if (socket == null || !connected) {
            banner = "还没连上，发不出去"
            return
        }
        // 发之前立刻把附件从待发列表摘掉：不然连点两下会把同一批附件发两遍；没发出去再放回
        if (refs.isNotEmpty()) pendingAttachments = pendingAttachments.filterNot { r -> refs.any { it.fileId == r.fileId } }
        bg {
            val ok = client.sendPrompt(socket, s.path, s.sessionId, body, fileRefs = refs)
            if (!ok) {
                main.post {
                    banner = "发送失败：连接不可用"
                    if (refs.isNotEmpty()) {
                        pendingAttachments = (refs + pendingAttachments).distinctBy { it.fileId }
                    }
                }
            }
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
                if (items.none { it.key == key }) {
                    // 纯附件发送时服务端给的 text 是空串，用附件名占位，不然气泡是空的
                    val shown = shownUserText(e.text, e.attachmentNames)
                    items = items + ChatItem.User(key, shown)
                }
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
            is HanaEvent.SessionConfirmation -> {
                if (cur == null || e.sessionPath != cur.path) return
                pendingConfirm = ConfirmUi(
                    confirmId = e.confirmId,
                    title = e.title,
                    body = e.body,
                    subjectLabel = e.subjectLabel,
                    subjectDetail = e.subjectDetail,
                    confirmLabel = e.confirmLabel,
                    rejectLabel = e.rejectLabel,
                )
            }
            is HanaEvent.ConfirmationResolved -> {
                if (pendingConfirm?.confirmId == e.confirmId) pendingConfirm = null
            }
            is HanaEvent.MoodDelta -> { /* mood 是内部独白，不展示；历史里它会以 <mood> 前缀出现在 content */ }
            is HanaEvent.StreamResume -> {
                if (cur == null || (e.sessionPath != null && e.sessionPath != cur.path)) return
                // 服务端约定：isStreaming 是 replay 缓存状态，runtimeIsStreaming 才是引擎还在跑
                val liveNow = e.runtimeIsStreaming ?: e.isStreaming
                if (e.reset || e.truncated) {
                    // streamId 对不上 / 缓冲被裁剪：本地流式积累不可信，清掉并重拉历史再重放
                    live = null
                    liveSeq = 0
                    reloadCurrent(cur)
                }
                if (e.streamId != null) liveStreamId = e.streamId
                for (re in e.events) {
                    // 重放可能带回历史里已有的用户消息：已经有同文的就不再插一个气泡
                    val ev = re.event
                    if (ev is HanaEvent.UserMessage &&
                        items.any { it is ChatItem.User && it.text == shownUserText(ev.text, ev.attachmentNames) }
                    ) {
                        if (re.seq > liveSeq) liveSeq = re.seq
                        continue
                    }
                    if (re.seq > liveSeq) liveSeq = re.seq
                    handleEvent(ev)
                }
                if (liveNow) {
                    streaming = true
                    turnGen++
                } else {
                    // 已经结束了（或根本没在流）：清掉流式标记，别把下次重连带去续一个死流
                    liveStreamId = null
                    liveSeq = -1L
                    if (streaming) finishTurn()
                }
            }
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
        liveStreamId = null
        liveSeq = -1L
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

        /** 断线重连退避（ms），到顶后一直用最后一档。 */
        private val RECONNECT_DELAYS = longArrayOf(1000, 2000, 4000, 8000, 15000)

        fun stripMood(content: String): String = content.replace(MOOD_RE, "").trim()

        private val SESSION_FILE_LINE_RE = Regex("""(?m)^\[SessionFile\]\s*(\{.*\})\s*$""")

        /** 把用户正文里的 `[SessionFile] {json}` 行剥掉，返回 (剩下的正文, 各个附件的 label)。 */
        fun splitSessionFileMarkers(content: String): Pair<String, List<String>> {
            val labels = ArrayList<String>()
            val cleaned = SESSION_FILE_LINE_RE.replace(content) { m ->
                try {
                    val label = JSONObject(m.groupValues[1]).optString("label")
                    if (label.isNotBlank()) labels.add(label)
                } catch (_: Throwable) {
                }
                ""
            }.trim()
            return cleaned to labels
        }

        fun historyToItems(page: MessagesPage): List<ChatItem> {
            val out = ArrayList<ChatItem>()
            val placed = HashSet<String>()
            var msgIndex = 0
            for ((pos, m) in page.messages.withIndex()) {
                val mkey = "${msgIndex++}-${m.entryId?.takeIf { it.isNotEmpty() } ?: m.id}"
                when (m.role) {
                    "user" -> {
                        // 附件消息的 content 前面有 [SessionFile] {...} 行（服务端加的），展示时剥掉，改用 📎 标签
                        val (clean, labels) = splitSessionFileMarkers(m.content)
                        val shown = buildString {
                            if (labels.isNotEmpty()) append(labels.joinToString("  ") { "📎 $it" })
                            if (clean.isNotEmpty()) {
                                if (isNotEmpty()) append("\n")
                                append(clean)
                            }
                        }.ifEmpty { m.displayText?.takeIf { it.isNotBlank() } ?: m.content }
                        out.add(ChatItem.User("u-$mkey", shown))
                    }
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
