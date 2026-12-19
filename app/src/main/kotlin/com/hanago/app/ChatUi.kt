package com.hanago.app

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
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
import androidx.compose.ui.platform.LocalContext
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

private val HanaColors = lightColorScheme(
    primary = Color(0xFF3F6690),
    onPrimary = Color.White,
    background = Color(0xFFF7F1E7),
    surface = Color(0xFFFFFBF3),
    onSurface = Color(0xFF2B2B2B),
    onSurfaceVariant = Color(0xFF6B6558),
    surfaceVariant = Color(0xFFEDE5D6),
)

private val UserBubbleBg = Color(0xFFDCE7F5)
private val OkGreen = Color(0xFF2E7D32)
private val ErrRed = Color(0xFFB3261E)

/**
 * 原生界面的根：引擎端口就绪后进来。
 * Checking（拿旧 cookie 试连）→ Login / Ready（会话列表 → 聊天）。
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

    MaterialTheme(colorScheme = HanaColors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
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
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
}

// ---- 登录 ----

@Composable
private fun LoginScreen(controller: ChatController) {
    var user by rememberSaveable { mutableStateOf("Local User") }
    // 密码不能用 rememberSaveable：那会进入系统保存的实例状态（Bundle → 磁盘）。
    var pass by remember { mutableStateOf("") }
    val submit = { if (pass.isNotEmpty()) controller.login(user.trim(), pass) }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Hana", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text("登录这台手机上的 Hana", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(28.dp))
        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("用户名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = pass,
            onValueChange = { pass = it },
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        controller.loginError?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = ErrRed, fontSize = 12.sp)
        }
        Spacer(Modifier.height(18.dp))
        Button(onClick = submit, enabled = pass.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text("登录")
        }
    }
}

// ---- 会话列表 ----

@Composable
private fun SessionListScreen(controller: ChatController, onOpenWeb: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("会话", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onOpenWeb) { Text("网页版", fontSize = 13.sp) }
            ConnectionDot(controller.connected)
        }
        controller.banner?.let {
            BannerText(it, onDismiss = { controller.dismissBanner() })
        }
        if (controller.sessions.isEmpty()) {
            CenteredStatus("还没有会话")
        } else {
            LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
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
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            ChatController.sessionTitle(s),
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        val tail = buildString {
            append("${s.messageCount} 条")
            formatModified(s.modified)?.let { append(" · $it") }
            if (s.isStreaming) append(" · 回复中")
        }
        Text(tail, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ConnectionDot(connected: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (connected) OkGreen else Color(0xFFBDB6A6))
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (connected) "已连接" else "未连接",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BannerText(text: String, onDismiss: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFFF6E3E0))
            .clickable(onClick = onDismiss)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 12.sp, color = ErrRed, modifier = Modifier.weight(1f))
        Text("知道了", fontSize = 12.sp, color = ErrRed)
    }
}

// ---- 聊天 ----

@Composable
private fun ChatScreen(controller: ChatController, session: HanaSession) {
    val listState = rememberLazyListState()
    var draft by rememberSaveable(session.path) { mutableStateOf("") }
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

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { controller.closeSession() }) { Text("‹ 返回", fontSize = 15.sp) }
            Column(Modifier.weight(1f)) {
                Text(
                    ChatController.sessionTitle(session),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ConnectionDot(controller.connected)
        }
        controller.banner?.let {
            BannerText(it) { controller.dismissBanner() }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(controller.items, key = { it.key }) { item -> ChatItemView(item) }
            if (live != null) {
                item(key = "live") { LiveTurnView(live) }
            }
            if (controller.streaming && live == null) {
                item(key = "waiting") {
                    Text("…", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (controller.loadingMessages) {
                item(key = "loading") {
                    Text("正在加载消息…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("发消息…", fontSize = 14.sp) },
                maxLines = 5,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = draft
                    draft = ""
                    controller.send(text)
                },
                enabled = draft.isNotBlank() && controller.connected && !controller.streaming,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text("发送")
            }
        }
    }
}

@Composable
private fun ChatItemView(item: ChatItem) {
    when (item) {
        is ChatItem.User -> UserBubble(item.text)
        is ChatItem.Assistant -> AssistantBlock(item.text, item.thinking, streaming = false)
        is ChatItem.Tool -> ToolBlock(item.name, item.argsJson, item.status, item.ok, item.error)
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

@Composable
private fun UserBubble(text: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier
                .padding(start = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(UserBubbleBg)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Text(text, fontSize = 15.sp, color = Color(0xFF1E2A3A))
        }
    }
}

@Composable
private fun AssistantBlock(text: String, thinking: String, streaming: Boolean) {
    Column(Modifier.fillMaxWidth().padding(end = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (thinking.isNotBlank()) ThinkingFold(thinking)
        if (text.isNotBlank() || streaming) {
            Text(
                text + if (streaming) " ▍" else "",
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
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
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clickable { expanded = !expanded },
        )
        if (expanded) {
            Text(
                thinking,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, top = 2.dp),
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
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🔧 $name", fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    running -> "进行中"
                    unknown -> "—"
                    succeeded -> "完成"
                    else -> "失败"
                },
                fontSize = 12.sp,
                color = when {
                    running || unknown -> MaterialTheme.colorScheme.onSurfaceVariant
                    succeeded -> OkGreen
                    else -> ErrRed
                },
            )
        }
        if (expanded) {
            argsJson?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it.take(600),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it.take(800),
                    fontSize = 11.sp,
                    color = ErrRed,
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
