package com.hanago.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONObject
import java.util.UUID

/**
 * S2 表面容器：
 *  - [InlineCard]：时间线里内嵌的 show_card 卡片（对齐桌面 InteractiveCard：暖白卡底 + 发丝边 + 4px 圆角，宽度撑 94%）；
 *  - [CardFullSurface]：点展开后的全屏表面（viewport 模式，卡片填满可用区域）。
 *
 * 渲染内核用系统 WebView（S0 实测 Android 12 WebView 114 能跑真卡片与 message 桥；桌面也是 Chromium 内核，渲染 1:1）。
 * 拓扑与桌面一致：WebView 装载壳自带的宿主页 surface_host.html，里面 iframe 指向卡片的 HTTP 文档；
 * 宿主页实现 card:* 消息的最小应答集，并把 resize / openLink 通过 @JavascriptInterface 交给原生。
 */

private const val CARD_HEIGHT_CAP = 900

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HanaWebSurface(
    baseUrl: String,
    hostHtml: String,
    cookies: List<Pair<String, String>>,
    bridgeToken: String,
    modifier: Modifier = Modifier,
    onResize: (Int) -> Unit = {},
    onOpenLink: (String) -> Unit = {},
) {
    val currentResize by rememberUpdatedState(onResize)
    val currentOpenLink by rememberUpdatedState(onOpenLink)
    val main = remember { Handler(Looper.getMainLooper()) }
    val baseUri = remember(baseUrl) { Uri.parse(baseUrl) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            for ((name, value) in cookies) {
                try { cm.setCookie(baseUrl + "/", "$name=$value; Path=/") } catch (_: Throwable) {}
            }

            lateinit var web: WebView
            val bridge = SurfaceJsBridge(bridgeToken) { json ->
                main.post {
                    val o = try { JSONObject(json) } catch (_: Throwable) { return@post }
                    when (o.optString("type")) {
                        "resize" -> {
                            Log.d("HanaSurface", "resize h=${o.optInt("height", 0)} w=${o.optInt("width", 0)}")
                            currentResize(o.optInt("height", 0))
                        }
                        "msg" -> Log.d("HanaSurface", "card msg: ${o.optString("kind")}")
                        "diag" -> Log.d("HanaSurface", "diag ${o.optString("tag")} rect=${o.optJSONArray("rect")} win=${o.optJSONArray("win")} dpr=${o.optDouble("dpr", 0.0)} bodyH=${o.optInt("bodyH")}")
                        "openLink" -> o.optString("url").takeIf { it.isNotBlank() }?.let { currentOpenLink(it) }
                        "jsError" -> Log.w("HanaSurface", "host jsError: ${o.optString("message")} @${o.optInt("line")}")
                        "frameLoad" -> Log.d("HanaSurface", "frame load: ${o.optString("url")}")
                    }
                }
            }

            web = WebView(ctx).apply {
                // Compose 的 AndroidView 默认给视图套 WRAP_CONTENT 的 LayoutParams（社区同类问题一致）；
                // WebView 拿它算首帧视口，高度会塌成 0（html/body 的 100%、vh 全是 0），宿主页 body 又是
                // overflow:hidden，在流里的卡片 iframe 被整块裁掉 → 卡片内容区空白。显式 MATCH_PARENT 后正常。
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                settings.textZoom = 100
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // 宿主页是 http://127.0.0.1:port/，卡 iframe 是 sandbox（opaque origin）；不发第三方向 cookie，卡内子资源可能丢登录态
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        Log.d("HanaSurface", "pageFinished: $url")
                    }

                    override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                        Log.w("HanaSurface", "http ${errorResponse?.statusCode} ${request?.url}")
                    }

                    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                        Log.w("HanaSurface", "loadError ${error?.errorCode} ${request?.url} ${error?.description}")
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url ?: return false
                        val local = u.scheme == baseUri.scheme && u.host == baseUri.host && u.port == baseUri.port
                        if (local) return false
                        currentOpenLink(u.toString())
                        return true
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        // 渲染进程挂（OOM/崩溃）时默认会把整个 App 杀掉；摘掉这个 WebView 就好
                        (view?.parent as? ViewGroup)?.removeView(view)
                        try { view?.destroy() } catch (_: Throwable) {}
                        return true
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                        Log.d("HanaSurface", "console[${m?.messageLevel()}] ${m?.message()} @${m?.sourceId()}:${m?.lineNumber()}")
                        return true
                    }
                }
                addJavascriptInterface(bridge, "HanaSurface")
                tag = hostHtml
                // 宿主页与卡片同源（http://127.0.0.1:port），iframe 相对路径与 cookie 都直接生效
                loadDataWithBaseURL(baseUrl + "/", hostHtml, "text/html", "utf-8", null)
            }
            web
        },
        update = { web ->
            // 文档变了（重新注册）才重载；只是高度/尺寸变化不动它
            if (web.tag != hostHtml) {
                web.tag = hostHtml
                web.loadDataWithBaseURL(baseUrl + "/", hostHtml, "text/html", "utf-8", null)
            }
        },
        onRelease = { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            try { web.removeJavascriptInterface("HanaSurface") } catch (_: Throwable) {}
            try { web.stopLoading() } catch (_: Throwable) {}
            try { web.destroy() } catch (_: Throwable) {}
        },
    )
}

private class SurfaceJsBridge(private val token: String, private val onPayload: (String) -> Unit) {
    @JavascriptInterface
    fun onEvent(token: String, json: String) {
        if (token != this.token) return
        onPayload(json)
    }
}

/** 读 assets 里的宿主页模板并填入卡片 URL、尺寸模式、initial state 与桥令牌。 */
private fun cardHostHtml(context: Context, cardUrl: String, mode: String, initialStateJson: String?, bridgeToken: String): String {
    val tpl = context.assets.open("surface_host.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    return tpl
        .replace("__CARD_URL__", JSONObject.quote(cardUrl))
        .replace("__SIZING_MODE__", JSONObject.quote(mode))
        .replace("__INITIAL_STATE__", initialStateJson ?: "{}")
        .replace("__BRIDGE_TOKEN__", JSONObject.quote(bridgeToken))
}

private fun openExternal(context: Context, url: String) {
    // 只放行 http/https（原生这边再校一次，不依赖宿主页 JS）
    val scheme = try { Uri.parse(url).scheme?.lowercase() } catch (_: Throwable) { null }
    if (scheme != "http" && scheme != "https") return
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (_: Throwable) {
        // 没有浏览器等：静默忽略，卡片侧已得到 ok 应答
    }
}

/** 卡片注册结果：每次挂载先 PUT（有缓存），拿到可装载的文档。 */
@Composable
private fun rememberCardDocument(controller: ChatController, card: ChatItem.Card): Triple<CardDoc?, Boolean, Boolean> {
    var doc by remember(card.key) { mutableStateOf<CardDoc?>(null) }
    var failed by remember(card.key) { mutableStateOf(false) }
    var loading by remember(card.key) { mutableStateOf(true) }
    LaunchedEffect(card.key) {
        controller.cardDocument(card) { r ->
            r.onSuccess { doc = it; failed = false }
                .onFailure { failed = true }
            loading = false
        }
    }
    return Triple(doc, failed, loading)
}

@Composable
fun InlineCard(
    controller: ChatController,
    card: ChatItem.Card,
    onOpen: (ChatItem.Card) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val baseUrl = remember(controller) { controller.baseUrl }
    val cookies = remember(card.key) { controller.webCookies() }
    val (doc, failed, loading) = rememberCardDocument(controller, card)
    val bridgeToken = remember(doc?.url) { UUID.randomUUID().toString() }
    val hostHtml = remember(doc, context) {
        doc?.let { cardHostHtml(context, it.url, "content", it.initialStateJson, bridgeToken) }
    }
    var height by remember(card.key) { mutableIntStateOf(48) }

    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .weight(1f)
                .shadow(1.dp, RoundedCornerShape(4.dp), clip = false)
                .clip(RoundedCornerShape(4.dp))
                .background(HanaTheme.BgCard)
                .border(0.5.dp, HanaTheme.Border, RoundedCornerShape(4.dp))
        ) {
            when {
                hostHtml != null -> HanaWebSurface(
                    baseUrl = baseUrl,
                    hostHtml = hostHtml,
                    cookies = cookies,
                    bridgeToken = bridgeToken,
                    modifier = Modifier.fillMaxWidth().height(height.coerceIn(48, CARD_HEIGHT_CAP).dp),
                    onResize = { h -> if (h > 0) height = h },
                    onOpenLink = { openExternal(context, it) },
                )
                failed -> Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                    Text("卡片加载失败", fontSize = 12.sp, color = HanaTheme.Danger)
                }
                loading -> Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
                    Text("正在载入卡片…", fontSize = 12.sp, color = HanaTheme.TextMuted)
                }
            }
        }
        // 展开为全屏表面（桌面没有；放在卡片外，不挡卡片右上角的交互）
        Box(
            Modifier
                .width(22.dp)
                .padding(top = 2.dp)
                .clip(RoundedCornerShape(3.dp))
                .clickable { onOpen(card) }
                .padding(vertical = 2.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Text("⤢", fontSize = 13.sp, color = HanaTheme.TextMuted)
        }
    }
}

@Composable
fun CardFullSurface(
    controller: ChatController,
    card: ChatItem.Card,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val baseUrl = remember(controller) { controller.baseUrl }
    val cookies = remember(card.key) { controller.webCookies() }
    val (doc, failed, _) = rememberCardDocument(controller, card)
    val bridgeToken = remember(doc?.url) { UUID.randomUUID().toString() }
    val hostHtml = remember(doc, context) {
        doc?.let { cardHostHtml(context, it.url, "viewport", it.initialStateJson, bridgeToken) }
    }
    BackHandler(onBack = onClose)

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(HanaTheme.Bg)
                .systemBarsPadding(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "‹ 返回",
                    fontSize = 15.sp,
                    color = HanaTheme.Accent,
                    modifier = Modifier.clip(RoundedCornerShape(2.dp)).clickable(onClick = onClose).padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Text(
                    card.title.ifEmpty { "卡片" },
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Medium,
                    color = HanaTheme.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(HanaTheme.Border))
            when {
                hostHtml != null -> HanaWebSurface(
                    baseUrl = baseUrl,
                    hostHtml = hostHtml,
                    cookies = cookies,
                    bridgeToken = bridgeToken,
                    modifier = Modifier.fillMaxSize(),
                    onOpenLink = { openExternal(context, it) },
                )
                failed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("卡片加载失败", fontSize = 13.sp, color = HanaTheme.Danger)
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在载入卡片…", fontSize = 13.sp, color = HanaTheme.TextMuted)
                }
            }
        }
    }
}
