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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hana server 1.5.118-beta 的客户端：REST（agent 配置 / 服务商测试 / 会话列表 / 历史消息 / ws-ticket）
 * 加一条 WS 事件流（发送 prompt、接收流式事件）。
 *
 * 都走本机 loopback token（server-info.json 里的 token）的 `Authorization: Bearer`，
 * 不用密码登录。卡片等 Web 表面需要的会话 cookie 用 [exchangeWebSession] 换一次。
 *
 * 都是阻塞调用（内部 execute()），调用方自己放在后台线程或协程里。
 */
class HanaClient(
    baseUrl: String,
    private val token: String,
) {

    private val base = baseUrl.trimEnd('/')

    /** 本机 server 的根地址（http://127.0.0.1:<port>）。 */
    val baseUrl: String get() = base
    private val baseHttp: HttpUrl = base.toHttpUrl()
    private val jar = MemoryCookieJar()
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

    /**
     * 用 loopback token 换一份 Web 会话 cookie（POST /api/web-auth/login {credential}），
     * 给卡片 WebView 等只能靠 cookie 的 Web 表面用。成功与否不影响 Bearer 调用，失败也不抛。
     */
    fun exchangeWebSession(): Boolean {
        return try {
            call("POST", "$base/api/web-auth/login", JSONObject().put("credential", token).toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---- 初始化（对齐桌面端 onboarding）----

    /**
     * GET /api/agents?fresh=1：能领新会话的 agent 列表。
     * 1.6.74-beta 起默认列表不含 subagent pool 的成员（Artisan / Explorer）：服务端
     * assertCanCreateMainSession 对它们抛 409 code_pool_primary_session_forbidden，不能开主会话；
     * 不要去加 includeSubagentPool=1 把三个按钮找回来（0.6.1 试过，0.6.2 回退了）。
     * 1.5.118-beta 的默认列表本来就有三个。
     */
    fun listAgents(): List<AgentInfo> {
        val json = JSONObject(call("GET", "$base/api/agents?fresh=1"))
        val arr = json.optJSONArray("agents") ?: JSONArray()
        val out = ArrayList<AgentInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id").orEmpty()
            if (id.isEmpty()) continue
            val cm = o.optJSONObject("chatModel")
            out.add(
                AgentInfo(
                    id = id,
                    name = o.str("name") ?: id,
                    isPrimary = o.optBoolean("isPrimary", false),
                    isCurrent = o.optBoolean("isCurrent", false),
                    chatModelId = cm?.str("id")?.takeIf { it.isNotBlank() },
                    memoryMasterEnabled = if (o.has("memoryMasterEnabled") && !o.isNull("memoryMasterEnabled")) o.optBoolean("memoryMasterEnabled", true) else null,
                )
            )
        }
        return out
    }

    /** 按桌面端的规矩挑初始化目标：唯一 primary → 唯一 current → 只有一个 → 第一个。 */
    fun onboardingAgentId(): String? {
        val agents = listAgents()
        if (agents.isEmpty()) return null
        val primary = agents.filter { it.isPrimary }
        if (primary.size == 1) return primary[0].id
        val current = agents.filter { it.isCurrent }
        if (current.size == 1) return current[0].id
        if (agents.size == 1) return agents[0].id
        return primary.firstOrNull()?.id ?: agents[0].id
    }

    fun getAgentConfig(agentId: String): JSONObject =
        JSONObject(call("GET", "$base/api/agents/${enc(agentId)}/config"))

    /** PUT /api/agents/:id/config：部分 patch（与桌面同一套键名）。 */
    fun updateAgentConfig(agentId: String, patch: JSONObject) {
        val text = call("PUT", "$base/api/agents/${enc(agentId)}/config", patch.toString())
        val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
        if (json.has("ok") && !json.optBoolean("ok", true)) {
            throw IOException(json.str("error") ?: "agent config update failed")
        }
    }

    /** agent 有没有配好模型的 chat 模型（models.chat.id 非空）。 */
    fun hasChatModel(agentId: String): Boolean {
        val cfg = getAgentConfig(agentId)
        val models = cfg.optJSONObject("models") ?: return false
        val chat = models.opt("chat")
        val id = when (chat) {
            is JSONObject -> chat.str("id")
            is String -> chat
            else -> null
        }
        return !id.isNullOrBlank()
    }

    /** POST /api/providers/test。成功返回 null，失败返回错误文字。 */
    fun testProvider(baseUrl: String, api: String, apiKey: String): String? {
        val body = JSONObject()
            .put("base_url", baseUrl)
            .put("api", api)
            .put("api_key", apiKey)
            .toString()
        return try {
            val text = call("POST", "$base/api/providers/test", body)
            val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
            if (json.optBoolean("ok", false)) null
            else json.str("error") ?: json.str("message") ?: "连接测试失败"
        } catch (e: Throwable) {
            e.message ?: "连接测试失败"
        }
    }

    /** POST /api/providers/fetch-models：列模型。 */
    fun fetchModels(name: String, baseUrl: String, api: String, apiKey: String): List<DiscoveredModel> {
        val body = JSONObject()
            .put("name", name)
            .put("base_url", baseUrl)
            .put("api", api)
            .put("api_key", apiKey)
            .toString()
        val json = JSONObject(call("POST", "$base/api/providers/fetch-models", body))
        json.str("error")?.takeIf { it.isNotBlank() }?.let { throw IOException(it) }
        val arr = json.optJSONArray("models") ?: JSONArray()
        val out = ArrayList<DiscoveredModel>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id").orEmpty()
            if (id.isEmpty()) continue
            out.add(
                DiscoveredModel(
                    id = id,
                    name = o.str("name")?.takeIf { it.isNotBlank() },
                    context = longOrNull(o, "context") ?: longOrNull(o, "contextWindow"),
                    maxOutput = longOrNull(o, "maxOutput") ?: longOrNull(o, "maxTokens") ?: longOrNull(o, "maxOutputTokens"),
                    image = boolOrNull(o, "image") ?: boolOrNull(o, "vision"),
                    video = boolOrNull(o, "video"),
                    audio = boolOrNull(o, "audio"),
                    reasoning = boolOrNull(o, "reasoning"),
                )
            )
        }
        return out
    }

    /** PUT /api/preferences/models：utility 指向主模型。utility_large 在 1.5.118-beta 已废弃（传了回 400，
     * "shared model utility_large is no longer supported; set utility instead"），只发 utility。 */
    fun saveUtilityModels(provider: String, modelId: String) {
        val ref = JSONObject().put("id", modelId).put("provider", provider)
        val models = JSONObject().put("utility", ref)
        call("PUT", "$base/api/preferences/models", JSONObject().put("models", models).toString())
    }

    /** POST /api/preferences/setup-complete：首次配置完成标记。 */
    fun markSetupComplete() {
        call("POST", "$base/api/preferences/setup-complete", "{}")
    }

    // ---- 设置：「我」「助手」（桌面「我与助手」组）----

    /**
     * GET /api/config 的 user.name / day_boundary_hour / thinking_level + GET /api/user-profile。
     * 「关于你」读失败时 [MeSettings.about] 是 null（不能吞成空串，否则界面会把空串当成用户写的资料存回去）。
     */
    fun getMeSettings(): MeSettings {
        val cfg = JSONObject(call("GET", "$base/api/config"))
        val name = cfg.optJSONObject("user")?.str("name").orEmpty()
        val boundary = cfg.optInt("day_boundary_hour", 4)
        val thinking = cfg.str("thinking_level")?.takeIf { it.isNotBlank() } ?: "medium"
        val about: String? = try {
            JSONObject(call("GET", "$base/api/user-profile")).str("content").orEmpty()
        } catch (_: Throwable) {
            null
        }
        return MeSettings(name = name, about = about, dayBoundaryHour = boundary, thinkingLevel = thinking)
    }

    /** GET /api/config 只取 thinking_level（全局偏好）；没设就按 medium。 */
    fun getThinkingLevel(): String {
        val cfg = JSONObject(call("GET", "$base/api/config"))
        return cfg.str("thinking_level")?.takeIf { it.isNotBlank() } ?: "medium"
    }

    /** PUT /api/config {"user":{"name":…}}（全局偏好，不会动别的字段）。 */
    fun saveUserName(name: String) {
        call("PUT", "$base/api/config", JSONObject().put("user", JSONObject().put("name", name)).toString())
    }

    /** PUT /api/user-profile {"content":…}（「关于你」）。 */
    fun saveUserProfile(content: String) {
        call("PUT", "$base/api/user-profile", JSONObject().put("content", content).toString())
    }

    /** PUT /api/config {"day_boundary_hour":0..8}（「我的一天什么时候结束」）。 */
    fun saveDayBoundaryHour(hour: Int) {
        call("PUT", "$base/api/config", JSONObject().put("day_boundary_hour", hour).toString())
    }

    /** PUT /api/config {"thinking_level":…}；off / low / medium / high / max。 */
    fun saveThinkingLevel(level: String) {
        call("PUT", "$base/api/config", JSONObject().put("thinking_level", level).toString())
    }

    /** GET /api/usage/llm/summary?since=<ISO 时刻>：过去 [days] 天的用量汇总。 */
    fun getUsageSummary(days: Int = 30): UsageSummary {
        val since = java.time.Instant.now().minus(java.time.Duration.ofDays(days.toLong())).toString()
        val j = JSONObject(call("GET", "$base/api/usage/llm/summary?since=${enc(since)}"))
        return UsageSummary(
            totalTokens = j.optLong("totalTokens", 0L),
            inputTokens = j.optLong("inputTokens", 0L),
            outputTokens = j.optLong("outputTokens", 0L),
            requests = j.optLong("requests", 0L),
        )
    }

    /** GET /api/usage/llm/daily?since=YYYY-MM-DD&until=YYYY-MM-DD：每天的总 token（多行按日期合并，按日期升序）。 */
    fun getUsageDaily(days: Int = 30): List<UsageDay> {
        val today = java.time.LocalDate.now()
        val since = today.minusDays(days.toLong() - 1).toString()
        val j = JSONObject(call("GET", "$base/api/usage/llm/daily?since=$since&until=$today"))
        val rows = j.optJSONArray("rows") ?: JSONArray()
        val byDate = LinkedHashMap<String, Long>()
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            val d = o.str("date") ?: continue
            val t = o.optJSONObject("tokens")?.optLong("total", 0L) ?: 0L
            byDate[d] = (byDate[d] ?: 0L) + t
        }
        return byDate.entries.map { UsageDay(it.key, it.value) }.sortedBy { it.date }
    }

    /** GET /api/agents?projection=mobile-settings：设置页「助手」列表。 */
    fun listAgentsForSettings(): List<AgentBrief> {
        val json = JSONObject(call("GET", "$base/api/agents?projection=mobile-settings"))
        val arr = json.optJSONArray("agents") ?: JSONArray()
        val out = ArrayList<AgentBrief>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id")?.takeIf { it.isNotBlank() } ?: continue
            out.add(
                AgentBrief(
                    id = id,
                    name = o.str("agentName")?.takeIf { it.isNotBlank() } ?: id,
                    yuan = o.str("yuan").orEmpty(),
                    hasAvatar = o.optBoolean("hasAvatar", false),
                )
            )
        }
        return out
    }

    /** GET /api/agents/:id/config：抽「助手」页要的那几个字段。 */
    fun getAgentProfile(agentId: String): AgentProfile {
        val cfg = getAgentConfig(agentId)
        val models = cfg.optJSONObject("models")
        val chat = models?.opt("chat")
        val provider = if (chat is JSONObject) chat.str("provider").orEmpty() else ""
        val modelId = when (chat) {
            is JSONObject -> chat.str("id").orEmpty()
            is String -> chat
            else -> ""
        }
        return AgentProfile(
            id = agentId,
            name = cfg.optJSONObject("agent")?.str("name").orEmpty(),
            modelProvider = provider,
            modelId = modelId,
            // 服务端缺省是 standard
            toolCallMode = cfg.str("tool_call_mode")?.takeIf { it.isNotBlank() } ?: "standard",
            memoryEnabled = cfg.optJSONObject("memory")?.optBoolean("enabled", true) ?: true,
            experienceEnabled = cfg.optJSONObject("experience")?.optBoolean("enabled", false) ?: false,
        )
    }

    /** GET /api/agents/:id/identity（身份简介；没写过时服务端给模板）。 */
    fun getAgentIdentity(agentId: String): String =
        JSONObject(call("GET", "$base/api/agents/${enc(agentId)}/identity")).str("content").orEmpty()

    fun saveAgentIdentity(agentId: String, content: String) {
        call("PUT", "$base/api/agents/${enc(agentId)}/identity", JSONObject().put("content", content).toString())
    }

    /** GET /api/agents/:id/agents-md（AGENTS.md 人格定义；没写过时服务端给模板）。 */
    fun getAgentsMd(agentId: String): String =
        JSONObject(call("GET", "$base/api/agents/${enc(agentId)}/agents-md")).str("content").orEmpty()

    fun saveAgentsMd(agentId: String, content: String) {
        call("PUT", "$base/api/agents/${enc(agentId)}/agents-md", JSONObject().put("content", content).toString())
    }

    /** GET /api/memories/compiled?agentId=：编译后的记忆分块文本（桌面那页的「重要事实 / 今天 / …」）。 */
    fun getCompiledMemories(agentId: String): String =
        JSONObject(call("GET", "$base/api/memories/compiled?agentId=${enc(agentId)}")).str("content").orEmpty()

    /** DELETE /api/memories?agentId=：清除记忆（facts + 编译记忆）。 */
    fun clearMemories(agentId: String) {
        call("DELETE", "$base/api/memories?agentId=${enc(agentId)}")
    }

    /** GET /api/agents/:id/pinned：指定的记忆（「添加一条指定记忆」那几条）。 */
    fun getPinnedMemories(agentId: String): List<String> {
        val arr = JSONObject(call("GET", "$base/api/agents/${enc(agentId)}/pinned")).optJSONArray("pins") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    /** PUT /api/agents/:id/pinned：整表替换（服务端没有单项增删）。 */
    fun savePinnedMemories(agentId: String, pins: List<String>) {
        val arr = JSONArray()
        pins.forEach { arr.put(it) }
        call("PUT", "$base/api/agents/${enc(agentId)}/pinned", JSONObject().put("pins", arr).toString())
    }

    /** GET /api/agents/:id/experience：经验正文（experience.enabled=false 时服务端 403）。 */
    fun getAgentExperience(agentId: String): String =
        JSONObject(call("GET", "$base/api/agents/${enc(agentId)}/experience")).str("content").orEmpty()

    fun saveAgentExperience(agentId: String, content: String) {
        call("PUT", "$base/api/agents/${enc(agentId)}/experience", JSONObject().put("content", content).toString())
    }

    /**
     * GET /api/models?projection=mobile-settings → 可选模型（id / name / provider）。
     * 注意不是 /api/preferences/models：那个的 models 是 {utility, vision} 对象，不是可选模型数组。
     * 缺 provider 的项跳过（选它没法拼出 models.chat 的 provider）。
     */
    fun listModelOptions(): List<ModelOption> {
        val arr = JSONObject(call("GET", "$base/api/models?projection=mobile-settings")).optJSONArray("models") ?: return emptyList()
        val out = ArrayList<ModelOption>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id")?.takeIf { it.isNotBlank() } ?: continue
            val provider = o.str("provider").orEmpty()
            if (provider.isBlank()) continue
            out.add(ModelOption(id = id, name = o.str("name")?.takeIf { it.isNotBlank() } ?: id, provider = provider))
        }
        return out
    }

    // ---- 设置页：应用（Hana v2 Apps）的设置贡献 ----

    /**
     * GET /api/settings/snapshot 里的 contributedSettingsTabs（应用设置贡献）。
     * schema 型的带 schema 与 values；app-ui 型只有标题与页面地址。snapshot 整体很大，只取这一节。
     */
    fun listSettingsContributions(): List<SettingsContribution> {
        val json = JSONObject(call("GET", "$base/api/settings/snapshot"))
        val arr = json.optJSONArray("contributedSettingsTabs") ?: return emptyList()
        val out = ArrayList<SettingsContribution>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id")?.takeIf { it.isNotBlank() } ?: continue
            out.add(
                SettingsContribution(
                    id = id,
                    title = o.str("title") ?: id,
                    kind = o.str("kind") ?: "",
                    schema = o.optJSONObject("schema"),
                    values = o.optJSONObject("values"),
                )
            )
        }
        return out
    }

    /**
     * PUT /api/settings/contributions/:id/config：保存一个 schema 型应用设置。
     * 请求体 `{values: {...}}`；服务端校验（SETTINGS_CONTRIBUTION_CONFIG_INVALID）或其它错误会抛 IOException。
     */
    fun saveSettingsContribution(id: String, values: JSONObject) {
        val body = JSONObject().put("values", values).toString()
        call("PUT", "$base/api/settings/contributions/${enc(id)}/config", body)
    }

    /** GET /api/sessions：会话列表（最近修改在前，服务器给的顺序）。 */
    fun listSessions(): List<HanaSession> {
        val arr = JSONArray(call("GET", "$base/api/sessions"))
        return ArrayList<HanaSession>(arr.length()).also { out ->
            for (i in 0 until arr.length()) out.add(parseSession(arr.getJSONObject(i)))
        }
    }

    /**
     * POST /api/sessions/new：新建一个空会话。桌面端也是空 body 直接 POST；
     * 响应 { ok, path, sessionId, cwd, namespace, agentId, agentName, ... }。
     * 返回的 HanaSession 可直接交给打开会话（title / modified 等由之后的列表刷新补上）。
     */
    fun createSession(agentId: String? = null): HanaSession {
        val body = JSONObject()
        if (!agentId.isNullOrBlank()) body.put("agentId", agentId)
        val o = JSONObject(call("POST", "$base/api/sessions/new", body.toString()))
        val path = o.str("path").orEmpty()
        if (path.isEmpty()) throw IOException("sessions/new 响应里没有 path")
        return HanaSession(
            sessionId = o.str("sessionId").orEmpty(),
            path = path,
            title = null,
            firstMessage = "",
            modified = null,
            messageCount = 0,
            cwd = o.str("cwd"),
            agentId = o.str("agentId"),
            agentName = o.str("agentName"),
            isStreaming = false,
            unreadStreamId = null,
        )
    }

    /**
     * POST /api/upload-blob：把附件传进会话的 session-files 目录，拿到 fileId。
     * 请求 { sessionPath, blobs: [{ name, base64Data, mimeType }] }；响应 uploads[0] 带 fileId / label。
     * 失败时 uploads[0] 里是 { error }，也可能整个响应带 error。
     */
    fun uploadBlob(sessionPath: String, name: String, mimeType: String, bytes: ByteArray): UploadedFile {
        if (bytes.isEmpty()) throw IOException("空文件")
        val blob = JSONObject()
            .put("name", name)
            .put("base64Data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            .put("mimeType", mimeType)
        val body = JSONObject()
            .put("sessionPath", sessionPath)
            .put("blobs", JSONArray().put(blob))
        val res = JSONObject(call("POST", "$base/api/upload-blob", body.toString()))
        res.str("error")?.let { throw IOException("upload-blob: $it") }
        val first = res.optJSONArray("uploads")?.optJSONObject(0) ?: throw IOException("upload-blob 没有返回 uploads")
        first.str("error")?.let { throw IOException(it) }
        val fileId = first.str("fileId") ?: throw IOException("upload-blob 没有返回 fileId")
        return UploadedFile(
            fileId = fileId,
            label = first.str("label") ?: first.str("name") ?: name,
            sessionId = first.str("sessionId"),
            sessionPath = first.str("sessionPath") ?: sessionPath,
        )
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
        onFrame: (WsFrame) -> Unit,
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
                    onFrame(parseFrame(text))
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

    /**
     * 断线重连后续流（resume_stream，1.5.118-beta 实测）：服务端回 stream_resume，
     * 补发 sinceSeq 之后的事件（seq > sinceSeq）然后继续实时推送。streamId 可空；
     * streamId 对不上时服务端会 reset=true 从头重发。
     */
    fun sendResumeStream(
        ws: WebSocket,
        sessionPath: String,
        sessionId: String?,
        streamId: String?,
        sinceSeq: Long,
    ): Boolean {
        val o = JSONObject()
            .put("type", "resume_stream")
            .put("sessionPath", sessionPath)
        if (!sessionId.isNullOrEmpty()) o.put("sessionId", sessionId)
        if (!streamId.isNullOrEmpty()) o.put("streamId", streamId)
        if (sinceSeq > 0) o.put("sinceSeq", sinceSeq)
        return ws.send(o.toString())
    }

    /** 发一轮对话。sessionId 与 sessionPath 都带（服务端解析身份时两者任认其一，实测缺了会报 session identity required）。 */
    fun sendPrompt(
        ws: WebSocket,
        sessionPath: String,
        sessionId: String,
        text: String,
        clientMessageId: String? = null,
        fileRefs: List<UploadedFile> = emptyList(),
    ): Boolean = ws.send(promptJson(sessionPath, sessionId, text, clientMessageId, fileRefs))

    /** POST /api/confirm/:confirmId：解决一条审批（confirmed / rejected）。 */
    fun resolveConfirmation(confirmId: String, confirmed: Boolean) {
        val body = JSONObject().put("action", if (confirmed) "confirmed" else "rejected").toString()
        call("POST", "$base/api/confirm/${enc(confirmId)}", body)
    }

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
        val rb = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token")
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

    private class MemoryCookieJar : CookieJar {
        // 只面向本机 server 设计：按名字存，不做 domain/path 过滤；cookie 不分端口。
        // 内容是 exchangeWebSession() 换来的 hana_session，给 WebView 的 CookieManager 同步。
        private val store = java.util.concurrent.ConcurrentHashMap<String, Cookie>()

        fun snapshot(): List<Pair<String, String>> {
            val now = System.currentTimeMillis()
            store.values.removeAll { it.expiresAt < now }
            return store.values.map { it.name to it.value }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) store[c.name] = c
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

        private fun longOrNull(o: JSONObject, key: String): Long? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.opt(key)) {
                is Number -> v.toLong()
                is String -> v.toLongOrNull()
                else -> null
            }
        }

        private fun boolOrNull(o: JSONObject, key: String): Boolean? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.opt(key)) {
                is Boolean -> v
                else -> null
            }
        }

        internal fun promptJson(
            sessionPath: String,
            sessionId: String,
            text: String,
            clientMessageId: String? = null,
            fileRefs: List<UploadedFile> = emptyList(),
        ): String {
            val o = JSONObject()
                .put("type", "prompt")
                .put("sessionPath", sessionPath)
                .put("sessionId", sessionId)
                .put("text", text)
            if (!clientMessageId.isNullOrEmpty()) o.put("clientMessageId", clientMessageId)
            if (fileRefs.isNotEmpty()) {
                val arr = JSONArray()
                for (f in fileRefs) {
                    arr.put(
                        JSONObject()
                            .put("fileId", f.fileId)
                            .put("sessionId", f.sessionId ?: sessionId)
                            .put("sessionPath", f.sessionPath ?: sessionPath)
                            .put("label", f.label)
                            .put("kind", "attachment")
                    )
                }
                o.put("sessionFileRefs", arr)
            }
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

        fun parseFrame(raw: String): WsFrame {
            val o = try { JSONObject(raw) } catch (_: Throwable) { return WsFrame(HanaEvent.Other("invalid", raw), null, null, null) }
            val seq = if (o.has("seq") && !o.isNull("seq")) o.optLong("seq") else null
            return WsFrame(parseEventObject(o), seq, o.str("streamId"), o.str("sessionPath"))
        }

        fun parseEvent(raw: String): HanaEvent = parseFrame(raw).event

        fun parseEventObject(o: JSONObject): HanaEvent {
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
                    val names = ArrayList<String>()
                    msg?.optJSONArray("attachments")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val a = arr.optJSONObject(i) ?: continue
                            val nm = a.str("name") ?: a.str("label")
                            if (!nm.isNullOrBlank()) names.add(nm)
                        }
                    }
                    HanaEvent.UserMessage(
                        sessionPath = sessionPath,
                        sessionId = sessionId,
                        streamId = streamId,
                        inputId = o.str("inputId"),
                        clientMessageId = o.str("clientMessageId"),
                        text = msg?.str("text") ?: "",
                        timestamp = msg?.optLong("timestamp", 0) ?: 0,
                        attachmentNames = names,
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
                "stream_resume" -> {
                    val evs = ArrayList<ResumedEvent>()
                    o.optJSONArray("events")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val inner = item.optJSONObject("event") ?: continue
                            // 重放里是服务端存的原始事件，没有广播时加的信封字段（实测 1.5.118：
                            // {"seq":236,"event":{"type":"text_delta","delta":"\n"}}）。
                            // 这里补上外层 sessionPath / sessionId / streamId / seq，否则
                            // ChatController 按 sessionPath 过滤会把补发的事件全丢掉。
                            val copy = JSONObject(inner.toString())
                            if (copy.str("sessionPath") == null && sessionPath != null) copy.put("sessionPath", sessionPath)
                            if (copy.str("sessionId") == null && sessionId != null) copy.put("sessionId", sessionId)
                            if (copy.str("streamId") == null && streamId != null) copy.put("streamId", streamId)
                            if (!copy.has("seq")) copy.put("seq", item.optLong("seq", 0))
                            val ts = if (item.has("ts") && !item.isNull("ts")) item.optDouble("ts") else null
                            evs.add(ResumedEvent(seq = item.optLong("seq", 0), event = parseEventObject(copy), ts = ts))
                        }
                    }
                    HanaEvent.StreamResume(
                        sessionPath = sessionPath,
                        sessionId = sessionId,
                        streamId = streamId,
                        sinceSeq = o.optLong("sinceSeq", 0),
                        nextSeq = o.optLong("nextSeq", 0),
                        reset = o.optBoolean("reset", false),
                        truncated = o.optBoolean("truncated", false),
                        isStreaming = o.optBoolean("isStreaming", false),
                        runtimeIsStreaming = if (o.has("runtimeIsStreaming") && !o.isNull("runtimeIsStreaming")) o.optBoolean("runtimeIsStreaming") else null,
                        events = evs,
                    )
                }
                "content_block" -> {
                    val b = o.optJSONObject("block")
                    if (b != null && b.str("type") == "session_confirmation") {
                        val subj = b.optJSONObject("subject")
                        val act = b.optJSONObject("actions")
                        HanaEvent.SessionConfirmation(
                            sessionPath = sessionPath,
                            confirmId = b.str("confirmId").orEmpty(),
                            kind = b.str("kind").orEmpty(),
                            title = b.str("title").orEmpty(),
                            body = b.str("body").orEmpty(),
                            subjectLabel = subj?.str("label").orEmpty(),
                            subjectDetail = subj?.str("detail").orEmpty(),
                            severity = b.str("severity").orEmpty(),
                            confirmLabel = act?.str("confirmLabel")?.takeIf { it.isNotBlank() } ?: "同意",
                            rejectLabel = act?.str("rejectLabel")?.takeIf { it.isNotBlank() } ?: "拒绝",
                        )
                    } else {
                        HanaEvent.Other(type, o.toString())
                    }
                }
                "confirmation_resolved" -> HanaEvent.ConfirmationResolved(
                    sessionPath = sessionPath,
                    confirmId = o.str("confirmId").orEmpty(),
                    action = o.str("action").orEmpty(),
                )
                "error" -> HanaEvent.ErrorEvent(
                    code = o.str("code"),
                    message = o.str("message") ?: o.str("error"),
                    clientMessageId = o.str("clientMessageId"),
                    sessionPath = sessionPath,
                )
                else -> HanaEvent.Other(type, o.toString())
            }
        }
    }
}
