package com.hanago.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.hanago.app.data.HanaClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.io.File
import kotlin.concurrent.thread

/**
 * 单 Activity 壳。界面是 Compose（S1 原生骨架）。
 *
 * 启动顺序：引擎（前台服务）起 → 端口就绪 → 读 loopback token → 初始化门禁（InitFlow）→ 首页（会话列表/聊天）。
 * 初始化完成后才是 HanaApp；「网页版」退回 M1 的 GeckoView 整页 /mobile/。
 */
class MainActivity : ComponentActivity() {

    private lateinit var runtime: GeckoRuntime
    private lateinit var session: GeckoSession
    private lateinit var geckoView: GeckoView

    // 引擎状态 → Compose state。只从主线程写。
    private var enginePort by mutableStateOf<Int?>(null)
    private var engineLogs by mutableStateOf("")
    private var enginePhase by mutableStateOf(EnginePhase.IDLE)
    private var engineProgress by mutableStateOf<Int?>(null)
    private var engineError by mutableStateOf<String?>(null)

    @Volatile
    private var destroyed = false

    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // debug 包打开 WebView 远程调试（chrome://inspect / CDP 看卡片内容）
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }

        // 上一进程遗留的暂存文件没用了（选择器返回后会立刻上传）。
        File(cacheDir, "picked").deleteRecursively()

        runtime = geckoRuntime(this)
        session = GeckoSession()
        session.open(runtime)
        session.promptDelegate = object : GeckoSession.PromptDelegate {
            // <input type=file>.click() 会走到这里；没有 delegate 时 GeckoView 只会把提示丢掉，
            // 手机端「＋」附件按钮因此毫无反应。这里用系统文件选择器应答。
            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                // 上一个选择器还没返回时又来了新提示：拒掉新的，不让两个 prompt 串号。
                if (pendingFilePrompt != null) {
                    result.complete(prompt.dismiss())
                    return result
                }
                pendingFilePrompt = prompt
                pendingFileResult = result
                val intent = Intent(Intent.ACTION_GET_CONTENT)
                intent.addCategory(Intent.CATEGORY_OPENABLE)
                val types = prompt.mimeTypes
                if (types != null && types.size == 1) {
                    intent.type = types[0]
                } else {
                    intent.type = "*/*"
                    if (types != null && types.isNotEmpty()) intent.putExtra(Intent.EXTRA_MIME_TYPES, types)
                }
                if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                try {
                    startActivityForResult(Intent.createChooser(intent, null), REQ_FILE_PROMPT)
                } catch (_: Throwable) {
                    pendingFilePrompt = null
                    pendingFileResult = null
                    result.complete(prompt.dismiss())
                }
                return result
            }
        }
        geckoView = GeckoView(this)
        geckoView.setSession(session)

        // 全新安装（还没解好 rootfs）：欢迎页标记先置上——online 包启动不拉起服务，不能指望服务里置这个标记。
        if (!RuntimeInstaller.isInstalled(this)) InitPrefs(this).pendingWelcome = true

        setContent {
            // 越界提示只许整体阻尼滑动，不许变形（hana-style §7）：把 Compose 默认的 stretch overscroll 全局关掉
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.LocalOverscrollFactory provides null) {
                HanaRoot(
                    port = enginePort,
                    phase = enginePhase,
                    progress = engineProgress,
                    error = engineError,
                    logs = engineLogs,
                    session = session,
                    geckoView = geckoView,
                    onRetryEngine = { retryEngine() },
                    onStartEngine = { startEngine() },
                )
            }
        }

        // v2：offline 包（APK 里带 payload）或引擎已装好 → 启动就起引擎；online 包首次安装等用户在下载确认页点「确认下载」（或空态点「下载引擎」）再起。
        if (RuntimeInstaller.hasBuiltInPayload(this) || RuntimeInstaller.isInstalled(this)) startEngine()
        watch()
    }

    /** 拉起前台服务（重复调用不会重复 boot：服务里看 EngineHost.running）。 */
    private fun startEngine() {
        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
    }

    /** 轮询 EngineHost：刷启动日志与引擎阶段；端口、进度、错误同步进 Compose state。 */
    private fun watch() {
        thread(name = "ui-watch") {
            var lastLogVersion = -1L
            while (!destroyed) {
                val port = EngineHost.port
                val logs = EngineHost.logs()
                val version = EngineHost.logVersion
                val phase = EngineHost.phase
                val progress = EngineHost.installProgress
                val err = EngineHost.lastError
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (port != enginePort) enginePort = port
                    if (phase != enginePhase) enginePhase = phase
                    if (progress != engineProgress) engineProgress = progress
                    if (err != engineError) engineError = err
                    if (version != lastLogVersion) {
                        lastLogVersion = version
                        engineLogs = logs.joinToString("\n")
                    }
                }
                Thread.sleep(200)
            }
        }
    }

    /** 错误页的「重试」：清掉失败态，再让服务重新 boot 一次。 */
    private fun retryEngine() {
        if (EngineHost.phase == EnginePhase.ERROR) {
            EngineHost.running = false
            EngineHost.lastError = null
            EngineHost.phase = EnginePhase.IDLE
        }
        startEngine()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE_PROMPT) return
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt == null || result == null) return
        val uris = ArrayList<Uri>()
        if (resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
            } else {
                data.data?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            result.complete(prompt.dismiss())
            return
        }
        // 暂存可能要拷大文件，放线程里做；prompt.confirm 回到 UI 线程。
        thread(name = "file-prompt") {
            val staged = uris.mapNotNull { stagePickedFile(it) }
            runOnUiThread {
                try {
                    if (staged.isEmpty()) {
                        result.complete(prompt.dismiss())
                    } else {
                        val files = if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.SINGLE) {
                            staged.take(1)
                        } else {
                            staged
                        }
                        result.complete(prompt.confirm(this, files.toTypedArray()))
                    }
                } catch (_: Throwable) {
                    result.complete(prompt.dismiss())
                }
            }
        }
    }

    /**
     * GeckoView 的 FilePrompt.confirm 只认 file:// 路径：其内部的 IntentUtils 对 MediaStore
     * 的 documents URI（content://com.android.providers.media.documents/...）解析返回 null，
     * 页面拿不到文件。所以把选择器返回的 content URI 先拷进应用缓存，再以 file:// 交给 GeckoView。
     * 拷贝失败返回 null（调用方丢弃这一项，不再送已知无效的 URI）。
     */
    private fun stagePickedFile(uri: Uri): Uri? {
        if (uri.scheme == "file") return uri
        var display: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) display = c.getString(0)
            }
        } catch (_: Throwable) {
        }
        val cleaned = (display ?: "").replace(Regex("""[\\/:*?"<>|]"""), "_").trim()
        val safe = if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "picked" else cleaned
        val dir = File(cacheDir, "picked/${System.nanoTime()}").apply { mkdirs() }
        val out = File(dir, safe)
        return try {
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            Uri.fromFile(out)
        } catch (_: Throwable) {
            out.delete()
            null
        }
    }

    override fun onDestroy() {
        destroyed = true
        try {
            session.close()
        } catch (_: Throwable) {
        }
        // 不关进程级的 GeckoRuntime：Activity 因配置变化重建时再 create 会抛
        // IllegalStateException（Only one GeckoRuntime instance is allowed），崩溃就是从这里来的。
        // 运行时随进程一起回收；下一个 Activity 复用同一份。
        super.onDestroy()
    }

    companion object {
        private const val REQ_FILE_PROMPT = 4101

        /** GeckoRuntime 每个进程只能有一个：按进程缓存，Activity 重建时复用。 */
        private var sharedRuntime: GeckoRuntime? = null

        @Synchronized
        private fun geckoRuntime(context: Context): GeckoRuntime {
            sharedRuntime?.let { return it }
            return GeckoRuntime.create(context.applicationContext).also { sharedRuntime = it }
        }
    }
}

/** 系统栏跟主题：在组合期读 Bg / isDark，浅/深过渡时跟着逐帧重设（只这个作用域重组）。 */
@Composable
private fun SystemBarsEffect() {
    val bg = HanaTheme.Bg
    val dark = HanaTheme.isDark
    val view = LocalView.current
    SideEffect {
        val w = (view.context as? Activity)?.window ?: return@SideEffect
        applySystemBars(w, bg.toArgb(), dark)
    }
}

/** 系统栏跟主题：浅色纸底配深色图标，青夜配浅色图标。 */
@Suppress("DEPRECATION")
private fun applySystemBars(window: Window, bg: Int, dark: Boolean) {
    window.statusBarColor = bg
    window.navigationBarColor = bg
    window.decorView.systemUiVisibility = if (dark) 0
        else (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
}

@Composable
private fun HanaRoot(
    port: Int?,
    phase: EnginePhase,
    progress: Int?,
    error: String?,
    logs: String,
    session: GeckoSession,
    geckoView: GeckoView,
    onRetryEngine: () -> Unit,
    onStartEngine: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { InitPrefs(context) }
    // 壳自更新（docs/design/update.md §1）：启动时核对上次的待安装记录，再 24h 节流静默预取更新清单。
    // 引擎更新（§2）：同样 24h 节流静默看一眼引擎版本清单。
    LaunchedEffect(Unit) {
        AppUpdate.init(context)
        AppUpdate.prefetchIfStale(context)
        EngineUpdate.init(context)
        EngineUpdate.prefetchIfStale(context)
    }
    var themeMode by remember { mutableStateOf(prefs.themeMode) }
    var glassUi by remember { mutableStateOf(prefs.glassUi) }
    // 系统深浅色 / 用户选择 → HanaTheme（颜色是 state getter，读到的 Composable 会重组）
    HanaTheme.setSystemDark(isSystemInDarkTheme())
    HanaTheme.setMode(themeMode)
    HanaTheme.setGlass(glassUi)
    // 深浅色 / 玻璃切换时颜色逐帧过渡（首次直接落到目标）；圆角过渡在 HanaRadiusDp 里
    HanaThemeAnimator()

    // 系统栏跟主题走（浅色纸底配深色图标，青夜配浅色图标）。uiMode 已在 configChanges 里，系统切深浅时 Activity 不重建。
    // 单独拆小 composable：调色板逐帧变化时只有它重组，不带着 HanaRoot 整棵树
    SystemBarsEffect()

    // 端口就绪后读 loopback token（server-info.json 可能晚一点落盘）。
    // 读不到就报错 + 重试；引擎重启、端口变化时会重读。
    var token by remember { mutableStateOf<String?>(null) }
    var tokenError by remember { mutableStateOf<String?>(null) }
    var tokenTry by remember { mutableStateOf(0) }
    LaunchedEffect(port, tokenTry) {
        if (port == null) {
            token = null
            tokenError = null
            return@LaunchedEffect
        }
        tokenError = null
        val t = withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < deadline) {
                EngineFiles.readToken(context)?.let { return@withContext it }
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    break
                }
            }
            null
        }
        token = t
        if (t == null) tokenError = "读不到本机引擎的访问凭据（server-info.json）"
    }
    var initDone by remember { mutableStateOf(false) }

    val client = remember(port, token) {
        if (port != null && token != null) HanaClient("http://127.0.0.1:$port", token!!) else null
    }
    // 端口 / token 变了，旧 client 的连接池和线程收掉。
    DisposableEffect(client) {
        onDispose {
            try {
                client?.shutdown()
            } catch (_: Throwable) {
            }
        }
    }
    // 初始化完成后的会话界面有它自己的 client（ChatController 里），壳这份可以收了。
    LaunchedEffect(client, initDone) {
        if (initDone) {
            try {
                client?.shutdown()
            } catch (_: Throwable) {
            }
        }
    }

    MaterialTheme(colorScheme = HanaTheme.scheme) {
        Surface(Modifier.fillMaxSize(), color = HanaTheme.Bg) {
            var pendingFinished by remember { mutableStateOf(false) }
            when {
                !initDone -> InitFlow(
                    context = context,
                    prefs = prefs,
                    client = client,
                    phase = phase,
                    progress = progress,
                    error = error,
                    tokenError = tokenError,
                    logs = logs,
                    themeMode = themeMode,
                    onThemeMode = {
                        themeMode = it
                        prefs.themeMode = it
                    },
                    glassUi = glassUi,
                    onGlassUi = {
                        glassUi = it
                        prefs.glassUi = it
                    },
                    onRetryEngine = onRetryEngine,
                    onRetryToken = { tokenTry++ },
                    onConfirmDownload = { onStartEngine() },
                    onDone = { initDone = true },
                )

                // 「稍后」进的主界面：引擎还没下。下载完（client 就绪）先把攒的配置写进引擎再进主界面
                client != null && port != null && token != null && prefs.enginePending && !pendingFinished ->
                    PendingEngineFinish(
                        client = client,
                        prefs = prefs,
                        onFinished = { pendingFinished = true },
                    )

                client != null && port != null && token != null -> {
                    // 原生界面是主路径。「网页版」入口暂时隐去（无本地密码后 /mobile/ 登录页走不通），
                    // GeckoView 兜底代码保留：有触发入口时（例如用换来的 cookie 直接登录 web）即可启用。
                    var webMode by rememberSaveable { mutableStateOf(false) }
                    if (webMode) {
                        BackHandler { webMode = false }
                        LaunchedEffect(port) {
                            session.loadUri("http://127.0.0.1:$port/mobile/")
                        }
                        AndroidView(
                            factory = { geckoView },
                            // 引擎退出（port 回 null）时组合会释放这个 AndroidView；不手动摘掉的话，
                            // 同一个 GeckoView 再次进组合会被 Compose 重新 addView 到新父容器上而崩溃。
                            onRelease = { v -> (v.parent as? ViewGroup)?.removeView(v) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        HanaApp(
                            port = port,
                            token = token!!,
                            themeMode = themeMode,
                            onThemeMode = {
                                themeMode = it
                                prefs.themeMode = it
                            },
                            glassUi = glassUi,
                            onGlassUi = {
                                glassUi = it
                                prefs.glassUi = it
                            },
                            enginePhase = phase,
                            engineProgress = progress,
                            engineError = error,
                            engineLogs = logs,
                            onRetryEngine = onRetryEngine,
                            onStartEngine = onStartEngine,
                            onOpenWeb = { webMode = true },
                        )
                    }
                }

                // 主界面空态：引擎未下载（点了「稍后」的）或正在下载 / 启动
                else -> EngineEmptyScreen(
                    phase = phase,
                    progress = progress,
                    error = error,
                    onDownload = { onStartEngine() },
                    onRetry = onRetryEngine,
                )
            }
        }
    }
}

/** 稍后下载后从空态点了「下载引擎」：引擎就绪时把壳里攒的配置写进引擎并记完成，再放行进主界面。 */
@Composable
private fun PendingEngineFinish(client: HanaClient, prefs: InitPrefs, onFinished: () -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(attempt) {
        error = null
        val err = withContext(Dispatchers.IO) {
            runCatching {
                val pending = prefs.pendingSetup
                if (pending != null) {
                    val id = client.onboardingAgentId() ?: throw java.io.IOException("没有找到可配置的助手")
                    val werr = SetupWriter.write(client, id, pending)
                    if (werr != null) throw java.io.IOException(werr)
                }
                client.markSetupComplete()
            }.exceptionOrNull()?.message
        }
        if (err == null) {
            prefs.pendingSetup = null
            prefs.enginePending = false
            prefs.setupStep = null
            onFinished()
        } else {
            error = err
        }
    }
    Box(Modifier.fillMaxSize().background(HanaTheme.Bg).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("正在把之前的设置写进引擎…", fontSize = 13.sp, color = HanaTheme.TextMuted)
            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, fontSize = 12.sp, color = HanaTheme.Danger)
                Spacer(Modifier.height(8.dp))
                HanaPrimaryButton(text = "重试", enabled = true, onClick = { attempt++ })
            }
        }
    }
}

/** 主界面空态：引擎没装时的落地页（「稍后」路径），兼做下载 / 启动进度。 */
@Composable
private fun EngineEmptyScreen(
    phase: EnginePhase,
    progress: Int?,
    error: String?,
    onDownload: () -> Unit,
    onRetry: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(HanaTheme.Bg).padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            when (phase) {
                EnginePhase.IDLE -> {
                    Text("还没下载引擎", fontFamily = FontFamily.Serif, fontSize = 20.sp, color = HanaTheme.Text)
                    Spacer(Modifier.height(8.dp))
                    Text("Hana 的运行资源还没下载；点下面的按钮开始下载并安装", fontSize = 13.sp, color = HanaTheme.TextMuted)
                    Spacer(Modifier.height(20.dp))
                    HanaPrimaryButton(text = "下载引擎", enabled = true, onClick = onDownload)
                }
                EnginePhase.INSTALLING -> EngineSplashStatus(
                    if (progress != null) "正在准备引擎 · $progress%" else "正在准备引擎"
                )
                EnginePhase.STARTING -> EngineSplashStatus("正在启动引擎")
                EnginePhase.ERROR -> {
                    Text("引擎没能装好", fontFamily = FontFamily.Serif, fontSize = 20.sp, color = HanaTheme.Text)
                    Spacer(Modifier.height(8.dp))
                    Text(error ?: "未知错误", fontSize = 12.sp, color = HanaTheme.Danger)
                    Spacer(Modifier.height(16.dp))
                    HanaPrimaryButton(text = "重试", enabled = true, onClick = onRetry)
                }
                EnginePhase.READY -> EngineSplashStatus("正在读取引擎凭据")
            }
        }
    }
}

/** 主界面空态里的引擎准备 / 启动：和等待页同一套桌面 splash 样式（圆环 + 随机文字 + 字标）。 */
@Composable
private fun EngineSplashStatus(status: String) {
    val context = LocalContext.current
    val agentName = remember(context) {
        runCatching {
            InitPrefs(context).pendingSetup?.let {
                org.json.JSONObject(it).optJSONObject("identity")?.optString("agentName")?.trim()
            }
        }.getOrNull().orEmpty().ifBlank { "Hanako" }
    }
    HanaSpinner(diameter = 28.dp, stroke = 2.dp)
    Spacer(Modifier.height(22.dp))
    HanaSplashLines(agentName, Modifier.widthIn(max = 280.dp))
    Spacer(Modifier.height(30.dp))
    Text(
        "HANAAGENT",
        fontSize = 9.5.sp,
        letterSpacing = 2.4.sp,
        fontFamily = FontFamily.Serif,
        color = HanaTheme.TextMuted,
    )
    Spacer(Modifier.height(8.dp))
    Text(status, fontSize = 12.5.sp, color = HanaTheme.TextMuted, textAlign = TextAlign.Center)
}
