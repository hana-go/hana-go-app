package com.hanago.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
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
import com.hanago.app.data.HanaClient
import com.hanago.app.data.HanaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 原生界面的根：初始化完成、引擎端口就绪后进来。
 * Checking（拉会话列表）→ Failed（连不上，可重试） / Ready（会话列表 → 聊天）。
 * 鉴权靠 loopback token，没有登录页。视觉对齐 Hana 桌面端主题（见 [HanaTheme]）。
 */
@Composable
fun HanaApp(
    port: Int,
    token: String,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    glassUi: Boolean,
    onGlassUi: (Boolean) -> Unit,
    enginePhase: EnginePhase,
    engineProgress: Int?,
    engineError: String?,
    engineLogs: String,
    onRetryEngine: () -> Unit,
    onStartEngine: () -> Unit,
    onOpenWeb: () -> Unit = {},
) {
    val client = remember(port, token) { HanaClient("http://127.0.0.1:$port", token) }
    val controller = remember(port, token) { ChatController(client) }
    LaunchedEffect(port, token) { controller.start() }
    DisposableEffect(port, token) {
        onDispose { controller.shutdown() }
    }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var settingsOpen by rememberSaveable { mutableStateOf(false) }

    MaterialTheme(colorScheme = HanaTheme.scheme) {
        Surface(Modifier.fillMaxSize(), color = HanaTheme.Bg) {
            // 阶段切换（连接中 / 失败 / 主界面）：淡入淡出
            val phasePage: String = when (controller.phase) {
                Phase.Ready -> "main"
                Phase.Failed -> "failed"
                else -> "checking"
            }
            Box(Modifier.fillMaxSize()) {
                AnimatedContent(
                    targetState = phasePage,
                    transitionSpec = {
                        fadeIn(hanaTween(HanaMotionSlow)) togetherWith fadeOut(hanaTween(HanaMotionInstant))
                    },
                    label = "phasePage",
                ) { page ->
                    when (page) {
                        "checking" -> CenteredStatus("正在连接…")
                        "failed" -> FailedScreen(controller)
                        else -> {
                            ModalNavigationDrawer(
                                drawerState = drawerState,
                                drawerContent = {
                                    SessionDrawer(
                                        controller = controller,
                                        closeDrawer = { scope.launch { drawerState.close() } },
                                        onOpenSettings = { settingsOpen = true },
                                    )
                                },
                            ) {
                                // 新会话页 ↔ 聊天页：淡入 + 轻微滑入（进去从右，回新会话页从左）
                                AnimatedContent(
                                    targetState = controller.current,
                                    transitionSpec = {
                                        val dir = if (targetState != null) 1 else -1
                                        (fadeIn(hanaTween(HanaMotionSlow)) +
                                            slideInHorizontally(hanaTween(HanaMotionSlow)) { dir * it / 16 }) togetherWith
                                            fadeOut(hanaTween(HanaMotionFast))
                                    },
                                    label = "sessionPage",
                                ) { shown ->
                                    if (shown != null) {
                                        ChatScreen(controller, shown)
                                    } else {
                                        NewSessionScreen(controller, onOpenList = { scope.launch { drawerState.open() } })
                                    }
                                }
                            }
                            // 返回键只留这一处：抽屉开着先收抽屉，否则关当前会话回新会话页。
                            // （BackHandler 的优先级按回调加入的先后算，统一写一个处理器就不跟 ChatScreen 抢）
                            BackHandler(enabled = !drawerState.isClosed || controller.current != null) {
                                if (!drawerState.isClosed) scope.launch { drawerState.close() } else controller.closeSession()
                            }
                        }
                    }
                }
                // 设置是盖在主界面之上的浮层：浅滑入 + 淡入、浅滑出 + 淡出（对称，250ms）。
                // 整页宽度位移太远（退出一跑就是全屏，像硬切），只挪 1/8 屏宽；底色相同，全靠位移 + 淡入淡出带出层次
                AnimatedVisibility(
                    visible = settingsOpen,
                    enter = slideInHorizontally(hanaTween(HanaMotionSlow)) { it / 8 } +
                        fadeIn(hanaTween(HanaMotionSlow)),
                    exit = slideOutHorizontally(hanaTween(HanaMotionSlow)) { it / 8 } +
                        fadeOut(hanaTween(HanaMotionSlow)),
                ) {
                    // 盖层吃掉指针事件：否则设置页空白区、滑入时露出的地带会把点按漏给底下仍在组合的聊天页
                    Box(
                        Modifier.fillMaxSize().pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        }
                    ) {
                        SettingsScreen(
                            client = client,
                            onClose = { settingsOpen = false },
                            themeMode = themeMode,
                            onThemeMode = onThemeMode,
                            glassUi = glassUi,
                            onGlassUi = onGlassUi,
                            port = port,
                            phase = enginePhase,
                            progress = engineProgress,
                            error = engineError,
                            logs = engineLogs,
                            onRetryEngine = onRetryEngine,
                            onStartEngine = onStartEngine,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FailedScreen(controller: ChatController) {
    Column(
        Modifier.fillMaxSize().background(HanaTheme.Bg).padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("连不上本机引擎", fontSize = 15.sp, color = HanaTheme.Text)
        controller.failure?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontSize = 12.sp, color = HanaTheme.TextMuted)
        }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = { controller.retry() },
            shape = FieldShape,
            colors = ButtonDefaults.buttonColors(containerColor = HanaTheme.Accent, contentColor = HanaTheme.White),
        ) {
            Text("重试", fontSize = 14.sp)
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

// ---- 新会话页（默认落地，照桌面端：头像 + 招呼 + 助手横条 + 输入框）----

@Composable
private fun NewSessionScreen(controller: ChatController, onOpenList: () -> Unit) {
    val agents = controller.agents
    val sel = agents.firstOrNull { it.id == controller.selectedAgentId } ?: agents.firstOrNull()
    val selName = sel?.name ?: "Hana"
    var draft by rememberSaveable { mutableStateOf("") }

    Column(Modifier.fillMaxSize().background(HanaTheme.Bg).imePadding()) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(start = 2.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "会话",
                fontSize = 14.sp,
                color = HanaTheme.Accent,
                modifier = Modifier
                    .clip(FieldShape)
                    .clickable { onOpenList() }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
            Spacer(Modifier.weight(1f))
            ConnectionDot(controller.connected)
        }
        controller.banner?.let {
            BannerText(it) { controller.dismissBanner() }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(HanaTheme.BgCard)
                    .border(1.dp, HanaTheme.Border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    agentMark(selName),
                    fontFamily = FontFamily.Serif,
                    fontSize = 26.sp,
                    color = HanaTheme.Text,
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "要做什么，交给 $selName 吧",
                fontFamily = FontFamily.Serif,
                fontSize = 18.sp,
                color = HanaTheme.Text,
            )
            if (agents.size > 1) {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    agents.forEach { a ->
                        val on = a.id == sel?.id
                        Text(
                            a.name,
                            fontSize = 12.sp,
                            color = if (on) HanaTheme.Accent else HanaTheme.TextMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (on) HanaTheme.BgCard else Color.Transparent)
                                .border(1.dp, if (on) HanaTheme.Accent else HanaTheme.Border, RoundedCornerShape(14.dp))
                                .clickable { controller.selectAgent(a.id) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            if (sel?.memoryMasterEnabled != false) {
                Spacer(Modifier.height(10.dp))
                Text("◇ 记忆开", fontSize = 11.sp, color = HanaTheme.TextMuted)
            }
        }
        CompositeInput(
            draft = draft,
            onDraft = { draft = it },
            controller = controller,
            onSend = { text ->
                draft = ""
                controller.startNewSession(text)
            },
            allowAttach = false,
        )
    }
}

/** 头像占位：Hanako 用「花」，其他用名字首字。 */
private fun agentMark(name: String): String =
    if (name.equals("Hanako", ignoreCase = true)) "花" else name.take(1).ifEmpty { "花" }

// ---- 会话列表（桌面侧栏样式：纸色更深一层 #EFE8DB）----

@Composable
private fun SessionDrawer(controller: ChatController, closeDrawer: () -> Unit, onOpenSettings: () -> Unit) {
    // 抽屉只圆右侧两角，半径跟全局圆角控制（雷霆大圆角开关）走
    val r = HanaRadiusDp
    ModalDrawerSheet(
        modifier = Modifier.width(300.dp),
        drawerShape = RoundedCornerShape(topEnd = r, bottomEnd = r),
    ) {
        SessionDrawerBody(controller, closeDrawer, onOpenSettings)
    }
}

@Composable
private fun SessionDrawerBody(controller: ChatController, closeDrawer: () -> Unit, onOpenSettings: () -> Unit) {
    Column(Modifier.fillMaxSize().background(HanaTheme.Sidebar)) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "HanaAgent",
                fontSize = 20.sp,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Medium,
                color = HanaTheme.Text,
                letterSpacing = 0.6.sp,
                modifier = Modifier.weight(1f),
            )
            if (controller.creatingSession) {
                Text("新建中…", fontSize = 12.sp, color = HanaTheme.TextMuted, modifier = Modifier.padding(horizontal = 8.dp))
            } else {
                Text(
                    "＋ 新对话",
                    fontSize = 13.sp,
                    color = HanaTheme.Accent,
                    modifier = Modifier
                        .clip(FieldShape)
                        .clickable {
                            controller.closeSession()
                            closeDrawer()
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            ConnectionDot(controller.connected)
            Spacer(Modifier.width(6.dp))
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(HanaTheme.Border))
        controller.banner?.let {
            BannerText(it, onDismiss = { controller.dismissBanner() })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (controller.sessions.isEmpty()) {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("还没有会话", fontSize = 14.sp, color = HanaTheme.TextMuted)
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = {
                            controller.closeSession()
                            closeDrawer()
                        },
                        enabled = !controller.creatingSession,
                        shape = FieldShape,
                        colors = ButtonDefaults.buttonColors(containerColor = HanaTheme.Accent, contentColor = HanaTheme.White),
                    ) {
                        Text("新建会话", fontSize = 14.sp)
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 6.dp, horizontal = 8.dp),
                    overscrollEffect = null,
                ) {
                    items(controller.sessions, key = { it.sessionId.ifEmpty { it.path } }) { s ->
                        SessionRow(s) {
                            controller.openSession(s)
                            closeDrawer()
                        }
                    }
                }
            }
        }
        // 设置入口：桌面在侧边角落，这里放抽屉右下角
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            Row(
                Modifier
                    .clip(FieldShape)
                    .hanaClickable {
                        closeDrawer()
                        onOpenSettings()
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("⚙", fontSize = 15.sp, color = HanaTheme.TextMuted)
                Spacer(Modifier.width(6.dp))
                Text("设置", fontSize = 13.sp, color = HanaTheme.TextLight)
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
            overscrollEffect = null,
        ) {
            items(controller.items, key = { it.key }) { item ->
                // 新到的条目淡入；条目增删引起的位移跟着缓动（placement）
                Box(
                    Modifier.animateItem(
                        fadeInSpec = hanaTween(HanaMotionSlow),
                        placementSpec = hanaTween(HanaMotionFast),
                        fadeOutSpec = hanaTween(HanaMotionFast),
                    )
                ) {
                    ChatItemView(controller, item) { fullCard = it }
                }
            }
            if (live != null) {
                item(key = "live") {
                    Box(Modifier.animateItem(fadeInSpec = hanaTween(HanaMotionSlow))) { LiveTurnView(live) }
                }
            }
            if (controller.streaming && live == null) {
                item(key = "waiting") {
                    Box(Modifier.animateItem(fadeInSpec = hanaTween(HanaMotionInstant))) {
                        Text("…", fontSize = 15.sp, color = HanaTheme.TextMuted)
                    }
                }
            }
            if (controller.loadingMessages) {
                item(key = "loading") {
                    Box(Modifier.animateItem(fadeInSpec = hanaTween(HanaMotionInstant))) {
                        Text("正在加载消息…", fontSize = 12.sp, color = HanaTheme.TextMuted)
                    }
                }
            }
        }

        ApprovalBar(controller)
        CompositeInput(draft, onDraft = { draft = it }, controller)
    }

    fullCard?.let { card ->
        CardFullSurface(controller, card, onClose = { fullCard = null })
    }
}

/** 审批条：会话处于「先问」模式时，write / exec_command 这类工具等用户同意才执行。 */
@Composable
private fun ApprovalBar(controller: ChatController) {
    val c = controller.pendingConfirm ?: return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 10.dp, top = 4.dp)
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Border, HanaRadius)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            c.title.ifBlank { "需要你确认" },
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = HanaTheme.Text,
        )
        if (c.body.isNotBlank()) {
            Text(c.body, fontSize = 12.sp, color = HanaTheme.TextMuted, modifier = Modifier.padding(top = 2.dp))
        }
        val subject = listOf(c.subjectLabel, c.subjectDetail).filter { it.isNotBlank() }.joinToString(" · ")
        if (subject.isNotBlank()) {
            Text(
                subject,
                fontSize = 12.sp,
                color = HanaTheme.TextMuted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            HanaSecondaryButton(text = c.rejectLabel, enabled = !controller.confirming, onClick = { controller.resolveConfirm(false) })
            HanaPrimaryButton(text = c.confirmLabel, enabled = !controller.confirming, onClick = { controller.resolveConfirm(true) })
        }
    }
}

@Composable
private fun CompositeInput(
    draft: String,
    onDraft: (String) -> Unit,
    controller: ChatController,
    onSend: (String) -> Unit = { controller.send(it) },
    allowAttach: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 系统文件选择器：选中后在 IO 里读字节，交给 controller 传到会话的 session-files
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        // 一个协程顺序读：每个文件的 base64 拷贝都是几十 MB，并发读多选原图会把进程撑爆。
        scope.launch {
            for (uri in uris) {
                val (picked, err) = withContext(Dispatchers.IO) { readPickedFile(context, uri) }
                if (picked == null) {
                    controller.reportBanner(err ?: "选中的文件读不出来")
                } else {
                    controller.attach(picked.first, picked.second, picked.third)
                }
            }
        }
    }
    val attachments = controller.pendingAttachments
    val uploading = controller.uploading
    val canSend = (draft.isNotBlank() || (allowAttach && attachments.isNotEmpty())) && controller.connected && !controller.streaming && uploading == 0 && !controller.creatingSession
    val shape = RoundedCornerShape(6.dp) // 新暖纸 --radius-chat-surface: 6px
    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 10.dp)) {
        if (attachments.isNotEmpty() || uploading > 0) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                attachments.forEach { f ->
                    Row(
                        Modifier
                            .clip(HanaRadius)
                            .background(HanaTheme.BgCard)
                            .border(1.dp, HanaTheme.Border, HanaRadius)
                            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (f.label.length > 16) f.label.take(15) + "…" else f.label,
                            fontSize = 11.sp,
                            color = HanaTheme.TextMuted,
                            maxLines = 1,
                        )
                        Text(
                            "✕",
                            fontSize = 11.sp,
                            color = HanaTheme.TextMuted,
                            modifier = Modifier
                                .clip(HanaRadius)
                                .clickable { controller.removeAttachment(f.fileId) }
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                }
                if (uploading > 0) Text("上传中…", fontSize = 11.sp, color = HanaTheme.TextMuted)
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Hairline, shape)
                .padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .clickable(enabled = controller.connected && allowAttach) { picker.launch(arrayOf("*/*")) },
                contentAlignment = Alignment.Center,
            ) {
                Text("＋", fontSize = 18.sp, color = HanaTheme.TextMuted)
            }
            Spacer(Modifier.width(2.dp))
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
                        onSend(text)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("↑", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = if (canSend) HanaTheme.White else HanaTheme.TextMuted)
            }
        }
    }
}

/** 附件上限：服务端 upload-blob 对文档类 base64 上限 12 MiB 字符，换算原始约 9 MiB。 */
private const val MAX_ATTACHMENT_BYTES = 9 * 1024 * 1024

/** 服务端 upload-blob 收的 mime（1.5.118）；text 开头的归成 text/plain，不认识的当二进制传，视频不收。 */
private val ATTACHMENT_MIMES = setOf(
    "image/png", "image/jpeg", "image/gif", "image/webp",
    "audio/mpeg", "audio/mp3", "audio/wav", "audio/x-wav", "audio/mp4", "audio/ogg", "audio/webm", "audio/flac", "audio/aac",
    "application/pdf", "text/plain", "text/markdown", "text/csv", "application/json", "application/xml", "text/xml",
    "application/rtf", "application/zip",
    "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/octet-stream",
)

private fun normalizeAttachmentMime(raw: String?): String? {
    val m = raw?.lowercase().orEmpty()
    if (m.startsWith("video/")) return null
    if (m.startsWith("text/")) return "text/plain"
    return if (m in ATTACHMENT_MIMES) m else "application/octet-stream"
}

/**
 * 读系统文件选择器选中的文件：返回 (文件, null) 或 (null, 一句提示)。
 * 文件 = (文件名, mime, 字节)；大小卡在 9 MiB 内，免得 OOM / 被服务端拒。
 */
private fun readPickedFile(context: Context, uri: Uri): Pair<Triple<String, String, ByteArray>?, String?> {
    try {
        var name = ""
        var declaredSize = -1L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) c.getString(nameIdx)?.let { name = it }
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) declaredSize = c.getLong(sizeIdx)
                }
            }
        } catch (_: Throwable) {
        }
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "file"
        if (declaredSize > MAX_ATTACHMENT_BYTES) return null to "文件太大了（上限 9 MB）"
        val mime = normalizeAttachmentMime(context.contentResolver.getType(uri)) ?: return null to "视频暂不支持作为附件"
        val stream = context.contentResolver.openInputStream(uri) ?: return null to "选中的文件读不出来"
        val bytes = stream.use { readBounded(it, MAX_ATTACHMENT_BYTES) } ?: return null to "文件太大了（上限 9 MB）"
        if (bytes.isEmpty()) return null to "这个文件是空的"
        return Triple(name, mime, bytes) to null
    } catch (_: Throwable) {
        return null to "选中的文件读不出来"
    }
}

/** 最多读 max 字节；超过就返回 null（不先分配完再发现太大，SIZE 报不准的 provider 也挡得住）。 */
private fun readBounded(input: InputStream, max: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (out.size() + n > max) return null
        out.write(buf, 0, n)
    }
    return out.toByteArray()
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
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(hanaTween(HanaMotionFast)) + fadeIn(hanaTween(HanaMotionInstant)),
            exit = shrinkVertically(hanaTween(HanaMotionFast)) + fadeOut(hanaTween(HanaMotionInstant)),
        ) {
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
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(hanaTween(HanaMotionFast)) + fadeIn(hanaTween(HanaMotionInstant)),
            exit = shrinkVertically(hanaTween(HanaMotionFast)) + fadeOut(hanaTween(HanaMotionInstant)),
        ) {
            Column {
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
