package com.hanago.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hanago.app.data.AgentBrief
import com.hanago.app.data.AgentProfile
import com.hanago.app.data.HanaClient
import com.hanago.app.data.ModelOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 设置 → 我与助手 → 助手（桌面版「助手」页的手机原生版，docs/design/settings.md）。
 *
 * 从上到下：助手选择横条 → 身份（名字 / 助手模型 / 思考强度 / 身份简介 / AGENTS.md）→
 * 记忆（启动记忆开关、编译后的记忆、指定记忆、清除）→ 经验 → 工具调用模式。
 * 所有引擎调用都是阻塞的，统一丢 [Dispatchers.IO]；开关与下拉先乐观更新，失败再回滚并显示错误。
 */

// 思考强度是全局偏好（PUT /api/config 的 thinking_level），不是每个助手各存一份。
private val AGENT_THINKING_LABELS = listOf(
    "off" to "关闭",
    "low" to "低",
    "medium" to "中",
    "high" to "高",
    "max" to "最高",
)

// 工具调用模式四档（值 / 名字 / 一句解释）。
private val AGENT_TOOL_MODES = listOf(
    Triple("minimal", "极简", "只留最基础的工具"),
    Triple("light", "轻量", "常用工具够用，其余先收起来"),
    Triple("standard", "常规", "大多数工具都可用"),
    Triple("full", "全量", "所有工具都开放"),
)

@Composable
internal fun AgentDetail(client: HanaClient) {
    // ---- 助手列表（顶部横条）----
    var agents by remember { mutableStateOf<List<AgentBrief>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var selectedId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(attempt) {
        loading = true
        loadError = null
        val outcome = withContext(Dispatchers.IO) { runCatching { client.listAgentsForSettings() } }
        loading = false
        outcome.fold(
            onSuccess = { list ->
                agents = list
                // 选中的助手不在列表里（第一次进来 / 被删了）就退到第一个
                if (selectedId == null || list.none { it.id == selectedId }) selectedId = list.firstOrNull()?.id
            },
            onFailure = { loadError = it.message ?: "读取助手列表失败" },
        )
    }

    Column {
        when {
            loading -> Text("加载中…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
            loadError != null -> Column {
                Text(loadError ?: "", fontSize = 12.5.sp, color = HanaTheme.Danger)
                Spacer(Modifier.height(10.dp))
                HanaOutlinedButton("重试", onClick = { attempt++ })
            }
            agents.isEmpty() -> Text("还没有助手", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
            else -> {
                AgentChooserRow(agents = agents, selectedId = selectedId, onSelect = { selectedId = it })
                Spacer(Modifier.height(16.dp))
                // 换助手时整块重建：输入框草稿和各区块的反馈都从干净状态开始
                key(selectedId) {
                    val id = selectedId
                    if (id == null) {
                        Text("还没有助手", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
                    } else {
                        AgentDetailContent(
                            client = client,
                            agentId = id,
                            // 改名重存后，顶部横条上的名字也跟着变
                            onNameSaved = { newName ->
                                agents = agents.map { if (it.id == id) it.copy(name = newName) else it }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 顶部横向滚动的助手选择条：圆形首字头像 + 名字，选中的用 Accent 描边。 */
@Composable
private fun AgentChooserRow(agents: List<AgentBrief>, selectedId: String?, onSelect: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        agents.forEach { a ->
            val chosen = a.id == selectedId
            Column(
                Modifier
                    .clip(HanaRadius)
                    .hanaClickable { if (!chosen) onSelect(a.id) }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // 没有取头像的接口（AgentBrief.hasAvatar 只说有没有），统一用名字首字的圆底占位
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
                        .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        agentAvatarChar(a.name),
                        fontSize = 16.sp,
                        color = if (chosen) HanaTheme.Accent else HanaTheme.TextLight,
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    a.name,
                    fontSize = 11.2.sp,
                    color = if (chosen) HanaTheme.Accent else HanaTheme.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 64.dp),
                )
            }
        }
    }
}

/** 头像占位用的首字：按码点取一个字符，别把 emoji 劈成半个。 */
private fun agentAvatarChar(name: String): String {
    val t = name.trim()
    if (t.isEmpty()) return "?"
    val end = t.offsetByCodePoints(0, 1)
    return t.substring(0, end)
}

// ---- 单个助手的数据与编辑 ----

/** 进页一次性拉下来的那一包（profile 决定后面几个请求做不做）。 */
private data class AgentSettingsBundle(
    val profile: AgentProfile,
    val identity: String,
    val agentsMd: String,
    val compiled: String,
    val pinned: List<String>,
    val thinking: String,
    val models: List<ModelOption>,
    val experience: String,
)

private fun loadAgentSettings(client: HanaClient, agentId: String): AgentSettingsBundle {
    val profile = client.getAgentProfile(agentId)
    // 经验在关闭状态下服务端回 403，关着就别请求（也不让一个 403 拖垮整页加载）
    val experience = if (profile.experienceEnabled) {
        runCatching { client.getAgentExperience(agentId) }.getOrDefault("")
    } else {
        ""
    }
    return AgentSettingsBundle(
        profile = profile,
        identity = client.getAgentIdentity(agentId),
        agentsMd = client.getAgentsMd(agentId),
        compiled = client.getCompiledMemories(agentId),
        pinned = client.getPinnedMemories(agentId),
        // 只要 thinking_level：不去碰 user-profile（那个可能挂，而且本页用它）
        thinking = client.getThinkingLevel(),
        models = client.listModelOptions(),
        experience = experience,
    )
}

@Composable
private fun AgentDetailContent(
    client: HanaClient,
    agentId: String,
    onNameSaved: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }

    var profile by remember { mutableStateOf<AgentProfile?>(null) }
    var nameText by remember { mutableStateOf("") }
    var identityText by remember { mutableStateOf("") }
    var agentsMdText by remember { mutableStateOf("") }
    var modelProvider by remember { mutableStateOf("") }
    var modelId by remember { mutableStateOf("") }
    var modelOptions by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var thinking by remember { mutableStateOf("medium") }
    var memoryOn by remember { mutableStateOf(true) }
    var compiled by remember { mutableStateOf("") }
    var pins by remember { mutableStateOf<List<String>>(emptyList()) }
    var pinInput by remember { mutableStateOf("") }
    var clearConfirm by remember { mutableStateOf(false) }
    var experienceOn by remember { mutableStateOf(false) }
    var experienceText by remember { mutableStateOf("") }
    // 刚打开开关时拉正文失败的消息（非 null 时正文区当空且只读，不拿空草稿覆盖服务端）
    var experienceLoadError by remember { mutableStateOf<String?>(null) }
    var toolMode by remember { mutableStateOf("light") }

    // 写操作（下拉 / 开关 / 记忆）一次只跑一个（防连点、防两处状态打架）；文本框自动保存不走 busy，
    // 否则保存中会把输入框置灰、打断继续输入
    var busy by remember { mutableStateOf(false) }
    // 各文本框「上次成功保存的值」：加载完和保存成功后更新，用它判断这次改动要不要发请求
    //（初始加载把值写进来的那一次不会当成编辑）；保存结果统一用底部 SettingsNotice 提示
    var savedName by remember { mutableStateOf("") }
    var savedIdentity by remember { mutableStateOf("") }
    var savedAgentsMd by remember { mutableStateOf("") }
    var savedExperience by remember { mutableStateOf("") }

    LaunchedEffect(attempt) {
        loading = true
        loadError = null
        val outcome = withContext(Dispatchers.IO) { runCatching { loadAgentSettings(client, agentId) } }
        loading = false
        outcome.fold(
            onSuccess = { b ->
                profile = b.profile
                nameText = b.profile.name
                savedName = b.profile.name.trim()
                identityText = b.identity
                savedIdentity = b.identity
                agentsMdText = b.agentsMd
                savedAgentsMd = b.agentsMd
                modelProvider = b.profile.modelProvider
                modelId = b.profile.modelId
                modelOptions = b.models
                thinking = b.thinking
                memoryOn = b.profile.memoryEnabled
                compiled = b.compiled
                pins = b.pinned
                experienceOn = b.profile.experienceEnabled
                experienceText = b.experience
                savedExperience = b.experience
                experienceLoadError = null
                toolMode = b.profile.toolCallMode
            },
            onFailure = {
                profile = null
                loadError = it.message ?: "读取助手设置失败"
            },
        )
    }

    // ---- 离场补存 ----
    // 换条目 / 关设置 / 切助手（外层 key(selectedId) 整块重建）都会把这里的防抖 LaunchedEffect 取消，
    // 最后不到 1 秒的编辑就静默丢了。所以另起一个不受组合生命周期约束的作用域，离场时把没落盘的草稿立刻存一次。
    // onDispose 闭包只建一次，读「最新」的草稿与已保存值得走 rememberUpdatedState，不能直接捕旧局部变量。
    val flushScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    val nameNow by rememberUpdatedState(nameText)
    val savedNameNow by rememberUpdatedState(savedName)
    val identityNow by rememberUpdatedState(identityText)
    val savedIdentityNow by rememberUpdatedState(savedIdentity)
    val agentsMdNow by rememberUpdatedState(agentsMdText)
    val savedAgentsMdNow by rememberUpdatedState(savedAgentsMd)
    val experienceNow by rememberUpdatedState(experienceText)
    val savedExperienceNow by rememberUpdatedState(savedExperience)
    val experienceOnNow by rememberUpdatedState(experienceOn)
    DisposableEffect(Unit) {
        onDispose {
            val pendingName = nameNow.trim()
            if (pendingName.isNotEmpty() && pendingName != savedNameNow) {
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching {
                            client.updateAgentConfig(
                                agentId,
                                JSONObject().put("agent", JSONObject().put("name", pendingName)),
                            )
                        }.exceptionOrNull()?.message
                    }
                    if (err == null) {
                        // 顶部横条的助手名存在父级里：切助手时父级还在，得把新名字报上去
                        onNameSaved(pendingName)
                        SettingsNotice.saved()
                    } else {
                        SettingsNotice.failed(err)
                    }
                }
            }
            val identityDraft = identityNow
            if (identityDraft != savedIdentityNow) {
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { client.saveAgentIdentity(agentId, identityDraft) }.exceptionOrNull()?.message
                    }
                    if (err == null) SettingsNotice.saved() else SettingsNotice.failed(err)
                }
            }
            val agentsMdDraft = agentsMdNow
            if (agentsMdDraft != savedAgentsMdNow) {
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { client.saveAgentsMd(agentId, agentsMdDraft) }.exceptionOrNull()?.message
                    }
                    if (err == null) SettingsNotice.saved() else SettingsNotice.failed(err)
                }
            }
            // 经验：关着不存；没有 `# 分类名` 行也不存（服务端会清空所有经验）
            val experienceDraft = experienceNow
            if (experienceOnNow && experienceDraft != savedExperienceNow && hasExperienceHeading(experienceDraft)) {
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { client.saveAgentExperience(agentId, experienceDraft) }.exceptionOrNull()?.message
                    }
                    if (err == null) SettingsNotice.saved() else SettingsNotice.failed(err)
                }
            }
        }
    }

    // ---- 文本框自动保存：停手 1 秒 ----
    // 键是字段值：继续输入会取消上一个还在等待的保存（防抖）；与「上次成功保存的值」相同就不发请求。
    // savedX 也进键：某次 PUT 成功把基准值改了，而草稿此时已被改回旧值（不等于新基准）时，
    // 效应会重跑并再存一次（不然这一次「改回去」就再也不发了）。
    LaunchedEffect(nameText, savedName) {
        val next = nameText.trim()
        if (next.isEmpty() || next == savedName) return@LaunchedEffect
        delay(1000)
        val err = withContext(Dispatchers.IO) {
            runCatching {
                client.updateAgentConfig(agentId, JSONObject().put("agent", JSONObject().put("name", next)))
            }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedName = next
            profile = profile?.copy(name = next)
            onNameSaved(next)
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    LaunchedEffect(identityText, savedIdentity) {
        if (identityText == savedIdentity) return@LaunchedEffect
        delay(1000)
        val draft = identityText
        val err = withContext(Dispatchers.IO) {
            runCatching { client.saveAgentIdentity(agentId, draft) }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedIdentity = draft
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    LaunchedEffect(agentsMdText, savedAgentsMd) {
        if (agentsMdText == savedAgentsMd) return@LaunchedEffect
        delay(1000)
        val draft = agentsMdText
        val err = withContext(Dispatchers.IO) {
            runCatching { client.saveAgentsMd(agentId, draft) }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedAgentsMd = draft
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    // 经验正文只在启用时可编辑；关着不存。
    // 服务端按 `# 分类名` 分节，没有 `# ` 行时 PUT 上去会把所有经验删光：这种草稿直接拦下不存
    LaunchedEffect(experienceText, experienceOn, savedExperience) {
        if (!experienceOn || experienceText == savedExperience) return@LaunchedEffect
        if (!hasExperienceHeading(experienceText)) return@LaunchedEffect
        delay(1000)
        val draft = experienceText
        val err = withContext(Dispatchers.IO) {
            runCatching { client.saveAgentExperience(agentId, draft) }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedExperience = draft
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    // 清除记忆的确认态不是永久有效的：举起后 5 秒自动复位（切助手时整块重建也会复位）
    LaunchedEffect(clearConfirm) {
        if (clearConfirm) {
            delay(5000)
            clearConfirm = false
        }
    }

    when {
        loading -> Text("加载中…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
        loadError != null -> Column {
            Text(loadError ?: "", fontSize = 12.5.sp, color = HanaTheme.Danger)
            Spacer(Modifier.height(10.dp))
            HanaOutlinedButton("重试", onClick = { attempt++ })
        }
        else -> {
            val p = profile
            if (p == null) {
                Text("读不到这个助手的设置", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
            } else {
                Column {
                    // ---- 身份 ----
                    AgentSectionTitle("助手")
                    Spacer(Modifier.height(6.dp))
                    AgentCard {
                        HanaTextField(
                            value = nameText,
                            onValueChange = { nameText = it },
                            label = "名字",
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        // 空名字不存也不再默不作声：给一行小字（不拦输入）
                        if (nameText.isBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text("名字不能为空，不会保存", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        }
                        Spacer(Modifier.height(12.dp))
                        AgentDropdown(
                            label = "助手模型",
                            currentText = currentModelLabel(modelProvider, modelId),
                            placeholder = "未设置",
                            options = modelOptions.map {
                                AgentDropdownOption(
                                    key = modelOptionKey(it.provider, it.id),
                                    title = it.name,
                                    subtitle = listOf(it.provider, it.id).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                )
                            },
                            selectedKey = if (modelId.isBlank()) null else modelOptionKey(modelProvider, modelId),
                            enabled = !busy && modelOptions.isNotEmpty(),
                            onSelect = { key ->
                                val o = modelOptions.firstOrNull { modelOptionKey(it.provider, it.id) == key }
                                if (o != null && !busy) {
                                    val prevProvider = modelProvider
                                    val prevId = modelId
                                    if (o.provider != prevProvider || o.id != prevId) {
                                        modelProvider = o.provider
                                        modelId = o.id
                                        busy = true
                                        scope.launch {
                                            val outcome = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    client.updateAgentConfig(
                                                        agentId,
                                                        JSONObject().put(
                                                            "models",
                                                            JSONObject().put(
                                                                "chat",
                                                                JSONObject().put("provider", o.provider).put("id", o.id),
                                                            ),
                                                        ),
                                                    )
                                                }
                                            }
                                            busy = false
                                            outcome.fold(
                                                onSuccess = { SettingsNotice.saved() },
                                                onFailure = {
                                                    modelProvider = prevProvider
                                                    modelId = prevId
                                                    SettingsNotice.failed(it.message ?: "切换模型失败")
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                        if (modelOptions.isEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text("先去「模型与服务商」里配好供应商", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        }
                        Spacer(Modifier.height(12.dp))
                        AgentDropdown(
                            label = "思考强度",
                            currentText = thinkingLabel(thinking),
                            placeholder = "未设置",
                            options = AGENT_THINKING_LABELS.map { AgentDropdownOption(key = it.first, title = it.second) },
                            selectedKey = thinking,
                            enabled = !busy,
                            onSelect = { key ->
                                if (!busy && key != thinking) {
                                    val prev = thinking
                                    thinking = key
                                    busy = true
                                    scope.launch {
                                        val outcome = withContext(Dispatchers.IO) {
                                            runCatching { client.saveThinkingLevel(key) }
                                        }
                                        busy = false
                                        outcome.fold(
                                            onSuccess = { SettingsNotice.saved() },
                                            onFailure = {
                                                thinking = prev
                                                SettingsNotice.failed(it.message ?: "保存思考强度失败")
                                            },
                                        )
                                    }
                                }
                            },
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("全局偏好，所有助手共用这一档", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        Spacer(Modifier.height(12.dp))
                        AgentMultilineField(
                            value = identityText,
                            onValueChange = { identityText = it },
                            label = "身份简介",
                            enabled = !busy,
                        )
                        Spacer(Modifier.height(12.dp))
                        AgentMultilineField(
                            value = agentsMdText,
                            onValueChange = { agentsMdText = it },
                            label = "AGENTS.md",
                            enabled = !busy,
                        )
                    }

                    // ---- 记忆 ----
                    AgentSectionTitle("记忆")
                    Spacer(Modifier.height(6.dp))
                    AgentCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("启动记忆", fontSize = 13.1.sp, color = HanaTheme.Text, modifier = Modifier.weight(1f))
                            Spacer(Modifier.width(10.dp))
                            // 桌面版这里还有一个「想做的事」开关：引擎里对应的字段名没确认，不画不落地的假开关
                            HanaToggle(
                                checked = memoryOn,
                                enabled = !busy,
                                onCheckedChange = { v ->
                                    if (!busy && v != memoryOn) {
                                        val prev = memoryOn
                                        memoryOn = v
                                        busy = true
                                        scope.launch {
                                            val outcome = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    client.updateAgentConfig(
                                                        agentId,
                                                        JSONObject().put("memory", JSONObject().put("enabled", v)),
                                                    )
                                                }
                                            }
                                            busy = false
                                            outcome.fold(
                                                onSuccess = { SettingsNotice.saved() },
                                                onFailure = {
                                                    memoryOn = prev
                                                    SettingsNotice.failed(it.message ?: "切换启动记忆失败")
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        HanaHairline(color = HanaTheme.OverlaySubtle)
                        Spacer(Modifier.height(10.dp))
                        Text("记忆", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                        Spacer(Modifier.height(6.dp))
                        if (compiled.isBlank()) {
                            Text("还没有记忆", fontSize = 12.5.sp, lineHeight = 19.sp, color = HanaTheme.TextMuted)
                        } else {
                            Text(compiled, fontSize = 12.5.sp, lineHeight = 19.sp, color = HanaTheme.TextLight)
                        }
                        Spacer(Modifier.height(14.dp))
                        Text("指定记忆", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                        Spacer(Modifier.height(6.dp))
                        if (pins.isEmpty()) {
                            Text("还没有指定记忆", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                pins.forEach { pin ->
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(HanaRadius)
                                            .background(HanaTheme.Bg)
                                            .border(1.dp, HanaTheme.Border, HanaRadius)
                                            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            pin,
                                            fontSize = 12.5.sp,
                                            lineHeight = 19.sp,
                                            color = HanaTheme.TextLight,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            "×",
                                            fontSize = 16.sp,
                                            color = HanaTheme.TextMuted,
                                            modifier = Modifier
                                                .clip(HanaRadius)
                                                .hanaClickable(enabled = !busy) {
                                                    if (!busy) {
                                                        val target = pin
                                                        busy = true
                                                        scope.launch {
                                                            val outcome = withContext(Dispatchers.IO) {
                                                                runCatching {
                                                                    // 服务端是整表替换：先取最新，删掉第一条相等的内容再写回去
                                                                    val existing = client.getPinnedMemories(agentId)
                                                                    val next = existing.toMutableList().also { it.remove(target) }
                                                                    client.savePinnedMemories(agentId, next)
                                                                    client.getPinnedMemories(agentId)
                                                                }
                                                            }
                                                            busy = false
                                                            outcome.fold(
                                                                onSuccess = {
                                                                    pins = it
                                                                    SettingsNotice.saved()
                                                                },
                                                                onFailure = { SettingsNotice.failed(it.message ?: "移除失败") },
                                                            )
                                                        }
                                                    }
                                                }
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HanaTextField(
                                value = pinInput,
                                onValueChange = { pinInput = it },
                                placeholder = "写一条要一直记住的事",
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            )
                            HanaSmallButton(
                                text = "添加",
                                enabled = !busy && pinInput.isNotBlank(),
                                onClick = {
                                    val text = pinInput.trim()
                                    if (!busy && text.isNotEmpty()) {
                                        busy = true
                                        scope.launch {
                                            val outcome = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    // 服务端是整表替换：先取现有，追一条再写回去
                                                    val existing = client.getPinnedMemories(agentId)
                                                    client.savePinnedMemories(agentId, existing + text)
                                                    client.getPinnedMemories(agentId)
                                                }
                                            }
                                            busy = false
                                            outcome.fold(
                                                onSuccess = {
                                                    pins = it
                                                    pinInput = ""
                                                    SettingsNotice.saved()
                                                },
                                                onFailure = { SettingsNotice.failed(it.message ?: "添加失败") },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            AgentDangerButton(
                                text = if (clearConfirm) "再点一次确认清除" else "清除记忆",
                                enabled = !busy,
                                onClick = {
                                    if (!busy) {
                                        if (!clearConfirm) {
                                            // 第一次点只是举起确认态，不碰引擎
                                            clearConfirm = true
                                        } else {
                                            busy = true
                                            scope.launch {
                                                val outcome = withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        client.clearMemories(agentId)
                                                        client.getCompiledMemories(agentId)
                                                    }
                                                }
                                                busy = false
                                                clearConfirm = false
                                                outcome.fold(
                                                    onSuccess = {
                                                        compiled = it
                                                        SettingsNotice.saved()
                                                    },
                                                    onFailure = { SettingsNotice.failed(it.message ?: "清除记忆失败") },
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            if (clearConfirm) {
                                HanaSmallButton(text = "取消", enabled = !busy, onClick = { clearConfirm = false })
                            }
                        }
                    }

                    // ---- 经验 ----
                    AgentSectionTitle("经验")
                    Spacer(Modifier.height(6.dp))
                    AgentCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("启用经验", fontSize = 13.1.sp, color = HanaTheme.Text, modifier = Modifier.weight(1f))
                            Spacer(Modifier.width(10.dp))
                            HanaToggle(
                                checked = experienceOn,
                                enabled = !busy,
                                onCheckedChange = { v ->
                                    if (!busy && v != experienceOn) {
                                        val prev = experienceOn
                                        experienceOn = v
                                        busy = true
                                        scope.launch {
                                            // 先只写开关：这一步成功就保留新状态（服务端确实已经开了 / 关了），
                                            // 别让后面拉正文失败把开关回滚成旧值
                                            val switchErr = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    client.updateAgentConfig(
                                                        agentId,
                                                        JSONObject().put("experience", JSONObject().put("enabled", v)),
                                                    )
                                                }.exceptionOrNull()?.message
                                            }
                                            if (switchErr != null) {
                                                experienceOn = prev
                                                busy = false
                                                SettingsNotice.failed(switchErr)
                                                return@launch
                                            }
                                            SettingsNotice.saved()
                                            if (!v) {
                                                // 关掉：没有要拉的正文，清掉上次拉正文失败留下的标记
                                                experienceLoadError = null
                                                busy = false
                                                return@launch
                                            }
                                            // 刚打开就把经验正文拉下来（关着的时候服务端 403）。
                                            // 这一步失败只算「正文读不到」，不回滚已经打开的开关
                                            val fetched = withContext(Dispatchers.IO) {
                                                runCatching { client.getAgentExperience(agentId) }
                                            }
                                            busy = false
                                            fetched.fold(
                                                onSuccess = { text ->
                                                    experienceText = text
                                                    // 刚拉下来的正文就是服务端存着的，别当成一次编辑再存回去
                                                    savedExperience = text
                                                    experienceLoadError = null
                                                },
                                                onFailure = { e ->
                                                    val msg = e.message ?: "读不到经验正文"
                                                    // 正文当空：草稿与比较基准一起清，免得拿旧文本又发一次 PUT
                                                    experienceText = ""
                                                    savedExperience = ""
                                                    experienceLoadError = msg
                                                    SettingsNotice.failed(msg)
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        if (experienceOn) {
                            val expErr = experienceLoadError
                            AgentMultilineField(
                                value = experienceText,
                                onValueChange = { experienceText = it },
                                // 拉正文失败时正文当空且只读：不能拿空草稿覆盖服务端存着的经验
                                enabled = !busy && expErr == null,
                                placeholder = "按 `# 分类名` 分节，每节下面是正文",
                            )
                            if (expErr != null) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "读不到经验正文，暂时不能改它（关掉再打开可重试）：$expErr",
                                    fontSize = 11.2.sp,
                                    color = HanaTheme.Danger,
                                )
                            } else if (experienceMissingHeading(experienceText)) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "没有 `# 分类名` 行，不会保存（那会清空所有经验）",
                                    fontSize = 11.2.sp,
                                    color = HanaTheme.Danger,
                                )
                            }
                        } else {
                            Text("启用后可查看和编辑经验", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        }
                    }

                    // ---- 工具调用模式 ----
                    AgentSectionTitle("工具调用模式")
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AGENT_TOOL_MODES.forEach { mode ->
                            val value = mode.first
                            val chosen = toolMode == value
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(HanaRadius)
                                    .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
                                    .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                                    .hanaClickable(enabled = !busy) {
                                        if (!busy && value != toolMode) {
                                            val prev = toolMode
                                            toolMode = value
                                            busy = true
                                            scope.launch {
                                                val outcome = withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        client.updateAgentConfig(
                                                            agentId,
                                                            JSONObject().put("tool_call_mode", value),
                                                        )
                                                    }
                                                }
                                                busy = false
                                                outcome.fold(
                                                    onSuccess = { SettingsNotice.saved() },
                                                    onFailure = {
                                                        toolMode = prev
                                                        SettingsNotice.failed(it.message ?: "切换工具调用模式失败")
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        mode.second,
                                        fontSize = 13.1.sp,
                                        color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(mode.third, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                                }
                                if (chosen) Text("✓", fontSize = 13.sp, color = HanaTheme.Accent)
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
    }
}

// ---- 本页用的小组件 ----

/** 小节标题：12.5sp TextMuted（照设置页别处的写法）。 */
@Composable
private fun AgentSectionTitle(text: String) {
    Text(text, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
}

/** 设置页统一的卡片外壳：bg-card + 1px border + 圆角。 */
@Composable
private fun AgentCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Border, HanaRadius)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        content = content,
    )
}

/** 下拉的一项：key 用来判断选中，title 主文案，subtitle 可选副文案。 */
private data class AgentDropdownOption(
    val key: String,
    val title: String,
    val subtitle: String? = null,
)

/**
 * 下拉字段：收起时是一行带 ▾ 的框（和 [HanaTextField] 同样的框线 / 内边距），
 * 点开是 [DropdownMenu] 浮层（宽度跟锚点框一致），不动页面布局；
 * 选中行 AccentLight 底 + Accent 描边 + ✓（与外观页主题三选一同款）。
 * 禁用（enabled=false）或没有选项时点不开。
 */
@Composable
private fun AgentDropdown(
    label: String,
    currentText: String,
    placeholder: String,
    options: List<AgentDropdownOption>,
    selectedKey: String?,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var anchorWidthPx by remember { mutableStateOf(0) }
    val anchorWidth = with(LocalDensity.current) { anchorWidthPx.toDp() }
    val openable = enabled && options.isNotEmpty()
    // 变成不可开（busy 置位 / 选项被清空）时把菜单收起来
    LaunchedEffect(openable) {
        if (!openable) expanded = false
    }
    Column(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { anchorWidthPx = it.width }
                    .clip(HanaRadius)
                    .background(HanaTheme.BgCard)
                    .border(1.dp, if (expanded && enabled) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                    .hanaClickable(enabled = openable) { expanded = !expanded }
                    .padding(horizontal = 12.8.dp, vertical = 8.8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    currentText.ifBlank { placeholder },
                    fontSize = 14.4.sp,
                    color = if (currentText.isBlank()) HanaTheme.TextMuted.copy(alpha = 0.55f) else HanaTheme.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(if (expanded) "▴" else "▾", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            }
            DropdownMenu(
                expanded = expanded && openable,
                onDismissRequest = { expanded = false },
                modifier = if (anchorWidthPx > 0) Modifier.width(anchorWidth) else Modifier,
                shape = HanaRadius,
                // 弹窗是独立窗口，不能像页内那样叠在 Bg 上做半透明：液态玻璃下也取不透明卡片色
                containerColor = HanaTheme.BgCard.copy(alpha = 1f),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                border = BorderStroke(1.dp, HanaTheme.Border),
            ) {
                Column(
                    Modifier.padding(horizontal = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    options.forEach { opt ->
                        val chosen = opt.key == selectedKey
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(HanaRadius)
                                .background(if (chosen) HanaTheme.AccentLight else Color.Transparent)
                                .border(
                                    1.dp,
                                    if (chosen) HanaTheme.Accent else Color.Transparent,
                                    HanaRadius,
                                )
                                .hanaClickable(enabled = enabled) {
                                    expanded = false
                                    onSelect(opt.key)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    opt.title,
                                    fontSize = 13.1.sp,
                                    color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                opt.subtitle?.takeIf { it.isNotBlank() }?.let {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        it,
                                        fontSize = 11.2.sp,
                                        color = HanaTheme.TextMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (chosen) Text("✓", fontSize = 13.sp, color = HanaTheme.Accent)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 多行输入框（[HanaTextField] 只有单行）：框线、内边距、字号都照 HanaTextField 来，
 * 最少 [minHeight] 高，随内容往下长（外层页面本来就能滚）。
 */
@Composable
private fun AgentMultilineField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    enabled: Boolean = true,
    minHeight: Dp = 96.dp,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.fillMaxWidth()) {
        if (label != null) {
            Text(label, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            Spacer(Modifier.height(6.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = false,
            textStyle = TextStyle(
                color = if (enabled) HanaTheme.Text else HanaTheme.TextMuted,
                fontSize = 14.4.sp,
                lineHeight = 20.sp,
            ),
            cursorBrush = SolidColor(HanaTheme.Accent),
            interactionSource = source,
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = minHeight)
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard.copy(alpha = if (enabled) 1f else 0.5f))
                        .border(1.dp, if (focused) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 12.8.dp, vertical = 8.8.dp),
                ) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(
                            placeholder,
                            fontSize = 14.4.sp,
                            lineHeight = 20.sp,
                            color = HanaTheme.TextMuted.copy(alpha = 0.55f),
                            fontStyle = FontStyle.Italic,
                        )
                    }
                    inner()
                }
            },
        )
    }
}

/** Danger 色的描边按钮（「清除记忆」这种破坏性操作）；主按钮库只有 Accent 版。 */
@Composable
private fun AgentDangerButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alpha = if (enabled) 1f else 0.4f
    Box(
        modifier
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Danger.copy(alpha = alpha), HanaRadius)
            .hanaClickable(enabled = enabled) { onClick() }
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 12.5.sp, color = HanaTheme.Danger.copy(alpha = alpha))
    }
}

// ---- 小工具函数 ----

/** 模型选项的键：provider 与 id 拼起来当稳定标识。 */
private fun modelOptionKey(provider: String, id: String): String = "$provider\u0001$id"

/** 当前模型的展示文案：没设模型时返回空串（由调用方显示占位）。 */
private fun currentModelLabel(provider: String, id: String): String = when {
    id.isBlank() -> ""
    provider.isBlank() -> id
    else -> "$provider · $id"
}

/** 思考强度的中文标签；遇到不认识的档位就原样显示。 */
private fun thinkingLabel(level: String): String =
    AGENT_THINKING_LABELS.firstOrNull { it.first == level }?.second ?: level

/**
 * 经验正文能不能存：服务端按 `# 分类名` 分节，没有 `# ` 行就 PUT 上去会把所有经验清空。
 * 所以只要没有任何一行的 trimStart 以 `# ` 开头，就不存（空串也拦）。
 */
private fun hasExperienceHeading(text: String): Boolean =
    text.lineSequence().any { it.trimStart().startsWith("# ") }

/** 非空但缺 `# ` 行：不存，并在输入框下面用 Danger 小字告知。 */
private fun experienceMissingHeading(text: String): Boolean =
    text.isNotBlank() && !hasExperienceHeading(text)
