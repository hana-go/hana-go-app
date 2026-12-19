package com.hanago.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var runtime: GeckoRuntime
    private lateinit var session: GeckoSession
    private lateinit var geckoView: GeckoView
    private lateinit var status: TextView
    private lateinit var statusScroll: ScrollView
    @Volatile
    private var destroyed = false

    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
        geckoView.visibility = View.INVISIBLE

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#3a3a3a"))
            setBackgroundColor(Color.parseColor("#f7f1e7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(32, 48, 32, 32)
            gravity = Gravity.TOP
        }
        statusScroll = ScrollView(this).apply {
            addView(status)
            setBackgroundColor(Color.parseColor("#f7f1e7"))
        }

        val root = FrameLayout(this).apply {
            addView(
                geckoView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                statusScroll,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(root)

        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        watch()
    }

    /** 轮询 EngineHost：刷日志；port 一出现就把 GeckoView 指到 /mobile/。 */
    private fun watch() {
        thread(name = "ui-watch") {
            var lastLogVersion = -1L
            var loadedPort = -1
            while (!destroyed) {
                val port = EngineHost.port
                val logs = EngineHost.logs()
                val version = EngineHost.logVersion
                val showGecko = port != null && port != loadedPort
                if (showGecko) loadedPort = port!!
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (version != lastLogVersion) {
                        lastLogVersion = version
                        status.text = logs.joinToString("\n")
                        statusScroll.post { statusScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                    if (showGecko) {
                        statusScroll.visibility = View.GONE
                        geckoView.visibility = View.VISIBLE
                        session.loadUri("http://127.0.0.1:$port/mobile/")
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
