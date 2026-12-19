package com.hanago.app

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hanago.app.data.CookiePersistence
import com.hanago.app.data.HanaClient
import com.hanago.app.data.HanaSession
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 落盘到 SharedPreferences 的 cookie（登录一次，下次启动免登录）。 */
class PrefsCookiePersistence(context: Context) : CookiePersistence {
    private val prefs = context.applicationContext.getSharedPreferences("hana_auth", Context.MODE_PRIVATE)

    override fun load(): List<String> = prefs.getStringSet("cookies", null)?.toList().orEmpty()

    override fun save(serialized: List<String>) {
        prefs.edit().putStringSet("cookies", HashSet(serialized)).apply()
    }
}

/**
 * 原生界面的根：引擎端口就绪后进来。
 * Checking（拿旧 cookie 试连）→ Login / Ready（会话列表 → 聊天）。
 * 视觉对齐 Hana 桌面端「新暖纸」主题（见 [HanaTheme]）。
 */
@Composable
fun HanaApp(port: Int, onOpenWeb: () -> Unit = {}) {
    val context = LocalContext.current
    val controller = remember(port) {
        ChatController(HanaClient("http://127.0.0.1:$port", PrefsCookiePersistence(context)))
    }
    LaunchedEffect(port) { controller.start() }
    DisposableEffect(port) {
        onDispose { controller.shutdown() }
    }

    MaterialTheme(colorScheme = HanaTheme.scheme) {
        Surface(Modifier.fillMaxSize(), color = HanaTheme.Bg) {
            when (controller.phase) {
                Phase.Checking -> CenteredStatus("正在连接…")
                Phase.Login -> LoginScreen(controller)
                Phase.Ready -> {
                    val cur = controller.current
                    if (cur == null) SessionListScreen(controller, onOpenWeb) else ChatScreen(controller, cur)
                }
            }
        }
    }
}

@Composable
private fun CenteredStatus(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = HanaTheme.TextMuted, fontSize = 14.sp)
    }
}

private val FieldShape = RoundedCornerShape(2.dp)

@Composable
private fun hanaFieldColors() = OutlinedTextFieldDefaults.colors(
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

// ---- 登录 ----

@Composable
private fun LoginScreen(controller: ChatController) {
    var user by rememberSaveable { mutableStateOf("Local User") }
    // 密码不能用 rememberSaveable：那会进入系统保存的实例状态（Bundle → 磁盘）。
    var pass by remember { mutableStateOf("") }
    val submit = { if (pass.isNotEmpty()) controller.login(user.trim(), pass) }

    Column(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Hana", fontSize = 34.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium, color = HanaTheme.Text, letterSpacing = 0.5.sp)
        Spacer(Modifier.height(6.dp))
        Text("登录这台手机上的 Hana", fontSize = 13.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(30.dp))
        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("用户名") },
            singleLine = true,
            shape = FieldShape,
            colors = hanaFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = pass,
            onValueChange = { pass = it },
            label = { Text("密码") },
            singleLine = true,
            shape = FieldShape,
            colors = hanaFieldColors(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        controller.loginError?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = HanaTheme.Danger, fontSize = 12.sp)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = submit,
            enabled = pass.isNotEmpty(),
            shape = FieldShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = HanaTheme.Accent,
                contentColor = HanaTheme.White,
                disabledContainerColor = HanaTheme.Border,
                disabledContentColor = HanaTheme.TextMuted,
            ),
            contentPadding = PaddingValues(vertical = 12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("登录", fontSize = 14.sp)
        }
    }
}

// ---- 会话列表（桌面侧栏样式：纸色更深一层 #EFE8DB）----

@Composable
private fun SessionListScreen(controller: ChatController, onOpenWeb: () -> Unit) {
    Column(Modifier.fillMaxSize().background(HanaTheme.Sidebar)) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Hana",
                fontSize = 18.sp,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Medium,
                color = HanaTheme.Text,
                letterSpacing = 0.6.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                "网页版",
                fontSize = 12.sp,
                color = HanaTheme.Accent,
                modifier = Modifier.clip(FieldShape).clickable(onClick = onOpenWeb).padding(horizontal = 8.dp, vertical = 6.dp),
            )
            Spacer(Modifier.width(4.dp))
            ConnectionDot(controller.connected)
            Spacer(Modifier.width(6.dp))
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(HanaTheme.Border))
        controller.banner?.let {
            BannerText(it, onDismiss = { controller.dismissBanner() })
        }
        if (controller.sessions.isEmpty()) {
            CenteredStatus("还没有会话")
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 6.dp, horizontal = 8.dp),
            ) {
                items(controller.sessions, key = { it.sessionId.ifEmpty { it.path } }) { s ->
                    SessionRow(s) { controller.openSession(s) }
                }
            }
        }
    }
}

@Composable
private fun SessionRow(s: HanaSession, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(2.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            ChatController.sessionTitle(s),
            fontSize = 13.sp,
            color = HanaTheme.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        val tail = buildString {
            append("${s.messageCount} 条")
            formatModified(s.modified)?.let { append(" · $it") }
            if (s.isStreaming) append(" · 回复中")
        }
        Text(tail, fontSize = 11.sp, color = HanaTheme.TextMuted)
    }
}

@Composable
private fun ConnectionDot(connected: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (connected) HanaTheme.Green else HanaTheme.TextMuted)
        )
        Spacer(Modifier.width(5.dp))
        Text(
            if (connected) "已连接" else "未连接",
            fontSize = 11.sp,
            color = HanaTheme.TextMuted,
        )
    }
}

@Composable
private fun BannerText(text: String, onDismiss: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clip(FieldShape)
            .background(Color(0x148B2C1F))
            .clickable(onClick = onDismiss)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 12.sp, color = HanaTheme.Danger, modifier = Modifier.weight(1f))
        Text("知道了", fontSize = 12.sp, color = HanaTheme.Danger)
    }
}

// ---- 聊天 ----

@Composable
private fun ChatScreen(controller: ChatController, session: HanaSession) {
    val listState = rememberLazyListState()
    var draft by rememberSaveable(session.path) { mutableStateOf("") }
    var fullCard by remember(session.path) { mutableStateOf<ChatItem.Card?>(null) }
    BackHandler { controller.closeSession() }

    // 有新内容（新条目 / 流式增量）就滚到底
    val live = controller.live
    LaunchedEffect(
        controller.items.size,
        live?.text?.length ?: 0,
        live?.thinking?.length ?: 0,
        live?.tools?.size ?: 0,
        controller.loadingMessages,
    ) {
        // 等这一帧完成 layout 再取条目总数，否则会停在倒数第二条。
        withFrameNanos { }
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0) {
            listState.animateScrollToItem(total - 1)
        }
    }

    Column(Modifier.fillMaxSize().background(HanaTheme.Bg).imePadding()) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(start = 2.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "‹ 返回",
                fontSize = 14.sp,
                color = HanaTheme.Accent,
                modifier = Modifier.clip(FieldShape).clickable { controller.closeSession() }.padding(horizontal = 10.dp, vertical = 8.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    ChatController.sessionTitle(session),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = HanaTheme.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        !controller.connected -> "未连接"
                        controller.streaming -> "正在回复…"
                        else -> "已连接"
                    },
                    fontSize = 11.sp,
                    color = HanaTheme.TextMuted,
                )
            }
            ConnectionDot(controller.connected)
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(HanaTheme.Border))
        controller.banner?.let {
            BannerText(it) { controller.dismissBanner() }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(controller.items, key = { it.key }) { item ->
                ChatItemView(controller, item) { fullCard = it }
            }
            if (live != null) {
                item(key = "live") { LiveTurnView(live) }
            }
            if (controller.streaming && live == null) {
                item(key = "waiting") {
                    Text("…", fontSize = 15.sp, color = HanaTheme.TextMuted)
                }
            }
            if (controller.loadingMessages) {
                item(key = "loading") {
                    Text("正在加载消息…", fontSize = 12.sp, color = HanaTheme.TextMuted)
                }
            }
        }

        CompositeInput(draft, onDraft = { draft = it }, controller)
    }

    fullCard?.let { card ->
        CardFullSurface(controller, card, onClose = { fullCard = null })
    }
}

@Composable
private fun CompositeInput(draft: String, onDraft: (String) -> Unit, controller: ChatController) {
    val canSend = draft.isNotBlank() && controller.connected && !controller.streaming
    val shape = RoundedCornerShape(6.dp) // 新暖纸 --radius-chat-surface: 6px
    Box(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 10.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Hairline, shape)
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f),
                textStyle = TextStyle(color = HanaTheme.Text, fontSize = 16.sp, lineHeight = 23.sp),
                cursorBrush = SolidColor(HanaTheme.Accent),
                maxLines = 5,
                decorationBox = { inner ->
                    Box {
                        if (draft.isEmpty()) {
                            Text("发消息…", fontSize = 16.sp, color = HanaTheme.TextMuted.copy(alpha = 0.55f))
                        }
                        inner()
                    }
                },
            )
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(2.dp)) // 桌面 .send-btn：30×30，方圆角
                    .background(if (canSend) HanaTheme.Accent else HanaTheme.OverlaySubtle)
                    .clickable(enabled = canSend) {
                        val text = draft
                        onDraft("")
                        controller.send(text)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("↑", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = if (canSend) HanaTheme.White else HanaTheme.TextMuted)
            }
        }
    }
}

@Composable
private fun ChatItemView(controller: ChatController, item: ChatItem, onOpenCard: (ChatItem.Card) -> Unit) {
    when (item) {
        is ChatItem.User -> UserBubble(item.text)
        is ChatItem.Assistant -> AssistantBlock(item.text, item.thinking, streaming = false)
        is ChatItem.Tool -> ToolBlock(item.name, item.argsJson, item.status, item.ok, item.error)
        is ChatItem.Card -> InlineCard(controller, item, onOpen = onOpenCard)
    }
}

@Composable
private fun LiveTurnView(live: LiveTurn) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (live.thinking.isNotBlank()) {
            ThinkingFold(live.thinking)
        }
        for (t in live.tools) {
            ToolBlock(
                name = t.name,
                argsJson = t.argsJson,
                status = t.status,
                ok = if (t.status == "running") null else t.status == "succeeded",
                error = t.error,
            )
        }
        if (live.text.isNotBlank()) {
            AssistantBlock(live.text, thinking = "", streaming = true)
        }
    }
}

/** 用户消息：桌面 `.messageUser` —— 右对齐、rgba(0,0,0,0.045) 底、8×16 内边距、4px 圆角（右下 2px）。 */
@Composable
private fun UserBubble(text: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier
                .padding(start = 36.dp)
                .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomEnd = 2.dp, bottomStart = 4.dp))
                .background(HanaTheme.UserBubble)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(text, fontSize = 15.sp, lineHeight = 24.sp, color = HanaTheme.Text)
        }
    }
}

/** 助手正文：桌面 `.messageAssistant` —— 无气泡、衬线（宋体）、15px / 1.75 行高、浓墨。 */
@Composable
private fun AssistantBlock(text: String, thinking: String, streaming: Boolean) {
    // 桌面 .messageGroupAssistant：padding-left 8px + margin-left 2px；.message 最大宽 92%
    Column(Modifier.fillMaxWidth(0.92f).padding(start = 10.dp, end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (thinking.isNotBlank()) ThinkingFold(thinking)
        if (text.isNotBlank() || streaming) {
            Text(
                text + if (streaming) " ▍" else "",
                fontFamily = FontFamily.Serif,
                fontSize = 15.sp,
                lineHeight = 26.sp,
                color = HanaTheme.Text,
            )
        }
    }
}

@Composable
private fun ThinkingFold(thinking: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column {
        Text(
            if (expanded) "▾ 思考过程" else "▸ 思考过程",
            fontSize = 12.sp,
            color = HanaTheme.TextMuted,
            modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 2.dp),
        )
        if (expanded) {
            Text(
                thinking,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = HanaTheme.TextMuted,
                modifier = Modifier.padding(start = 8.dp, top = 2.dp, bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun ToolBlock(name: String, argsJson: String?, status: String?, ok: Boolean?, error: String?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val running = status == "running"
    val unknown = status == null && ok == null
    val succeeded = ok ?: (status == "succeeded")
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(HanaTheme.ToolBg)
            .clickable { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "⚙ $name",
                fontSize = 12.sp,
                color = HanaTheme.TextMuted,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                when {
                    running -> "进行中"
                    unknown -> "—"
                    succeeded -> "完成"
                    else -> "失败"
                },
                fontSize = 12.sp,
                color = when {
                    running || unknown -> HanaTheme.TextMuted
                    succeeded -> HanaTheme.Green
                    else -> HanaTheme.Danger
                },
            )
        }
        if (expanded) {
            argsJson?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it.take(600),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 16.sp,
                    color = HanaTheme.TextMuted,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it.take(800),
                    fontSize = 11.sp,
                    color = HanaTheme.Danger,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

private val ModifiedFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun formatModified(iso: String?): String? {
    if (iso.isNullOrBlank()) return null
    return try {
        Instant.parse(iso).atZone(ZoneId.systemDefault()).format(ModifiedFmt)
    } catch (_: Throwable) {
        null
    }
}
