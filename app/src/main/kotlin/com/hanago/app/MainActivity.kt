package com.hanago.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 纸色系统栏：与「新暖纸」主题背景一致，浅色图标
        window.statusBarColor = 0xFFF5EFE4.toInt()
        window.navigationBarColor = 0xFFF5EFE4.toInt()
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)

        // debug 包打开 WebView 远程调试（chrome://inspect / CDP 看卡片内容）
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }

        // 上一进程遗留的暂存文件没用了（选择器返回后会立刻上传）。
        File(cacheDir, "picked").deleteRecursively()

        runtime = GeckoRuntime.create(this)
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

        setContent {
            HanaRoot(
                port = enginePort,
                phase = enginePhase,
                progress = engineProgress,
                error = engineError,
                logs = engineLogs,
                session = session,
                geckoView = geckoView,
                onRetryEngine = { retryEngine() },
            )
        }

        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        watch()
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
        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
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
        try {
            runtime.shutdown()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    companion object {
        private const val REQ_FILE_PROMPT = 4101
    }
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
) {
    val context = LocalContext.current
    val prefs = remember { InitPrefs(context) }
    var themeMode by remember { mutableStateOf(prefs.themeMode) }
    // 系统深浅色 / 用户选择 → HanaTheme（颜色是 state getter，读到的 Composable 会重组）
    HanaTheme.setSystemDark(isSystemInDarkTheme())
    HanaTheme.setMode(themeMode)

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
            if (initDone && client != null && port != null && token != null) {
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
                    HanaApp(port = port, token = token!!, onOpenWeb = { webMode = true })
                }
            } else {
                InitFlow(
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
                    onRetryEngine = onRetryEngine,
                    onRetryToken = { tokenTry++ },
                    onDone = { initDone = true },
                )
            }
        }
    }
}
