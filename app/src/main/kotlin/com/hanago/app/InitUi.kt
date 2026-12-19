package com.hanago.app

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
                Text("正在检查初始化状态…", fontSize = 13.sp, color = HanaTheme.TextMuted)
            }
        }

        else -> WaitingScreen(phase = phase, progress = progress, logs = logs, error = null, onRetry = null)
    }
}

// ---- 通用 ----

@Composable
private fun initFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = HanaTheme.Text,
    unfocusedTextColor = HanaTheme.Text,
    focusedContainerColor = HanaTheme.BgCard,
    unfocusedContainerColor = HanaTheme.BgCard,
    cursorColor = HanaTheme.Accent,
    focusedBorderColor = HanaTheme.Accent,
    unfocusedBorderColor = HanaTheme.Border,
    focusedLabelColor = HanaTheme.Accent,
    unfocusedLabelColor = HanaTheme.TextMuted,
)

private val InitShape = RoundedCornerShape(2.dp)

@Composable
private fun InitScaffold(
    title: String,
    subtitle: String? = null,
    stepIndex: Int? = null,
    stepCount: Int? = null,
    engine: EngineView? = null,
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(HanaTheme.Bg).imePadding()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 24.dp, bottom = 14.dp)
        ) {
            if (stepIndex != null && stepCount != null) {
                StepDots(stepIndex, stepCount)
                Spacer(Modifier.height(14.dp))
            }
            Text(
                title,
                fontFamily = FontFamily.Serif,
                fontSize = 22.sp,
                fontWeight = FontWeight.Medium,
                color = HanaTheme.Text,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(subtitle, fontSize = 13.sp, lineHeight = 19.sp, color = HanaTheme.TextMuted)
            }
            Spacer(Modifier.height(18.dp))
            content()
        }
        footer()
        if (engine != null) {
            ProgressCapsule(engine)
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun StepDots(index: Int, count: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until count) {
            Box(
                Modifier
                    .padding(end = 6.dp)
                    .width(18.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i <= index) HanaTheme.Accent else HanaTheme.Border)
            )
        }
    }
}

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
                .clip(RoundedCornerShape(20.dp))
                .background(HanaTheme.BgCard)
                .border(0.5.dp, HanaTheme.Border, RoundedCornerShape(20.dp))
                .padding(horizontal = 14.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(mark, fontSize = 12.sp, color = if (engine.phase == EnginePhase.ERROR) HanaTheme.Danger else HanaTheme.Accent)
            Spacer(Modifier.width(6.dp))
            Text(label, fontSize = 11.5.sp, color = color)
        }
    }
}

@Composable
private fun PrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = InitShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = HanaTheme.Accent,
            contentColor = HanaTheme.White,
            disabledContainerColor = HanaTheme.Border,
            disabledContentColor = HanaTheme.TextMuted,
        ),
        contentPadding = PaddingValues(vertical = 12.dp),
        modifier = modifier,
    ) {
        Text(text, fontSize = 14.sp)
    }
}

// ---- ① 欢迎 ----

@Composable
private fun WelcomeScreen(onStart: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "Hana",
                fontFamily = FontFamily.Serif,
                fontSize = 40.sp,
                fontWeight = FontWeight.Medium,
                color = HanaTheme.Text,
                letterSpacing = 0.5.sp,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Hana 在这台手机上运行，数据留在本机",
                fontSize = 13.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
                color = HanaTheme.TextMuted,
            )
            Spacer(Modifier.height(36.dp))
            PrimaryButton(text = "开始", enabled = true, onClick = onStart, modifier = Modifier.fillMaxWidth())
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
            Box(Modifier.padding(horizontal = 24.dp, vertical = 10.dp)) {
                PrimaryButton(text = "继续", enabled = true, onClick = onNext, modifier = Modifier.fillMaxWidth())
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ThemeMode.Light, ThemeMode.Dark, ThemeMode.System).forEach { mode ->
                val chosen = themeMode == mode
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(InitShape)
                        .background(HanaTheme.BgCard)
                        .border(0.5.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, InitShape)
                        .clickable { onThemeMode(mode) }
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(mode.label, fontSize = 14.sp, color = HanaTheme.Text, modifier = Modifier.weight(1f))
                    Text(
                        if (chosen) "●" else "○",
                        fontSize = 14.sp,
                        color = if (chosen) HanaTheme.Accent else HanaTheme.TextMuted,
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
            Column(Modifier.padding(horizontal = 24.dp, vertical = 10.dp)) {
                PrimaryButton(
                    text = if (!ready) "等待运行环境…" else "继续",
                    enabled = ready && userName.trim().isNotEmpty() && !busy,
                    onClick = { save() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    ) {
        OutlinedTextField(
            value = userName,
            onValueChange = { userName = it },
            label = { Text("你的称呼") },
            singleLine = true,
            shape = InitShape,
            colors = initFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = agentName,
            onValueChange = { agentName = it },
            label = { Text("助手的名字（默认 Hanako）") },
            singleLine = true,
            shape = InitShape,
            colors = initFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(InitShape)
                .background(HanaTheme.BgCard)
                .border(0.5.dp, HanaTheme.Border, InitShape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("记忆", fontSize = 13.sp, color = HanaTheme.Text)
                Text("让 Hana 记住你们聊过的事", fontSize = 11.5.sp, color = HanaTheme.TextMuted)
            }
            Switch(
                checked = memory,
                onCheckedChange = { memory = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = HanaTheme.White,
                    checkedTrackColor = HanaTheme.Accent,
                ),
            )
        }
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, fontSize = 12.sp, color = HanaTheme.Danger)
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
    var customName by rememberSaveable { mutableStateOf("") }
    var customUrl by rememberSaveable { mutableStateOf("") }
    var customApi by rememberSaveable { mutableStateOf("openai-completions") }
    var apiKey by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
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
            Column(Modifier.padding(horizontal = 24.dp, vertical = 10.dp)) {
                PrimaryButton(
                    text = if (!ready) "等待运行环境…" else "保存并继续",
                    enabled = ready && selectedId != null && providerName.isNotEmpty() && nameOk && !busy,
                    onClick = { saveModel() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        "稍后设置",
                        fontSize = 13.sp,
                        color = HanaTheme.TextMuted,
                        modifier = Modifier
                            .clip(InitShape)
                            .clickable(enabled = ready && !busy) { onSkip() }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        },
    ) {
        Text("服务商", fontSize = 12.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PROVIDER_PRESETS.forEach { p ->
                val chosen = presetValue == p.value
                Text(
                    p.displayLabel,
                    fontSize = 12.sp,
                    color = if (chosen) HanaTheme.White else HanaTheme.Text,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(InitShape)
                        .background(if (chosen) HanaTheme.Accent else HanaTheme.BgCard)
                        .border(0.5.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, InitShape)
                        .clickable(enabled = !busy) {
                            presetValue = p.value
                            models = emptyList()
                            selectedId = null
                            error = null
                            status = ""
                        }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        if (preset?.custom == true) {
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it },
                label = { Text("名称（小写字母和连字符）") },
                singleLine = true,
                shape = InitShape,
                colors = initFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = customUrl,
                onValueChange = { customUrl = it },
                label = { Text("Base URL") },
                singleLine = true,
                shape = InitShape,
                colors = initFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = customApi,
                onValueChange = { customApi = it },
                label = { Text("API 类型（openai-completions / openai-responses / anthropic-messages / google-generative-ai）") },
                singleLine = true,
                shape = InitShape,
                colors = initFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
        }

        if (preset != null && !preset.custom) {
            OutlinedTextField(
                value = providerUrl,
                onValueChange = {},
                enabled = false,
                label = { Text("Base URL") },
                singleLine = true,
                shape = InitShape,
                colors = initFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
        }

        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text(if (preset?.local == true) "API Key（本地服务可留空）" else "API Key") },
            singleLine = true,
            shape = InitShape,
            colors = initFieldColors(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))

        PrimaryButton(
            text = if (busy) "请稍候…" else "测试连接并拉取模型",
            enabled = ready && providerName.isNotEmpty() && nameOk && !busy,
            onClick = { testAndFetch() },
            modifier = Modifier.fillMaxWidth(),
        )
        if (status.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(status, fontSize = 12.sp, color = HanaTheme.TextMuted)
        }
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontSize = 12.sp, color = HanaTheme.Danger)
        }

        if (models.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("模型（选一个作为主模型）", fontSize = 12.sp, color = HanaTheme.TextMuted)
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                models.take(80).forEach { m ->
                    val chosen = selectedId == m.id
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(InitShape)
                            .background(HanaTheme.BgCard)
                            .border(0.5.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, InitShape)
                            .clickable(enabled = !busy) { selectedId = m.id }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            m.name ?: m.id,
                            fontSize = 13.sp,
                            color = HanaTheme.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (chosen) {
                            Spacer(Modifier.width(8.dp))
                            Text("●", fontSize = 13.sp, color = HanaTheme.Accent)
                        }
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
            fontSize = 13.sp,
            lineHeight = 20.sp,
            textAlign = TextAlign.Center,
            color = HanaTheme.TextMuted,
        )
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, fontSize = 12.sp, color = HanaTheme.Danger, textAlign = TextAlign.Center)
        }
        if (onRetry != null) {
            Spacer(Modifier.height(16.dp))
            PrimaryButton(text = "重试", enabled = true, onClick = onRetry, modifier = Modifier.fillMaxWidth(0.6f))
        }
        if (!logs.isNullOrBlank()) {
            Spacer(Modifier.height(16.dp))
            Text(
                logs.lineSequence().toList().takeLast(6).joinToString("\n"),
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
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
