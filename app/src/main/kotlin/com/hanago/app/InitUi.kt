package com.hanago.app

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import com.hanago.app.data.ProviderClient
import com.hanago.app.data.ProviderPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.util.Locale
import java.util.zip.ZipInputStream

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
    glassUi: Boolean,
    onGlassUi: (Boolean) -> Unit,
    onRetryEngine: () -> Unit,
    onRetryToken: () -> Unit,
    onConfirmDownload: () -> Unit,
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

    // online 包初始化早已完成、但引擎没起（client == null，phase 仍 IDLE）：直接进主界面空态（那里有「下载引擎」）。
    // 全新安装这时 welcomeSeen 还是 false，不会误进。
    LaunchedEffect(client, step, phase) {
        if (client == null && step == null && prefs.welcomeSeen && phase == EnginePhase.IDLE) onDone()
    }

    fun go(next: SetupStep?) {
        prefs.setupStep = next
        step = next
    }

    fun completeNow() {
        val c = client
        if (c == null) {
            // 没下载引擎（点了「稍后」）：没引擎可写，直接收尾进主界面空态
            if (prefs.enginePending) {
                prefs.setupStep = null
                step = null
                onDone()
            }
            return
        }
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
                runCatching {
                    // v2：把壳里攒的配置（身份 / 模型）先写进引擎，再记完成
                    val pending = prefs.pendingSetup
                    if (pending != null) {
                        val id = agentId ?: throw java.io.IOException("没有找到可配置的助手")
                        val werr = SetupWriter.write(c, id, pending)
                        if (werr != null) throw java.io.IOException(werr)
                    }
                    c.markSetupComplete()
                }.exceptionOrNull()?.message
            }
            if (err == null) {
                prefs.pendingSetup = null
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

    // 等待页随机文字里的助手名：取初始化时填的（还没写进引擎），没有就 Hanako
    val splashName: String = runCatching {
        JSONObject(prefs.pendingSetup ?: "{}").optJSONObject("identity")?.optString("agentName")?.trim()
    }.getOrNull().orEmpty().ifBlank { "Hanako" }

    // 引擎没开始（IDLE，online 包还没点下载）也就不挂进度胶囊
    val engine = if (phase == EnginePhase.READY || phase == EnginePhase.IDLE) null else EngineView(phase, progress)

    // 进页动画 key：换页（含欢迎 / 等待 / 错误页）就重播一次 fade-up（hana-style §3）
    val pageKey: String = when {
        (phase == EnginePhase.ERROR || tokenError != null) && client == null -> "engine-error"
        gateError != null -> "gate-error"
        finishError != null -> "finish-error"
        step == null && !prefs.welcomeSeen && prefs.pendingWelcome -> "welcome"
        step != null -> "step-" + step!!.name
        client != null -> "checking"
        else -> "waiting"
    }
    HanaFadeUp(pageKey, Modifier.fillMaxSize()) {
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
                    agentName = splashName,
                )

            // 全新安装的欢迎页（只出现一次；不要求引擎还没就绪，引擎快了也不能跳过）
            step == null && !prefs.welcomeSeen && prefs.pendingWelcome ->
                WelcomeScreen(onStart = {
                    prefs.welcomeSeen = true
                    prefs.pendingWelcome = false
                    go(SetupStep.Mode)
                })

            step == SetupStep.Mode ->
                ModeSelectScreen(onLocal = {
                    prefs.appMode = "local"
                    go(SetupStep.Appearance)
                })

            step == SetupStep.Appearance ->
                AppearanceScreen(
                    themeMode = themeMode,
                    onThemeMode = onThemeMode,
                    glassUi = glassUi,
                    onGlassUi = onGlassUi,
                    engine = engine,
                    onNext = { go(SetupStep.DownloadConfirm) },
                )

            step == SetupStep.DownloadConfirm ->
                DownloadConfirmScreen(
                    engine = engine,
                    onConfirm = {
                        prefs.downloadConfirmed = true
                        prefs.downloadSkipped = false
                        prefs.enginePending = false
                        onConfirmDownload()
                        go(SetupStep.Model)
                    },
                    onLater = {
                        prefs.downloadConfirmed = false
                        prefs.downloadSkipped = true
                        prefs.enginePending = true
                        go(SetupStep.Model)
                    },
                )

            step == SetupStep.Model ->
                ModelScreen(
                    prefs = prefs,
                    engine = engine,
                    onSaved = { go(SetupStep.Identity) },
                    onSkip = {
                        prefs.keySkipped = true
                        go(SetupStep.Identity)
                    },
                )

            step == SetupStep.Identity ->
                IdentityScreen(prefs = prefs, engine = engine, onNext = { go(SetupStep.ImportAssistant) })

            step == SetupStep.ImportAssistant ->
                ImportAssistantScreen(prefs = prefs, engine = engine, onNext = { go(SetupStep.Permissions) })

            step == SetupStep.Permissions ->
                PermissionsScreen(
                    prefs = prefs,
                    engine = engine,
                    onNext = { caps ->
                        if (caps.isEmpty()) completeNow() else go(SetupStep.Grant)
                    },
                )

            step == SetupStep.Grant ->
                GrantScreen(
                    caps = prefs.permissionCaps,
                    engine = engine,
                    onNext = { completeNow() },
                )

            step == SetupStep.Finishing ->
                WaitingScreen(
                    phase = phase,
                    progress = progress,
                    logs = if (client == null) logs else null,
                    error = null,
                    onRetry = null,
                    agentName = splashName,
                )

            step != null && step != SetupStep.Appearance && step != SetupStep.Identity &&
                step != SetupStep.Model && step != SetupStep.Finishing && step != SetupStep.DownloadConfirm &&
                step != SetupStep.Permissions && step != SetupStep.Grant && step != SetupStep.ImportAssistant -> {
                // 未知断点值（理论不可达）：回等待页
                WaitingScreen(
                    phase = phase,
                    progress = progress,
                    logs = if (client == null) logs else null,
                    error = null,
                    onRetry = null,
                    agentName = splashName,
                )
            }

            client != null -> {
                // 门禁检查中（或检查失败且 gateError 已经展示）
                Box(Modifier.fillMaxSize().background(HanaTheme.Bg), contentAlignment = Alignment.Center) {
                    Text("正在检查初始化状态…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
                }
            }

            else -> WaitingScreen(phase = phase, progress = progress, logs = logs, error = null, onRetry = null, agentName = splashName)
        }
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

// ---- 模式选择（v2 第 1 页） + 敬请期待 ----

@Composable
private fun ModeSelectScreen(onLocal: () -> Unit) {
    // 选中的不落盘，只有「本地 → 继续」才写 appMode；敬请期待页返回就回到本页。
    var comingSoon by remember { mutableStateOf<String?>(null) }
    val soon = comingSoon
    if (soon != null) {
        ComingSoonScreen(
            title = soon,
            onBack = { comingSoon = null },
        )
        return
    }
    var chosen by remember { mutableStateOf("local") }
    InitScaffold(
        title = "选择模式",
        subtitle = "先选 Hana 跑在哪里",
        footer = {
            HanaPrimaryButton(
                text = "继续",
                enabled = chosen == "local",
                onClick = { if (chosen == "local") onLocal() },
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ModeOption(
                title = "本地",
                desc = "Hana 在这台手机上运行，数据留在本机",
                chosen = chosen == "local",
                onClick = { chosen = "local" },
            )
            ModeOption(
                title = "官方云",
                desc = "敬请期待",
                chosen = false,
                onClick = { comingSoon = "官方云" },
            )
            ModeOption(
                title = "其他设备",
                desc = "敬请期待",
                chosen = false,
                onClick = { comingSoon = "其他设备" },
            )
        }
    }
}

@Composable
private fun ModeOption(title: String, desc: String, chosen: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(HanaRadius)
            .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
            .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
            .hanaClickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            title,
            fontSize = 13.1.sp,
            color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
            fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
        )
        Spacer(Modifier.height(2.dp))
        Text(desc, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
    }
}

@Composable
private fun ComingSoonScreen(title: String, onBack: () -> Unit) {
    InitScaffold(
        title = title,
        subtitle = "还在路上，敬请期待",
        footer = {
            HanaPrimaryButton(
                text = "返回",
                enabled = true,
                onClick = onBack,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Text("◌", fontSize = 34.sp, color = HanaTheme.Accent)
    }
}

// ---- ② 外观 ----

@Composable
private fun AppearanceScreen(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    glassUi: Boolean,
    onGlassUi: (Boolean) -> Unit,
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
            // 独立开关：叠加在浅色 / 深色 / 跟随系统之上，不是第三套主题
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(HanaRadius)
                    .background(HanaTheme.BgCard)
                    .border(1.dp, HanaTheme.Border, HanaRadius)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("启用雷霆大圆角 + 液态玻璃", fontSize = 13.1.sp, color = HanaTheme.Text)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "叠加在浅色 / 深色 / 跟随系统之上；真模糊只 API 31+，低版本用半透明 + 高光描边代替",
                            fontSize = 11.2.sp,
                            color = HanaTheme.TextMuted,
                        )
                    }
                    HanaToggle(checked = glassUi, onCheckedChange = onGlassUi)
                }
            }
        }
    }
}

// ---- 资源下载确认（v2 第 2 页） ----

@Composable
private fun DownloadConfirmScreen(engine: EngineView?, onConfirm: () -> Unit, onLater: () -> Unit) {
    InitScaffold(
        title = "下载运行资源",
        subtitle = "Hana 需要下载一份运行资源（引擎）才能对话；下载在后台进行，你可以边配置边等它",
        engine = engine,
        footer = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                HanaPrimaryButton(
                    text = "确认下载",
                    enabled = true,
                    onClick = onConfirm,
                    modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                HanaSecondaryButton(
                    text = "稍后",
                    enabled = true,
                    onClick = onLater,
                )
            }
        },
    ) {
        Text(
            "点了「稍后」就不下载：走完设置先进主界面，之后再决定要不要下。",
            fontSize = 11.2.sp,
            color = HanaTheme.TextMuted,
            textAlign = TextAlign.Center,
        )
    }
}

// ---- 导入助手（v2 第 9 页，从 zip） ----

/** 读助手 zip：任一层里找 agent.json / character.json / card.json / manifest.json 的 name；没有就用文件名。返回 (助手名, 错误)。 */
private fun readAssistantZip(context: Context, uri: Uri): Pair<String?, String?> {
    val base = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')?.ifBlank { null } ?: "assistant"
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val n = entry.name.substringAfterLast('/').lowercase()
                        if (n == "agent.json" || n == "character.json" || n == "card.json" || n == "manifest.json") {
                            val text = zip.readBytes().toString(Charsets.UTF_8)
                            val name = extractAssistantName(text)
                            if (name != null) return name to null
                        }
                    }
                    entry = zip.nextEntry
                }
            }
        }
        return base to null
    } catch (_: Throwable) {
        return null to "这个 zip 读不出来"
    }
}

private fun extractAssistantName(text: String): String? = try {
    val o = JSONObject(text)
    listOf("name", "agentName", "assistantName").firstNotNullOfOrNull { k ->
        o.optString(k).takeIf { it.isNotBlank() }
    } ?: o.optJSONObject("agent")?.optString("name")?.takeIf { it.isNotBlank() }
        ?: o.optJSONObject("card")?.optString("name")?.takeIf { it.isNotBlank() }
} catch (_: Throwable) {
    null
}

@Composable
private fun ImportAssistantScreen(prefs: InitPrefs, engine: EngineView?, onNext: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var imported by remember { mutableStateOf(prefs.importSource) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        error = null
        scope.launch {
            val (name, err) = withContext(Dispatchers.IO) { readAssistantZip(context, uri) }
            busy = false
            if (name == null) {
                error = err ?: "这个 zip 读不出来"
            } else {
                val id = prefs.pendingSection("identity") ?: JSONObject()
                id.put("agentName", name)
                if (!id.has("memory")) id.put("memory", true)
                prefs.putPendingSection("identity", id)
                prefs.importSource = name
                imported = name
            }
        }
    }
    InitScaffold(
        title = "导入助手",
        subtitle = "有导出的助手 zip 就选进来；没有也可以直接继续",
        engine = engine,
        footer = {
            HanaPrimaryButton(
                text = "继续",
                enabled = !busy,
                onClick = onNext,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HanaOutlinedButton(
                text = if (busy) "读取中…" else "选择助手 zip",
                enabled = !busy,
                onClick = {
                    picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*"))
                },
            )
            if (imported != null) {
                Text("已导入助手：$imported", fontSize = 12.5.sp, color = HanaTheme.Green)
            }
            error?.let {
                Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger)
            }
        }
    }
}

// ---- 权限：10 页能力清单 + 11 页授权 ----

/** 能力清单里的一项。目前只有通知（引擎前台服务需要）；以后要相机 / 位置 / 手机控制等，往 [CAPABILITIES] 里加，并在 [capabilityGranted] / [requestCapability] 里接上。 */
internal data class Capability(val id: String, val title: String, val desc: String)

internal val CAPABILITIES = listOf(
    Capability("notifications", "通知", "引擎在后台运行时显示常驻通知（前台服务需要）"),
)

internal fun capabilityGranted(context: Context, id: String): Boolean = when (id) {
    "notifications" ->
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.areNotificationsEnabled() ?: true
    else -> false
}

/** 去系统里给这项能力授权。10 页勾了什么，11 页就逐项调这里（targetSdk 28，通知没有运行时弹框，只能跳系统设置页）。 */
internal fun requestCapability(context: Context, id: String) {
    when (id) {
        "notifications" -> {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: Throwable) {
                try {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Throwable) {
                }
            }
        }
    }
}

/** 10 页：勾选要哪些手机能力；一个都不勾就跳过 11 页。 */
@Composable
private fun PermissionsScreen(prefs: InitPrefs, engine: EngineView?, onNext: (Set<String>) -> Unit) {
    var chosen by remember { mutableStateOf(prefs.permissionCaps) }
    InitScaffold(
        title = "请求权限",
        subtitle = "勾选要用到的手机能力；不需要的可以不选",
        engine = engine,
        footer = {
            HanaPrimaryButton(
                text = "继续",
                enabled = true,
                onClick = {
                    prefs.permissionCaps = chosen
                    onNext(chosen)
                },
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            )
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CAPABILITIES.forEach { cap ->
                val on = cap.id in chosen
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(if (on) HanaTheme.AccentLight else HanaTheme.BgCard)
                        .border(1.dp, if (on) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                        .hanaClickable { chosen = if (on) chosen - cap.id else chosen + cap.id }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (on) "☑" else "☐", fontSize = 14.sp, color = if (on) HanaTheme.Accent else HanaTheme.TextMuted)
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(cap.title, fontSize = 13.1.sp, color = HanaTheme.Text)
                        Spacer(Modifier.height(2.dp))
                        Text(cap.desc, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                    }
                }
            }
        }
    }
}

/** 11 页：对 10 页勾选的能力逐项真授权；从系统设置回来时重新检查。 */
@Composable
private fun GrantScreen(caps: Set<String>, engine: EngineView?, onNext: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var tick by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev -> if (ev == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val items = CAPABILITIES.filter { it.id in caps }
    val granted = remember(tick) {
        items.filter { capabilityGranted(context, it.id) }.map { it.id }.toSet()
    }
    val pending = items.any { it.id !in granted }
    InitScaffold(
        title = "授权",
        subtitle = "逐项授权刚才勾选的能力",
        engine = engine,
        footer = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (pending) {
                    Text(
                        "还有没授权的项；不去授权也能继续",
                        fontSize = 11.2.sp,
                        color = HanaTheme.TextMuted,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                HanaPrimaryButton(
                    text = "继续",
                    enabled = true,
                    onClick = onNext,
                    modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                )
            }
        },
    ) {
        Column(formWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { cap ->
                val ok = cap.id in granted
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard)
                        .border(1.dp, HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(cap.title, fontSize = 13.1.sp, color = HanaTheme.Text)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (ok) "已授权" else "未授权",
                            fontSize = 11.2.sp,
                            color = if (ok) HanaTheme.Accent else HanaTheme.TextMuted,
                        )
                    }
                    if (!ok) {
                        HanaSecondaryButton(
                            text = "去授权",
                            enabled = true,
                            onClick = { requestCapability(context, cap.id) },
                        )
                    }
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
    prefs: InitPrefs,
    engine: EngineView?,
    onNext: () -> Unit,
) {
    // v2：身份先存壳里（engine 还没就绪也能填），引擎起来后由 SetupWriter 统一写入
    val saved = remember { prefs.pendingSection("identity") }
    var userName by rememberSaveable { mutableStateOf(saved?.optString("userName").orEmpty()) }
    var agentName by rememberSaveable {
        mutableStateOf(saved?.optString("agentName")?.takeIf { it.isNotBlank() } ?: "Hanako")
    }
    var memory by rememberSaveable { mutableStateOf(saved?.optBoolean("memory", true) ?: true) }

    fun save() {
        val name = userName.trim()
        if (name.isEmpty()) return
        prefs.putPendingSection(
            "identity",
            JSONObject()
                .put("userName", name)
                .put("agentName", agentName.trim().ifEmpty { "Hanako" })
                .put("memory", memory)
                .put("locale", deviceHanaLocale())
        )
        onNext()
    }

    InitScaffold(
        title = "怎么称呼你",
        subtitle = "告诉 Hana 你的称呼，以及它自己的名字",
        stepIndex = 1,
        stepCount = 3,
        engine = engine,
        footer = {
            HanaPrimaryButton(
                text = "继续",
                enabled = userName.trim().isNotEmpty(),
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
    prefs: InitPrefs,
    engine: EngineView?,
    onSaved: () -> Unit,
    onSkip: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // v2：测连接 / 拉模型走壳侧 ProviderClient；选好的模型先存壳里，引擎就绪后由 SetupWriter 写进引擎
    val savedM = remember { prefs.pendingSection("model") }
    var presetValue by rememberSaveable {
        mutableStateOf(savedM?.optString("provider")?.let { p -> PROVIDER_PRESETS.firstOrNull { it.value == p }?.value })
    }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var menuQuery by rememberSaveable { mutableStateOf("") }
    var customName by rememberSaveable { mutableStateOf("") }
    var customUrl by rememberSaveable { mutableStateOf("") }
    var customApi by rememberSaveable { mutableStateOf("openai-completions") }
    var apiKey by remember { mutableStateOf(savedM?.optString("api_key").orEmpty()) }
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
    val nameOk = preset?.custom != true || providerName.matches(Regex("[a-z0-9][a-z0-9._-]*"))

    fun resetResults() {
        models = emptyList()
        selectedId = null
        error = null
        status = ""
        statusOk = false
    }

    fun testAndFetch() {
        // v2：测连接 / 拉模型由壳直连 provider（不经过引擎），引擎还没起来也能用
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
                    val err = ProviderClient.test(providerUrl, providerApi, apiKey)
                    if (err != null) {
                        ProviderOutcome.Err(err)
                    } else {
                        val r = ProviderClient.fetchModels(providerUrl, providerApi, apiKey)
                        if (r.error != null) ProviderOutcome.Err(r.error) else ProviderOutcome.Ok(r.models)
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
        val modelId = selectedId ?: return
        if (providerName.isEmpty() || busy) return
        if (!nameOk) {
            error = "自定义名称只能用小写字母、数字、点和连字符"
            return
        }
        val m = models.firstOrNull { it.id == modelId }
        val entry = JSONObject().put("id", modelId)
        m?.name?.takeIf { it.isNotBlank() }?.let { entry.put("name", it) }
        m?.context?.let { entry.put("context", it) }
        m?.maxOutput?.let { entry.put("maxOutput", it) }
        m?.image?.let { entry.put("image", it) }
        m?.video?.let { entry.put("video", it) }
        m?.audio?.let { entry.put("audio", it) }
        m?.reasoning?.let { entry.put("reasoning", it) }
        prefs.putPendingSection(
            "model",
            JSONObject()
                .put("provider", providerName)
                .put("base_url", providerUrl)
                .put("api", providerApi)
                .put("api_key", apiKey)
                .put("id", modelId)
                .put("entry", entry)
        )
        onSaved()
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
                    text = "保存并继续",
                    enabled = selectedId != null && providerName.isNotEmpty() && nameOk && !busy,
                    onClick = { saveModel() },
                    modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                HanaSecondaryButton(
                    text = "稍后设置",
                    enabled = !busy,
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
                enabled = providerName.isNotEmpty() && nameOk && !busy,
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
    agentName: String = "Hanako",
) {
    if (error != null) {
        // 出错：保留说明 + 重试 + 日志（不播随机文字）。文案按实际情况：引擎真挂了才说「没能启动」
        val engineFailed = phase == EnginePhase.ERROR
        Column(
            Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(if (engineFailed) "没能启动" else "没能完成", fontFamily = FontFamily.Serif, fontSize = 30.sp, color = HanaTheme.Text)
            Spacer(Modifier.height(8.dp))
            Text(
                if (engineFailed) "安装或启动没能完成" else "可以点重试再来一次",
                fontSize = 13.1.sp,
                textAlign = TextAlign.Center,
                color = HanaTheme.TextMuted,
            )
            Spacer(Modifier.height(10.dp))
            Text(error, fontSize = 12.5.sp, color = HanaTheme.Danger, textAlign = TextAlign.Center)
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
        return
    }
    // 等待 / 首次准备：桌面启动页 splash 的样式（图暂不做）—— 圆环 + 一行字 + 字标
    // 首次初始化等待引擎时照桌面端 splash.preparing.named：「{名字} 正在准备新家……」
    // （桌面随机 splash 那套在非初始化的引擎启动页用：MainActivity 的 EngineEmptyScreen）
    Column(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HanaSpinner(diameter = 28.dp, stroke = 2.dp)
        Spacer(Modifier.height(22.dp))
        Text(
            "${agentName.ifBlank { "Hanako" }} 正在准备新家……",
            fontSize = 15.sp,
            lineHeight = 23.sp,
            fontFamily = FontFamily.Serif,
            color = HanaTheme.TextLight,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 300.dp),
        )
        Spacer(Modifier.height(30.dp))
        Text(
            "HANAAGENT",
            fontSize = 9.5.sp,
            letterSpacing = 2.4.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Medium,
            color = HanaTheme.TextMuted,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                phase == EnginePhase.INSTALLING && progress != null -> "正在准备运行环境 · $progress%"
                phase == EnginePhase.INSTALLING -> "正在准备运行环境"
                phase == EnginePhase.STARTING -> "正在启动引擎"
                phase == EnginePhase.READY -> "运行环境就绪，正在收尾"
                else -> "正在准备运行环境"
            },
            fontSize = 12.5.sp,
            color = HanaTheme.TextMuted,
            textAlign = TextAlign.Center,
        )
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
