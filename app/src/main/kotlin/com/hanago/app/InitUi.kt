package com.hanago.app

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hanago.app.data.DiscoveredModel
import com.hanago.app.data.HanaClient
import com.hanago.app.data.PROVIDER_PRESETS
import com.hanago.app.data.ProviderPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 首次启动（初始化）的原生流程，见 docs/design/onboarding.md 与 ADR-0012。
 *
 * 页面：欢迎 → 外观 → 身份 → 接模型 → 等待（收尾）。
 * 状态归壳（[InitPrefs]），引擎只给事实（运行环境阶段/进度、preferences.json 的 setupComplete、有没有可用模型）。
 * 鉴权走 loopback token（HanaClient 的 Bearer）。
 * 视觉按 HanaAgent 桌面端 onboarding 的 token 与配方来（docs/design/hana-style.md，组件在 HanaUi.kt）。
 */

/** 引擎进度（给进度胶囊用）。 */
private data class EngineView(val phase: EnginePhase, val progress: Int?)

private sealed interface GateResult {
    data object Done : GateResult
    data class Step(val agentId: String?, val step: SetupStep) : GateResult
    data class Failed(val message: String) : GateResult
}

@Composable
fun InitFlow(
    context: Context,
    prefs: InitPrefs,
    client: HanaClient?,
    phase: EnginePhase,
    progress: Int?,
    error: String?,
    tokenError: String?,
    logs: String,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onRetryEngine: () -> Unit,
    onRetryToken: () -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var step by remember { mutableStateOf(prefs.setupStep) }
    var agentId by remember { mutableStateOf<String?>(null) }
    var gateResolved by remember { mutableStateOf(false) }
    var gateTry by remember { mutableStateOf(0) }
    var gateError by remember { mutableStateOf<String?>(null) }
    var finishing by remember { mutableStateOf(false) }
    var finishError by remember { mutableStateOf<String?>(null) }

    fun go(next: SetupStep?) {
        prefs.setupStep = next
        step = next
    }

    fun completeNow() {
        val c = client ?: return
        if (finishing) return
        finishing = true
        finishError = null
        // 记下断点：收尾中途被杀，下次启动回到 Finishing 页接着收尾。
        if (step != SetupStep.Finishing) {
            prefs.setupStep = SetupStep.Finishing
            step = SetupStep.Finishing
        }
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching { c.markSetupComplete() }.exceptionOrNull()?.message
            }
            if (err == null) {
                prefs.setupStep = null
                step = null
                onDone()
            } else {
                finishing = false
                finishError = err
            }
        }
    }

    // 引擎就绪（端口 + token 都拿到）后过一次门禁：setupComplete → 首页；没模型 → 接模型；否则补记完成。
    // key 带 step：欢迎页关闭（step 从 null 变 Appearance）后重跑一次，
    // 否则 pendingWelcome 提前返回后就不会再进来了；gateResolved 挡住后续 step 变化的重跑。
    LaunchedEffect(client, gateTry, step) {
        val c = client ?: return@LaunchedEffect
        // 欢迎页优先：全新安装还没点「开始」时，门禁不抢跑。
        if (step == null && prefs.pendingWelcome && !prefs.welcomeSeen) return@LaunchedEffect
        if (gateResolved) return@LaunchedEffect
        gateError = null
        val res = withContext(Dispatchers.IO) {
            try {
                if (EngineFiles.setupComplete(context)) return@withContext GateResult.Done
                // 引擎刚起来时 agent 列表可能晚几秒出，短轮询一会儿再判失败。
                var id = c.onboardingAgentId()
                var tries = 0
                while (id == null && tries < 10) {
                    try {
                        Thread.sleep(800)
                    } catch (_: InterruptedException) {
                        break
                    }
                    id = runCatching { c.onboardingAgentId() }.getOrNull()
                    tries++
                }
                if (id == null) return@withContext GateResult.Failed("没有找到可配置的助手")
                val cur = prefs.setupStep
                if (cur == null && c.hasChatModel(id)) {
                    runCatching { c.markSetupComplete() }.onFailure { EngineHost.log("[init] 补记完成失败: ${it.message}") }
                    prefs.setupStep = null
                    return@withContext GateResult.Done
                }
                if (cur == null && prefs.keySkipped) {
                    runCatching { c.markSetupComplete() }.onFailure { EngineHost.log("[init] 补记完成失败: ${it.message}") }
                    prefs.setupStep = null
                    return@withContext GateResult.Done
                }
                val next = cur ?: SetupStep.Model
                if (cur == null) prefs.setupStep = next
                GateResult.Step(id, next)
            } catch (t: Throwable) {
                GateResult.Failed(t.message ?: "初始化检查失败")
            }
        }
        gateResolved = true
        when (res) {
            GateResult.Done -> onDone()
            is GateResult.Step -> {
                if (res.agentId != null) agentId = res.agentId
                step = res.step
            }
            is GateResult.Failed -> gateError = res.message
        }
    }

    // 等待页 / 收尾：引擎就绪就收尾。
    LaunchedEffect(step, client) {
        if (step == SetupStep.Finishing && client != null) completeNow()
    }

    val engine = if (phase == EnginePhase.READY) null else EngineView(phase, progress)

    when {
        // 引擎失败 / 读不到 token：错误页（重试 / 查看日志）
        (phase == EnginePhase.ERROR || tokenError != null) && client == null ->
            EngineErrorScreen(
                error = tokenError ?: error,
                logs = logs,
                onRetry = { if (tokenError != null) onRetryToken() else onRetryEngine() },
            )

        gateError != null ->
            EngineErrorScreen(
                error = gateError,
                logs = logs,
                onRetry = {
                    gateResolved = false
                    gateError = null
                    gateTry++
                },
            )

        // 收尾（写 setup-complete）失败：留在可重试的等待页
        finishError != null ->
            WaitingScreen(
                phase = phase,
                progress = progress,
                logs = null,
                error = finishError,
                onRetry = {
                    finishError = null
                    completeNow()
                },
            )

        // 全新安装的欢迎页（只出现一次；不要求引擎还没就绪，引擎快了也不能跳过）
        step == null && !prefs.welcomeSeen && prefs.pendingWelcome ->
            WelcomeScreen(onStart = {
                prefs.welcomeSeen = true
                prefs.pendingWelcome = false
                go(SetupStep.Appearance)
            })

        step == SetupStep.Appearance ->
            AppearanceScreen(themeMode = themeMode, onThemeMode = onThemeMode, engine = engine, onNext = { go(SetupStep.Identity) })

        step == SetupStep.Identity ->
            IdentityScreen(client = client, agentId = agentId, engine = engine, onNext = { go(SetupStep.Model) })

        step == SetupStep.Model ->
            ModelScreen(
                client = client,
                agentId = agentId,
                engine = engine,
                onSaved = { completeNow() },
                onSkip = {
                    prefs.keySkipped = true
                    completeNow()
                },
            )

        step == SetupStep.Finishing ->
            WaitingScreen(
                phase = phase,
                progress = progress,
                logs = if (client == null) logs else null,
                error = null,
                onRetry = null,
            )

        step != null && step != SetupStep.Appearance && step != SetupStep.Identity &&
            step != SetupStep.Model && step != SetupStep.Finishing -> {
            // 未知断点值（理论不可达）：回等待页
            WaitingScreen(phase = phase, progress = progress, logs = if (client == null) logs else null, error = null, onRetry = null)
        }

        client != null -> {
            // 门禁检查中（或检查失败且 gateError 已经展示）
            Box(Modifier.fillMaxSize().background(HanaTheme.Bg), contentAlignment = Alignment.Center) {
                Text("正在检查初始化状态…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
            }
        }

        else -> WaitingScreen(phase = phase, progress = progress, logs = logs, error = null, onRetry = null)
    }
}

// ---- 通用 ----

/** 表单列宽：桌面 `.ob-name-form` max-width 360。 */
private fun formWidth(): Modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth()

/**
 * Onboarding 页骨架（对应桌面 `.onboarding` / `.onboarding-step`）：
 * 居中列、内容上限 440、进度点、衬线标题 + muted 副标题、底部按钮区与进度胶囊。
 */
@Composable
private fun InitScaffold(
    title: String,
    subtitle: String? = null,
    stepIndex: Int? = null,
    stepCount: Int? = null,
    engine: EngineView? = null,
    footer: @Composable ColumnScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(HanaTheme.Bg).imePadding()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier
                    .widthIn(max = 440.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(top = 28.dp, bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (stepIndex != null && stepCount != null) {
                    HanaProgressDots(stepIndex, stepCount)
                    Spacer(Modifier.height(28.dp))
                }
                HanaTitle(title)
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    HanaSubtitle(subtitle)
                }
                Spacer(Modifier.height(16.dp))
                content()
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                content = footer,
            )
        }
        if (engine != null) {
            ProgressCapsule(engine)
            Spacer(Modifier.height(10.dp))
        }
    }
}

/** 进度胶囊（dsh-go 借来的形态，配色跟 Hana 走）：bg-card 底、0.5px 边框、圆点 + 11.2px muted 文字。 */
@Composable
private fun ProgressCapsule(engine: EngineView) {
    val (mark, label, color) = when {
        engine.phase == EnginePhase.ERROR -> Triple("!", "运行环境未就绪", HanaTheme.Danger)
        engine.phase == EnginePhase.INSTALLING && engine.progress != null ->
            Triple("◔", "运行环境 ${engine.progress}%", HanaTheme.TextMuted)
        engine.phase == EnginePhase.INSTALLING -> Triple("◌", "正在准备运行环境", HanaTheme.TextMuted)
        else -> Triple("◌", "正在启动引擎", HanaTheme.TextMuted)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Row(
            Modifier
                .clip(RoundedCornerShape20)
                .background(HanaTheme.BgCard)
                .border(0.5.dp, HanaTheme.Border, RoundedCornerShape20)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(mark, fontSize = 11.2.sp, color = if (engine.phase == EnginePhase.ERROR) HanaTheme.Danger else HanaTheme.Accent)
            Spacer(Modifier.width(6.dp))
            Text(label, fontSize = 11.2.sp, color = color)
        }
    }
}

private val RoundedCornerShape20 = RoundedCornerShape(20.dp)

// ---- ① 欢迎 ----

@Composable
private fun WelcomeScreen(onStart: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // 桌面欢迎页是 88px 圆形头像 + 衬线标题；这里没有头像资源，用衬线字标代替
            Box(
                Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(HanaTheme.BgCard)
                    .border(0.5.dp, HanaTheme.Border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "花",
                    fontFamily = FontFamily.Serif,
                    fontSize = 34.sp,
                    color = HanaTheme.Text,
                )
            }
            Spacer(Modifier.height(16.dp))
            HanaTitle("Hana")
            Spacer(Modifier.height(8.dp))
            HanaSubtitle("Hana 在这台手机上运行，数据留在本机")
            Spacer(Modifier.height(32.dp))
            HanaPrimaryButton(
                text = "开始",
                enabled = true,
                onClick = onStart,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        }
    }
}

// ---- ② 外观 ----

@Composable
private fun AppearanceScreen(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    engine: EngineView?,
    onNext: () -> Unit,
) {
    InitScaffold(
        title = "选择外观",
        subtitle = "随时可以在设置里更改",
        stepIndex = 0,
        stepCount = 3,
        engine = engine,
        footer = {
            HanaPrimaryButton(
                text = "继续",
                enabled = true,
                onClick = onNext,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ThemeMode.Light, ThemeMode.Dark, ThemeMode.System).forEach { mode ->
                val chosen = themeMode == mode
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
                        .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                        .hanaClickable { onThemeMode(mode) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        mode.label,
                        fontSize = 13.1.sp,
                        color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                        fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

// ---- ③ 身份 ----

/** 设备语言 → 桌面端 LOCALES 里的值（zh-CN / zh-TW / ja / ko / en）。 */
private fun deviceHanaLocale(): String {
    val l = Locale.getDefault()
    return when (l.language) {
        "zh" -> if (l.country.equals("TW", true) || l.country.equals("HK", true) || l.country.equals("MO", true)) "zh-TW" else "zh-CN"
        "ja" -> "ja"
        "ko" -> "ko"
        else -> "en"
    }
}

@Composable
private fun IdentityScreen(
    client: HanaClient?,
    agentId: String?,
    engine: EngineView?,
    onNext: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var userName by rememberSaveable { mutableStateOf("") }
    var agentName by rememberSaveable { mutableStateOf("Hanako") }
    var memory by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val ready = client != null && agentId != null

    fun save() {
        val c = client ?: return
        val id = agentId ?: return
        val name = userName.trim()
        if (name.isEmpty()) return
        busy = true
        error = null
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    val patch = JSONObject()
                        .put("user", JSONObject().put("name", name))
                        .put("memory", JSONObject().put("enabled", memory))
                        .put("locale", deviceHanaLocale())
                    agentName.trim().takeIf { it.isNotEmpty() }?.let {
                        patch.put("agent", JSONObject().put("name", it))
                    }
                    c.updateAgentConfig(id, patch)
                    null
                } catch (t: Throwable) {
                    t.message ?: "保存失败"
                }
            }
            busy = false
            if (err == null) onNext() else error = err
        }
    }

    InitScaffold(
        title = "怎么称呼你",
        subtitle = "告诉 Hana 你的称呼，以及它自己的名字",
        stepIndex = 1,
        stepCount = 3,
        engine = engine,
        footer = {
            HanaPrimaryButton(
                text = if (!ready) "等待运行环境…" else "继续",
                enabled = ready && userName.trim().isNotEmpty() && !busy,
                onClick = { save() },
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            HanaTextField(
                value = userName,
                onValueChange = { userName = it },
                label = "你的称呼",
                modifier = Modifier.fillMaxWidth(),
            )
            HanaTextField(
                value = agentName,
                onValueChange = { agentName = it },
                label = "助手的名字（默认 Hanako）",
                modifier = Modifier.fillMaxWidth(),
            )
            // .ob-memory-row：上边 1px border，左右分布，padding-top 12
            Column(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                HanaHairline()
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("记忆", fontSize = 14.4.sp, color = HanaTheme.Text)
                        Spacer(Modifier.height(4.dp))
                        Text("让 Hana 记住你们聊过的事", fontSize = 12.5.sp, lineHeight = 19.5.sp, color = HanaTheme.TextMuted)
                    }
                    HanaToggle(checked = memory, onCheckedChange = { memory = it })
                }
            }
            error?.let {
                Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger)
            }
        }
    }
}

// ---- ④ 接模型 ----

private sealed interface ProviderOutcome {
    data class Ok(val models: List<DiscoveredModel>) : ProviderOutcome
    data class Err(val message: String) : ProviderOutcome
}

@Composable
private fun ModelScreen(
    client: HanaClient?,
    agentId: String?,
    engine: EngineView?,
    onSaved: () -> Unit,
    onSkip: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var presetValue by rememberSaveable { mutableStateOf<String?>(null) }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var menuQuery by rememberSaveable { mutableStateOf("") }
    var customName by rememberSaveable { mutableStateOf("") }
    var customUrl by rememberSaveable { mutableStateOf("") }
    var customApi by rememberSaveable { mutableStateOf("openai-completions") }
    var apiKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var statusOk by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<DiscoveredModel>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val preset: ProviderPreset? = PROVIDER_PRESETS.firstOrNull { it.value == presetValue }
    val providerName = when {
        preset == null -> ""
        preset.custom -> customName.trim().lowercase().replace(Regex("\\s+"), "-")
        else -> preset.value
    }
    val providerUrl = if (preset?.custom == true) customUrl.trim() else preset?.url.orEmpty()
    val providerApi = if (preset?.custom == true) customApi.trim() else preset?.api ?: "openai-completions"
    val ready = client != null && agentId != null
    val nameOk = preset?.custom != true || providerName.matches(Regex("[a-z0-9][a-z0-9._-]*"))

    fun resetResults() {
        models = emptyList()
        selectedId = null
        error = null
        status = ""
        statusOk = false
    }

    fun testAndFetch() {
        val c = client ?: return
        if (providerName.isEmpty() || busy) return
        if (!nameOk) {
            error = "自定义名称只能用小写字母、数字、点和连字符"
            return
        }
        busy = true
        error = null
        status = "正在测试连接…"
        statusOk = false
        models = emptyList()
        selectedId = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val err = c.testProvider(providerUrl, providerApi, apiKey)
                    if (err != null) {
                        ProviderOutcome.Err(err)
                    } else {
                        ProviderOutcome.Ok(c.fetchModels(providerName, providerUrl, providerApi, apiKey))
                    }
                } catch (t: Throwable) {
                    ProviderOutcome.Err(t.message ?: "拉取模型列表失败")
                }
            }
            busy = false
            when (outcome) {
                is ProviderOutcome.Ok -> {
                    models = outcome.models
                    statusOk = outcome.models.isNotEmpty()
                    status = if (outcome.models.isEmpty()) "连接成功，但没有拿到模型列表" else "连接成功，选一个模型"
                }
                is ProviderOutcome.Err -> {
                    status = ""
                    error = outcome.message
                }
            }
        }
    }

    fun saveModel() {
        val c = client ?: return
        val id = agentId ?: return
        val modelId = selectedId ?: return
        if (providerName.isEmpty() || busy) return
        if (!nameOk) {
            error = "自定义名称只能用小写字母、数字、点和连字符"
            return
        }
        busy = true
        error = null
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    val providerPatch = JSONObject()
                        .put("api", JSONObject().put("provider", providerName))
                        .put(
                            "providers",
                            JSONObject().put(
                                providerName,
                                JSONObject()
                                    .put("base_url", providerUrl)
                                    .put("api_key", apiKey)
                                    .put("api", providerApi)
                            )
                        )
                    c.updateAgentConfig(id, providerPatch)

                    val chatPatch = JSONObject()
                        .put(
                            "models",
                            JSONObject().put("chat", JSONObject().put("id", modelId).put("provider", providerName))
                        )
                    c.updateAgentConfig(id, chatPatch)

                    val m = models.firstOrNull { it.id == modelId }
                    val entry = JSONObject().put("id", modelId)
                    m?.name?.takeIf { it.isNotBlank() }?.let { entry.put("name", it) }
                    m?.context?.let { entry.put("context", it) }
                    m?.maxOutput?.let { entry.put("maxOutput", it) }
                    m?.image?.let { entry.put("image", it) }
                    m?.video?.let { entry.put("video", it) }
                    m?.audio?.let { entry.put("audio", it) }
                    m?.reasoning?.let { entry.put("reasoning", it) }
                    val modelsPatch = JSONObject()
                        .put(
                            "providers",
                            JSONObject().put(providerName, JSONObject().put("models", JSONArray().put(entry)))
                        )
                    c.updateAgentConfig(id, modelsPatch)

                    c.saveUtilityModels(providerName, modelId)
                    null
                } catch (t: Throwable) {
                    t.message ?: "保存失败"
                }
            }
            busy = false
            if (err == null) onSaved() else error = err
        }
    }

    InitScaffold(
        title = "接一个模型",
        subtitle = "选服务商，填 API Key，测试通过后挑一个模型",
        stepIndex = 2,
        stepCount = 3,
        engine = engine,
        footer = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                HanaPrimaryButton(
                    text = if (!ready) "等待运行环境…" else "保存并继续",
                    enabled = ready && selectedId != null && providerName.isNotEmpty() && nameOk && !busy,
                    onClick = { saveModel() },
                    modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                HanaSecondaryButton(
                    text = "稍后设置",
                    enabled = ready && !busy,
                    onClick = onSkip,
                )
            }
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // ── 服务商选择：.ob-provider-trigger + .ob-provider-menu ──
            Column(Modifier.fillMaxWidth()) {
                Text("服务商", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard)
                        .border(1.dp, HanaTheme.Border, HanaRadius)
                        .hanaClickable(enabled = !busy) { menuOpen = !menuOpen }
                        .padding(horizontal = 12.8.dp, vertical = 8.8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        preset?.displayLabel ?: "选择服务商",
                        fontSize = 14.4.sp,
                        color = if (preset == null) HanaTheme.TextMuted.copy(alpha = 0.55f) else HanaTheme.Text,
                        modifier = Modifier.weight(1f),
                    )
                    Text("▾", fontSize = 12.sp, color = HanaTheme.TextMuted)
                }
                if (menuOpen) {
                    Spacer(Modifier.height(4.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(HanaRadius)
                            .background(HanaTheme.BgCard)
                            .border(1.dp, HanaTheme.Border, HanaRadius),
                    ) {
                        // 顶部搜索条（.ob-provider-search：底边 overlay-light）
                        BasicTextField(
                            value = menuQuery,
                            onValueChange = { menuQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(color = HanaTheme.Text, fontSize = 13.1.sp),
                            cursorBrush = SolidColor(HanaTheme.Accent),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { inner ->
                                Box(Modifier.padding(horizontal = 11.2.dp, vertical = 8.dp)) {
                                    if (menuQuery.isEmpty()) {
                                        Text("搜索服务商", fontSize = 13.1.sp, color = HanaTheme.TextMuted.copy(alpha = 0.55f))
                                    }
                                    inner()
                                }
                            },
                        )
                        HanaHairline(color = HanaTheme.OverlayLight)
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 190.dp).verticalScroll(rememberScrollState()),
                        ) {
                            val q = menuQuery.trim().lowercase()
                            val options = PROVIDER_PRESETS.filter {
                                q.isEmpty() || it.displayLabel.lowercase().contains(q) || it.value.lowercase().contains(q)
                            }
                            options.forEach { p ->
                                val selected = presetValue == p.value
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .background(if (selected) HanaTheme.AccentLight else Color.Transparent)
                                        .hanaClickable(enabled = !busy) {
                                            presetValue = p.value
                                            menuOpen = false
                                            resetResults()
                                        }
                                        .padding(horizontal = 11.2.dp, vertical = 7.2.dp),
                                ) {
                                    Text(
                                        p.displayLabel,
                                        fontSize = 13.1.sp,
                                        color = if (selected) HanaTheme.Accent else HanaTheme.Text,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (preset?.custom == true) {
                HanaTextField(
                    value = customName,
                    onValueChange = { customName = it },
                    label = "名称（小写字母和连字符）",
                    modifier = Modifier.fillMaxWidth(),
                )
                HanaTextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    label = "Base URL",
                    modifier = Modifier.fillMaxWidth(),
                )
                HanaTextField(
                    value = customApi,
                    onValueChange = { customApi = it },
                    label = "API 类型（openai-completions / openai-responses / anthropic-messages / google-generative-ai）",
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (preset != null) {
                HanaTextField(
                    value = providerUrl,
                    onValueChange = {},
                    label = "Base URL",
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ── API Key 行：.ob-key-row（输入框 + 显示/隐藏小钮）──
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HanaTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = if (preset?.local == true) "API Key（本地服务可留空）" else "API Key",
                    enabled = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(1f),
                )
                HanaSmallButton(
                    text = if (showKey) "隐藏" else "显示",
                    onClick = { showKey = !showKey },
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }

            // ── 测试行：.ob-test-row + .ob-status ──
            HanaOutlinedButton(
                text = if (busy) "请稍候…" else "测试连接并拉取模型",
                enabled = ready && providerName.isNotEmpty() && nameOk && !busy,
                onClick = { testAndFetch() },
            )
            if (status.isNotBlank()) {
                Text(
                    status,
                    fontSize = 12.5.sp,
                    color = if (statusOk) HanaTheme.Green else HanaTheme.TextMuted,
                )
            }
            error?.let {
                Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger)
            }

            // ── 模型列表：.model-list / .model-item ──
            if (models.isNotEmpty()) {
                Column(Modifier.fillMaxWidth()) {
                    Text("模型（选一个作为主模型）", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                    Spacer(Modifier.height(6.dp))
                    val shown = models.take(80)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(HanaRadius)
                            .background(HanaTheme.BgCard)
                            .border(1.dp, HanaTheme.Border, HanaRadius)
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        shown.forEachIndexed { idx, m ->
                            val chosen = selectedId == m.id
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .background(if (chosen) HanaTheme.AccentLight else Color.Transparent)
                                    .hanaClickable(enabled = !busy) { selectedId = m.id }
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                            ) {
                                Text(
                                    m.name ?: m.id,
                                    fontSize = 13.1.sp,
                                    color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                                    fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (idx != shown.lastIndex) HanaHairline(color = HanaTheme.OverlaySubtle)
                        }
                    }
                    if (models.size > shown.size) {
                        Spacer(Modifier.height(6.dp))
                        Text("只显示前 ${shown.size} 个（共 ${models.size} 个）", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                    }
                }
            }
        }
    }
}

// ---- ⑤ 等待 / 错误 ----

@Composable
private fun WaitingScreen(
    phase: EnginePhase,
    progress: Int?,
    logs: String?,
    error: String?,
    onRetry: (() -> Unit)?,
) {
    Column(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            when {
                phase == EnginePhase.ERROR -> "没能启动"
                phase == EnginePhase.INSTALLING && progress != null -> "$progress%"
                else -> "正在准备运行环境"
            },
            fontFamily = FontFamily.Serif,
            fontSize = 34.sp,
            color = HanaTheme.Text,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when (phase) {
                EnginePhase.INSTALLING -> "首次准备约需一两分钟，完成后自动进入"
                EnginePhase.STARTING -> "正在启动引擎，完成后自动进入"
                EnginePhase.READY -> "运行环境就绪，正在收尾"
                EnginePhase.ERROR -> "安装或启动没能完成"
                EnginePhase.IDLE -> "正在准备运行环境"
            },
            fontSize = 13.1.sp,
            lineHeight = 21.sp,
            textAlign = TextAlign.Center,
            color = HanaTheme.TextMuted,
        )
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger, textAlign = TextAlign.Center)
        }
        if (onRetry != null) {
            Spacer(Modifier.height(16.dp))
            HanaPrimaryButton(text = "重试", enabled = true, onClick = onRetry, modifier = Modifier.widthIn(min = 140.dp))
        }
        if (!logs.isNullOrBlank()) {
            Spacer(Modifier.height(16.dp))
            Text(
                logs.lineSequence().toList().takeLast(6).joinToString("\n"),
                fontSize = 11.2.sp,
                lineHeight = 16.sp,
                color = HanaTheme.TextMuted.copy(alpha = 0.8f),
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun EngineErrorScreen(error: String?, logs: String, onRetry: () -> Unit) {
    WaitingScreen(
        phase = EnginePhase.ERROR,
        progress = null,
        logs = logs,
        error = error ?: "引擎没能启动",
        onRetry = onRetry,
    )
}
