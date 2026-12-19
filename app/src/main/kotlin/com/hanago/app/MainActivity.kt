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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.io.File
import kotlin.concurrent.thread

/**
 * 单 Activity 壳。界面是 Compose（S1 原生骨架）。
 *
 * 当前阶段：Compose 只接管「启动日志 → 整页 /mobile/ Web」这一段，GeckoView 用 AndroidView 互操作
 * 嵌进组合树。S1 后续会把会话列表 / 消息流 / 输入 / 审批换成原生 Compose，整页 Web 退居兜底。
 */
class MainActivity : ComponentActivity() {

    private lateinit var runtime: GeckoRuntime
    private lateinit var session: GeckoSession
    private lateinit var geckoView: GeckoView

    // 引擎状态 → Compose state。只从主线程写。
    private var enginePort by mutableStateOf<Int?>(null)
    private var engineLogs by mutableStateOf("")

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
                logs = engineLogs,
                session = session,
                geckoView = geckoView,
            )
        }

        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        watch()
    }

    /** 轮询 EngineHost：刷启动日志；port 一出现就交给 HanaRoot 挂 GeckoView 并进 /mobile/。 */
    private fun watch() {
        thread(name = "ui-watch") {
            var lastLogVersion = -1L
            while (!destroyed) {
                val port = EngineHost.port
                val logs = EngineHost.logs()
                val version = EngineHost.logVersion
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (port != enginePort) enginePort = port
                    if (version != lastLogVersion) {
                        lastLogVersion = version
                        engineLogs = logs.joinToString("\n")
                    }
                }
                Thread.sleep(200)
            }
        }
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
    logs: String,
    session: GeckoSession,
    geckoView: GeckoView,
) {
    if (port == null) {
        EngineBootScreen(logs)
        return
    }
    // 原生界面是主路径；「网页版」退回 M1 的 GeckoView 整页 /mobile/（附件上传、插件卡片等过渡期能力还在那里）。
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
        HanaApp(port = port, onOpenWeb = { webMode = true })
    }
}

@Composable
private fun EngineBootScreen(logs: String) {
    val scroll = rememberScrollState()
    // 等 layout 把 maxValue 更新后才滚，否则每次都停在上一版内容的底部。
    LaunchedEffect(logs) {
        snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(HanaTheme.Bg)
            .verticalScroll(scroll)
            .padding(start = 16.dp, top = 24.dp, end = 16.dp, bottom = 16.dp)
    ) {
        BasicText(
            text = logs.ifEmpty { "正在启动引擎…" },
            style = TextStyle(color = HanaTheme.TextLight, fontSize = 11.sp, lineHeight = 16.sp),
        )
    }
}
