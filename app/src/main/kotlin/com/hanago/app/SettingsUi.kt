package com.hanago.app

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.hanago.app.data.HanaClient
import com.hanago.app.data.SettingsContribution
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/**
 * 设置页（docs/design/settings.md）。
 *
 * 照桌面的分页形式：左边是分组导航（「应用」组）+ 顶部搜索，点条目进详情页；
 * 宽屏（≥600dp，展开的折叠屏 / 平板）左栏常驻 + 右栏详情，窄屏是列表 ↔ 详情两页。
 * 形态切换只靠 selectedId / detailShown 两个状态：窄屏在详情时展开 → 双栏高亮同一条目；
 * 宽屏合上 → 留在当前条目的详情页。
 */

internal data class SettingsEntry(
    val id: String,
    val group: String,
    val title: String,
    val aliases: List<String>,
)

/** 壳自己的设置条目。分组名照桌面（「我与助手」在前，「应用」在后）。 */
private val CORE_ENTRIES = listOf(
    SettingsEntry(
        "me", "我与助手", "我",
        listOf("me", "profile", "name", "userprofile", "usage", "我", "名字", "关于你", "用量"),
    ),
    SettingsEntry(
        "agent", "我与助手", "助手",
        listOf("agent", "identity", "memory", "experience", "助手", "记忆", "经验", "人格", "工具"),
    ),
    SettingsEntry(
        "appearance", "应用", "外观",
        listOf("theme", "appearance", "dark", "light", "color", "glass", "主题", "外观", "颜色", "深色", "浅色", "玻璃", "圆角", "液态玻璃"),
    ),
    SettingsEntry(
        "models", "应用", "模型与服务商",
        listOf("model", "models", "provider", "api", "key", "api key", "模型", "服务商", "主模型", "密钥"),
    ),
    SettingsEntry(
        "engine", "应用", "引擎",
        listOf("engine", "status", "logs", "log", "引擎", "状态", "日志", "下载", "重启"),
    ),
    SettingsEntry(
        "permissions", "应用", "权限",
        listOf("permission", "permissions", "notification", "notifications", "权限", "通知"),
    ),
    SettingsEntry(
        "about", "应用", "关于",
        listOf("about", "version", "关于", "版本"),
    ),
)

/** 搜索：标题 / 别名，大小写不敏感。与桌面一样搜到就直接跳条目。 */
internal fun filterSettingsEntries(entries: List<SettingsEntry>, query: String): List<SettingsEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return entries
    return entries.filter { e ->
        e.title.lowercase().contains(q) || e.aliases.any { it.lowercase().contains(q) }
    }
}

/** 设置页要用到的壳侧状态与回调，一次性传给各详情页。 */
internal class SettingsEnv(
    val client: HanaClient,
    val themeMode: ThemeMode,
    val onThemeMode: (ThemeMode) -> Unit,
    val glassUi: Boolean,
    val onGlassUi: (Boolean) -> Unit,
    val port: Int?,
    val phase: EnginePhase,
    val progress: Int?,
    val error: String?,
    val logs: String,
    val onRetryEngine: () -> Unit,
    val onStartEngine: () -> Unit,
    val contributions: List<SettingsContribution>,
    val onContributionSaved: (String, JSONObject) -> Unit,
)

/**
 * 设置页的全局底部提示：任何一处保存成功后写一条「已自动保存」，失败写一条错误，
 * 由 [SettingsScreen] 根 Box 里的 [SettingsNoticeBar] 统一显示、1.8 秒后自动消失。
 * 样式照桌面版：每改一步就自动存，底部一行小字告诉用户已经存了。
 *
 * [seq] 每次触发 +1：同一个「已自动保存」连着出现两次也能重新计时；[dismiss] 用 seq 对比，
 * 旧提示的计时器不会把新提示提前关掉。
 */
internal object SettingsNotice {
    var text by mutableStateOf<String?>(null)
        private set
    var isError by mutableStateOf(false)
        private set
    var seq by mutableStateOf(0)
        private set

    fun saved(text: String = "已自动保存") {
        this.text = text
        isError = false
        seq += 1
    }

    fun failed(message: String) {
        text = "保存失败：$message"
        isError = true
        seq += 1
    }

    fun dismiss(seq: Int) {
        if (seq == this.seq) text = null
    }
}

/** 底部居中的一条小字提示（成功 / 失败共用，颜色区分）；盖在设置浮层最外层之上。 */
@Composable
private fun SettingsNoticeBar(modifier: Modifier = Modifier) {
    val text = SettingsNotice.text ?: return
    val seq = SettingsNotice.seq
    val error = SettingsNotice.isError
    LaunchedEffect(seq) {
        delay(1800)
        SettingsNotice.dismiss(seq)
    }
    Box(modifier.padding(bottom = 16.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            fontSize = 12.5.sp,
            color = if (error) HanaTheme.Danger else HanaTheme.TextMuted,
            modifier = Modifier
                .clip(HanaRadius)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Border, HanaRadius)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
fun SettingsScreen(
    client: HanaClient,
    onClose: () -> Unit,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    glassUi: Boolean,
    onGlassUi: (Boolean) -> Unit,
    port: Int?,
    phase: EnginePhase,
    progress: Int?,
    error: String?,
    logs: String,
    onRetryEngine: () -> Unit,
    onStartEngine: () -> Unit,
) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailShown by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }

    // 退出设置页（整块被移除组合）时把还亮着的底部提示清掉：不然下次再进来会闪一下上一次的旧提示。
    // 只清「自己见过的那一条」（seq 相同才清），别把别人刚弹出的新提示误收掉。
    DisposableEffect(Unit) {
        onDispose { SettingsNotice.dismiss(SettingsNotice.seq) }
    }

    var contributions by remember { mutableStateOf<List<SettingsContribution>>(emptyList()) }
    LaunchedEffect(client) {
        contributions = withContext(Dispatchers.IO) {
            try {
                client.listSettingsContributions()
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    // 应用（Hana v2 Apps）的设置贡献：schema 型的才列出来（通用表单能画）；app-ui / native 型先不列
    val appEntries = remember(contributions) {
        contributions
            .filter { it.kind == "schema" && it.schema != null }
            .map { SettingsEntry("app:${it.id}", "应用", it.title, listOf(it.title)) }
    }
    val entries = CORE_ENTRIES + appEntries
    val active = entries.firstOrNull { it.id == selectedId } ?: entries.first()
    val shown = filterSettingsEntries(entries, query)
    val env = SettingsEnv(
        client = client,
        themeMode = themeMode,
        onThemeMode = onThemeMode,
        glassUi = glassUi,
        onGlassUi = onGlassUi,
        port = port,
        phase = phase,
        progress = progress,
        error = error,
        logs = logs,
        onRetryEngine = onRetryEngine,
        onStartEngine = onStartEngine,
        contributions = contributions,
        // 应用设置保存成功后把新值写回列表里的那一份：不然离开再进来会回到旧值，再保存会把旧值盖回去
        onContributionSaved = { id, values ->
            contributions = contributions.map { if (it.id == id) it.copy(values = values) else it }
        },
    )

    BoxWithConstraints(Modifier.fillMaxSize().background(HanaTheme.Bg).imePadding()) {
        val wide = maxWidth >= 600.dp
        BackHandler {
            if (!wide && detailShown) detailShown = false else onClose()
        }

        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.width(260.dp).fillMaxHeight().background(HanaTheme.Sidebar)) {
                    SettingsNavHeader(onClose = onClose)
                    SettingsSearchField(query, { query = it })
                    Spacer(Modifier.height(6.dp))
                    SettingsNavList(shown, active.id, showSelection = true) { selectedId = it; detailShown = true }
                }
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(HanaTheme.Border))
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // 右栏换条目：淡入淡出（hana-style §1）
                    AnimatedContent(
                        targetState = active.id,
                        transitionSpec = {
                            fadeIn(hanaTween(HanaMotionSlow)) togetherWith fadeOut(hanaTween(HanaMotionFast))
                        },
                        label = "settingsDetail",
                    ) { id ->
                        val e = entries.firstOrNull { it.id == id } ?: active
                        SettingsDetailPage(e, env, showBack = false, onBack = {})
                    }
                }
            }
        } else {
            // 窄屏列表 ↔ 详情：淡入 + 轻微滑入（进详情从右，回列表从左）
            AnimatedContent(
                targetState = detailShown,
                transitionSpec = {
                    val dir = if (targetState) 1 else -1
                    (fadeIn(hanaTween(HanaMotionSlow)) +
                        slideInHorizontally(hanaTween(HanaMotionSlow)) { dir * it / 16 }) togetherWith
                        fadeOut(hanaTween(HanaMotionFast))
                },
                label = "settingsPage",
            ) { shownDetail ->
                if (shownDetail) {
                    SettingsDetailPage(active, env, showBack = true, onBack = { detailShown = false })
                } else {
                    Column(Modifier.fillMaxSize()) {
                        SettingsNavHeader(onClose = onClose)
                        SettingsSearchField(query, { query = it })
                        Spacer(Modifier.height(6.dp))
                        // 窄屏列表不保留「上次点的那个」高亮，只做按下反馈
                        SettingsNavList(shown, active.id, showSelection = false) { selectedId = it; detailShown = true }
                    }
                }
            }
        }
        // 最后画：盖在左右两栏 / 详情页之上
        SettingsNoticeBar(Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun SettingsNavHeader(onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "设置",
            fontSize = 20.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Medium,
            color = HanaTheme.Text,
            modifier = Modifier.weight(1f),
        )
        Box(
            Modifier.clip(HanaRadius).hanaClickable { onClose() }.padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", fontSize = 15.sp, color = HanaTheme.TextMuted)
        }
    }
}

/** 「搜索设置」框：桌面导航顶部那一条。 */
@Composable
private fun SettingsSearchField(query: String, onQueryChange: (String) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, if (focused) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text("搜索设置", fontSize = 13.1.sp, color = HanaTheme.TextMuted.copy(alpha = 0.55f))
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(color = HanaTheme.Text, fontSize = 13.1.sp),
                    cursorBrush = SolidColor(HanaTheme.Accent),
                    interactionSource = source,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    Modifier.clip(HanaRadius).hanaClickable { onQueryChange("") }.padding(start = 6.dp),
                ) {
                    Text("✕", fontSize = 12.sp, color = HanaTheme.TextMuted)
                }
            }
        }
    }
}

/** 分组导航列表（桌面左栏）。搜索命中时仍按分组头部展示。
 * [showSelection]：宽屏时左栏常驻，高亮当前条目（「现在在哪」）；窄屏列表是整页，不保留上次选中的高亮，只做按下反馈。 */
@Composable
private fun SettingsNavList(
    entries: List<SettingsEntry>,
    activeId: String,
    showSelection: Boolean,
    onPick: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp)) {
        if (entries.isEmpty()) {
            Text("没有找到匹配的设置", fontSize = 12.5.sp, color = HanaTheme.TextMuted, modifier = Modifier.padding(12.dp))
            return@Column
        }
        var lastGroup: String? = null
        entries.forEach { entry ->
            if (entry.group != lastGroup) {
                if (lastGroup != null) Spacer(Modifier.height(10.dp))
                Text(
                    entry.group,
                    fontSize = 11.5.sp,
                    color = HanaTheme.TextMuted,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 4.dp),
                )
                lastGroup = entry.group
            }
            val selected = showSelection && entry.id == activeId
            val source = remember { MutableInteractionSource() }
            val pressed by source.collectIsPressedAsState()
            val bg by animateColorAsState(
                targetValue = when {
                    selected -> HanaTheme.AccentLight
                    pressed -> HanaTheme.OverlayMedium
                    else -> Color.Transparent
                },
                animationSpec = hanaTween(HanaMotionInstant),
                label = "settingsNavBg",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) HanaTheme.Accent else HanaTheme.Text,
                animationSpec = hanaTween(HanaMotionInstant),
                label = "settingsNavFg",
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(HanaRadius)
                    .background(bg)
                    .clickable(interactionSource = source, indication = null, onClick = { onPick(entry.id) })
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    entry.title,
                    fontSize = 13.1.sp,
                    color = fg,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---- 详情页外层 ----

@Composable
private fun SettingsDetailPage(entry: SettingsEntry, env: SettingsEnv, showBack: Boolean, onBack: () -> Unit) {
    val scroll = rememberScrollState()
    // 「历史版本」是「关于」底下的子页：进去时页面标题与顶部返回链接跟着换（看上去就是一页「历史版本」）
    var aboutHistory by rememberSaveable { mutableStateOf(false) }
    val inHistory = entry.id == "about" && aboutHistory
    // 进历史页时回到顶部（关于页可能滑到下面才点的「历史版本」），退回关于页时把原来的滚动位置还回去
    var aboutScroll by remember { mutableStateOf(0) }
    LaunchedEffect(inHistory) {
        if (inHistory) {
            aboutScroll = scroll.value
            scroll.scrollTo(0)
        } else if (aboutScroll > 0) {
            scroll.scrollTo(aboutScroll)
        }
    }
    // 系统返回键：历史版本 → 关于页（比外层「详情 → 列表 → 退出设置」先接管）
    BackHandler(enabled = inHistory) { aboutHistory = false }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        if (showBack || inHistory) {
            Row(
                Modifier.clip(HanaRadius).hanaClickable {
                    if (inHistory) aboutHistory = false else onBack()
                }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("‹", fontSize = 20.sp, color = HanaTheme.Accent)
                Spacer(Modifier.width(4.dp))
                Text(if (inHistory) "关于" else "设置", fontSize = 13.1.sp, color = HanaTheme.Accent)
            }
            Spacer(Modifier.height(4.dp))
        }
        Text(
            if (inHistory) "历史版本" else entry.title,
            fontSize = 20.sp,
            fontFamily = FontFamily.Serif,
            color = HanaTheme.Text,
        )
        Spacer(Modifier.height(12.dp))
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
            when (entry.id) {
                "me" -> MeDetail(env.client)
                "agent" -> AgentDetail(env.client)
                "appearance" -> AppearanceDetail(env)
                "models" -> ModelsDetail(env.client)
                "engine" -> EngineDetail(env)
                "permissions" -> PermissionsDetail()
                "about" -> AboutDetail(
                    port = env.port,
                    historyShown = inHistory,
                    onShowHistory = { aboutHistory = true },
                )
                else -> {
                    val contribution = env.contributions.firstOrNull { "app:${it.id}" == entry.id }
                    if (contribution != null) {
                        AppSchemaDetail(contribution, env.client, env.onContributionSaved)
                    } else {
                        Text("这一项现在打不开", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
                    }
                }
            }
        }
    }
}

// ---- 外观（壳）----

@Composable
private fun AppearanceDetail(env: SettingsEnv) {
    Column {
        Text("主题", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ThemeMode.Light, ThemeMode.Dark, ThemeMode.System).forEach { mode ->
                val chosen = env.themeMode == mode
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
                        .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                        .hanaClickable {
                            env.onThemeMode(mode)
                            // 点已选中的那项不算改动，不提示
                            if (!chosen) SettingsNotice.saved()
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        mode.label,
                        fontSize = 13.1.sp,
                        color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                        modifier = Modifier.weight(1f),
                    )
                    if (chosen) Text("✓", fontSize = 13.sp, color = HanaTheme.Accent)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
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
                Text("雷霆大圆角 + 液态玻璃", fontSize = 13.1.sp, color = HanaTheme.Text)
                Spacer(Modifier.height(2.dp))
                Text("叠加在浅色 / 深色 / 跟随系统之上的独立开关", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
            }
            Spacer(Modifier.width(10.dp))
            HanaToggle(
                checked = env.glassUi,
                onCheckedChange = {
                    if (it != env.glassUi) {
                        env.onGlassUi(it)
                        SettingsNotice.saved()
                    }
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("改动立即生效", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
    }
}

// ---- 模型与服务商（引擎）----

private data class ModelSettingsView(
    val agentId: String,
    val provider: String,
    val modelId: String,
    val baseUrl: String,
    val apiDialect: String,
    val apiKey: String,
)

@Composable
private fun ModelsDetail(client: HanaClient) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var view by remember { mutableStateOf<ModelSettingsView?>(null) }
    var modelId by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var savedMsg by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(attempt) {
        loading = true
        loadError = null
        val outcome = withContext(Dispatchers.IO) {
            runCatching {
                val id = client.onboardingAgentId() ?: throw IOException("没有找到可配置的助手")
                val cfg = client.getAgentConfig(id)
                val provider = cfg.optJSONObject("api")?.optString("provider").orEmpty()
                val p = if (provider.isNotBlank()) cfg.optJSONObject("providers")?.optJSONObject(provider) else null
                val chat = cfg.optJSONObject("models")?.opt("chat")
                val mid = when (chat) {
                    is JSONObject -> chat.optString("id")
                    is String -> chat
                    else -> ""
                }
                ModelSettingsView(
                    agentId = id,
                    provider = provider,
                    modelId = mid,
                    baseUrl = p?.optString("base_url").orEmpty(),
                    apiDialect = p?.optString("api").orEmpty(),
                    apiKey = p?.optString("api_key").orEmpty(),
                )
            }
        }
        loading = false
        outcome.fold(
            onSuccess = {
                view = it
                modelId = it.modelId
                apiKey = it.apiKey
                savedMsg = null
                saveError = null
            },
            onFailure = { loadError = it.message ?: "读取引擎配置失败" },
        )
    }

    when {
        loading -> Text("正在读取引擎配置…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
        loadError != null -> Column {
            Text(loadError ?: "", fontSize = 12.5.sp, color = HanaTheme.Danger)
            Spacer(Modifier.height(10.dp))
            HanaOutlinedButton("重试", onClick = { attempt++ })
        }
        else -> {
            val v = view
            if (v == null || v.provider.isBlank()) {
                Text("还没有配置模型", fontSize = 13.1.sp, color = HanaTheme.Text)
                Spacer(Modifier.height(6.dp))
                Text("走完初始化里的「接模型」后，这里会显示当前的服务商和主模型。", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ReadOnlyRow("服务商", v.provider)
                    if (v.baseUrl.isNotBlank()) ReadOnlyRow("Base URL", v.baseUrl)
                    if (v.apiDialect.isNotBlank()) ReadOnlyRow("API 类型", v.apiDialect)
                    HanaTextField(
                        value = modelId,
                        onValueChange = { modelId = it },
                        label = "主模型 ID",
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HanaTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = "API Key",
                            enabled = !saving,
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        HanaPrimaryButton(
                            text = if (saving) "保存中…" else "保存",
                            enabled = !saving && modelId.isNotBlank(),
                            onClick = {
                                if (saving) return@HanaPrimaryButton
                                saving = true
                                savedMsg = null
                                saveError = null
                                scope.launch {
                                    val err = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val providerPatch = JSONObject()
                                                .put("base_url", v.baseUrl)
                                                .put("api", v.apiDialect)
                                            // 只有用户真改了 Key 才回写：引擎若返回掩码或空值，原样写回会把真 Key 冲掉
                                            if (apiKey != v.apiKey) providerPatch.put("api_key", apiKey)
                                            val newModelId = modelId.trim()
                                            val patch = JSONObject()
                                                .put("providers", JSONObject().put(v.provider, providerPatch))
                                                .put(
                                                    "models",
                                                    JSONObject().put(
                                                        "chat",
                                                        JSONObject().put("id", newModelId).put("provider", v.provider),
                                                    ),
                                                )
                                            client.updateAgentConfig(v.agentId, patch)
                                            // 换了主模型，utility 的指向跟着换（与 SetupWriter 同一规矩）
                                            if (newModelId != v.modelId) client.saveUtilityModels(v.provider, newModelId)
                                        }.exceptionOrNull()?.message
                                    }
                                    saving = false
                                    if (err == null) {
                                        savedMsg = "已保存"
                                        view = v.copy(modelId = modelId.trim(), apiKey = apiKey)
                                    } else {
                                        saveError = err
                                    }
                                }
                            },
                        )
                        Spacer(Modifier.width(10.dp))
                        savedMsg?.let { Text(it, fontSize = 12.5.sp, color = HanaTheme.Green) }
                    }
                    saveError?.let { Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger) }
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(4.dp))
        Text(value, fontSize = 13.1.sp, color = HanaTheme.Text, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

// ---- 引擎（壳）----

@Composable
private fun EngineDetail(env: SettingsEnv) {
    val status = when (env.phase) {
        EnginePhase.IDLE -> "未安装（引擎还没下载）"
        EnginePhase.INSTALLING -> "正在下载 / 准备引擎" + (env.progress?.let { " · 已完成 $it%" } ?: "")
        EnginePhase.STARTING -> "正在启动"
        EnginePhase.READY -> "运行中" + (env.port?.let { " · 端口 $it" } ?: "")
        EnginePhase.ERROR -> "出错"
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(HanaRadius)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Border, HanaRadius)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text("状态", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            Spacer(Modifier.height(4.dp))
            Text(status, fontSize = 13.1.sp, color = HanaTheme.Text)
            env.error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = HanaTheme.Danger)
            }
        }
        when (env.phase) {
            EnginePhase.ERROR -> HanaPrimaryButton("重试", onClick = { env.onRetryEngine() })
            EnginePhase.IDLE -> HanaPrimaryButton("下载引擎", onClick = { env.onStartEngine() })
            else -> {}
        }
        Text("日志", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(HanaRadius)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Border, HanaRadius)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                env.logs.ifBlank { "暂无日志" },
                fontSize = 11.sp,
                lineHeight = 16.sp,
                fontFamily = FontFamily.Monospace,
                color = HanaTheme.TextMuted,
            )
        }
    }
}

// ---- 权限（壳）----

@Composable
private fun PermissionsDetail() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var tick by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev -> if (ev == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val granted = remember(tick) { CAPABILITIES.filter { capabilityGranted(context, it.id) }.map { it.id }.toSet() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CAPABILITIES.forEach { cap ->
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
                    Text(cap.desc, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (ok) "已授权" else "未授权",
                        fontSize = 11.2.sp,
                        color = if (ok) HanaTheme.Accent else HanaTheme.TextMuted,
                    )
                }
                if (!ok) {
                    Spacer(Modifier.width(8.dp))
                    HanaSecondaryButton(text = "去授权", onClick = { requestCapability(context, cap.id) })
                }
            }
        }
    }
}

// ---- 关于（壳）----

@Composable
private fun AboutDetail(port: Int?, historyShown: Boolean = false, onShowHistory: () -> Unit = {}) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = remember { InitPrefs(context) }
    var channel by remember { mutableStateOf(prefs.updateChannel) }
    val version = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }
    // 引擎版本：引擎在跑就取 server-info.json 的 version（正在跑的）；没在跑退而取已装 rootfs 的 package.json
    // （解压完就能读，是已装版本的权威）。port 变化（引擎重启 / 换 port）时重读；读盘放 IO 线程。
    val engineVersion by produceState<String?>(initialValue = null, port) {
        value = withContext(Dispatchers.IO) {
            EngineFiles.readRunningVersion(context) ?: EngineFiles.readInstalledVersion(context)
        }
    }
    // 进关于页无条件查一次（先用冷启动预取的结果秒出，再后台刷新）；quiet：不把已有结果顶成「检查中…」
    LaunchedEffect(Unit) {
        AppUpdate.checkNow(context, quiet = true)
        EngineUpdate.checkNow(context, quiet = true)
    }
    // 从系统安装器 / 「安装未知应用」设置页回来：用当前 versionCode 对照待安装记录。
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) AppUpdate.onResume(context)
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // 「历史版本」子页（页面标题/返回链接由 [SettingsDetailPage] 接管）：整块换成历史列表
    if (historyShown) {
        UpdateHistoryDetail()
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Hana Go", fontSize = 16.sp, fontFamily = FontFamily.Serif, color = HanaTheme.Text)
        Text("手机上的 HanaAgent 壳：原生会话界面 + 本机引擎。", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        ReadOnlyRow(
            "应用版本",
            version.ifBlank { "未知" } + if (parseOwnPrerelease(version)) " · 先行版" else "",
        )
        ReadOnlyRow("引擎版本", engineVersion ?: "未知")
        ReadOnlyRow("引擎端口", port?.toString() ?: "未运行")
        Column {
            Text("更新渠道", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    UpdateChannel.Stable to "只收正式版",
                    UpdateChannel.Beta to "跟最新测试版",
                ).forEach { (ch, desc) ->
                    val chosen = channel == ch
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(HanaRadius)
                            .background(if (chosen) HanaTheme.AccentLight else HanaTheme.BgCard)
                            .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                            .hanaClickable {
                                if (channel != ch) {
                                    channel = ch
                                    AppUpdate.setChannel(context, ch)
                                    SettingsNotice.saved()
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                ch.label,
                                fontSize = 13.1.sp,
                                color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(desc, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                        }
                        if (chosen) Text("✓", fontSize = 13.sp, color = HanaTheme.Accent)
                    }
                }
            }
        }
        UpdateStatusSection()
        // 引擎更新（docs/design/update.md §2）：装了引擎才有这一栏
        if (engineVersion != null) EngineUpdateSection()
        // 历史版本入口：整行可点，样式跟着本页的卡片条目（左文 + 右「›」）
        Row(
            Modifier
                .fillMaxWidth()
                .clip(HanaRadius)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Border, HanaRadius)
                .hanaClickable { onShowHistory() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("历史版本", fontSize = 13.1.sp, color = HanaTheme.Text, modifier = Modifier.weight(1f))
            Text("›", fontSize = 15.sp, color = HanaTheme.TextMuted)
        }
    }
}

/**
 * 「历史版本」：update.json 的 history（新的在前，最多 20 条），每条版本号（+ 先行版标签）+ 更新说明。
 * 父层 [SettingsDetailPage] 已经是滚动容器，这里不再套一层滚动（避免嵌套）。
 */
@Composable
private fun UpdateHistoryDetail() {
    val history = AppUpdate.history
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (history.isEmpty()) {
            Text("暂无更新记录", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            return@Column
        }
        history.forEachIndexed { i, h ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).background(HanaTheme.Border))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(h.versionName, fontSize = 14.sp, color = HanaTheme.Text)
                    if (h.prerelease) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "先行版",
                            fontSize = 10.5.sp,
                            color = HanaTheme.Accent,
                            modifier = Modifier
                                .clip(HanaRadius)
                                .background(HanaTheme.AccentLight)
                                .border(1.dp, HanaTheme.Accent, HanaRadius)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                val lines = remember(h) { cleanNotes(h.notes) }
                if (lines.isNotEmpty()) {
                    Text(
                        lines.joinToString("\n"),
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        color = HanaTheme.TextLight,
                    )
                }
            }
        }
    }
}

/** 关于页「更新」一栏：读 [AppUpdate.state] 画对应的状态字与按钮。 */
@Composable
private fun UpdateStatusSection() {
    val context = LocalContext.current
    when (val st = AppUpdate.state) {
        UpdateState.Idle -> Row {
            HanaSecondaryButton(text = "检查更新", onClick = { AppUpdate.checkNow(context) })
        }
        UpdateState.Checking -> Text("检查中…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is UpdateState.UpToDate -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(st.text, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            Row {
                HanaSecondaryButton(text = "检查更新", onClick = { AppUpdate.checkNow(context) })
            }
        }
        is UpdateState.Available -> UpdateAvailableBlock(st.info, context)
        is UpdateState.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (st.progress != null) "正在下载 ${st.progress}%" else "正在下载…",
                fontSize = 12.5.sp,
                color = HanaTheme.Text,
            )
            Row {
                HanaSecondaryButton(text = "取消", onClick = { AppUpdate.cancelDownload() })
            }
        }
        is UpdateState.Verifying -> Text("校验中…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is UpdateState.InstallLaunching ->
            Text("下载完成，正在打开安装器…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is UpdateState.Installed -> Text("已更新到 ${st.versionName}", fontSize = 12.5.sp, color = HanaTheme.Text)
        is UpdateState.InstallInterrupted -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("安装未完成 · 重试", fontSize = 12.5.sp, color = HanaTheme.Text)
            Row {
                HanaSecondaryButton(text = "重试", onClick = { AppUpdate.retryInstall(context) })
            }
        }
        is UpdateState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(st.message, fontSize = 12.5.sp, color = HanaTheme.Danger)
            Row {
                HanaSecondaryButton(text = "重试", onClick = {
                    val info = st.info
                    if (info != null) AppUpdate.downloadUpdate(context, info) else AppUpdate.checkNow(context)
                })
                HanaSecondaryButton(text = "检查更新", onClick = { AppUpdate.checkNow(context) })
            }
        }
    }
}

/** 新版块：版本号（+ 先行版标签）、更新说明（默认 3 行，可展开）、下载更新 / 检查更新。 */
@Composable
private fun UpdateAvailableBlock(info: UpdateInfo, context: Context) {
    val lines = remember(info) { cleanNotes(info.notes) }
    var expanded by remember(info) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Border, HanaRadius)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("新版本 ${info.versionName}", fontSize = 14.sp, color = HanaTheme.Text)
            if (info.prerelease) {
                Spacer(Modifier.width(6.dp))
                Text(
                    "先行版",
                    fontSize = 10.5.sp,
                    color = HanaTheme.Accent,
                    modifier = Modifier
                        .clip(HanaRadius)
                        .background(HanaTheme.AccentLight)
                        .border(1.dp, HanaTheme.Accent, HanaRadius)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (lines.isNotEmpty()) {
            val shown = if (expanded || lines.size <= 3) lines else lines.take(3)
            Text(
                shown.joinToString("\n"),
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = HanaTheme.TextLight,
            )
            if (lines.size > 3) {
                Text(
                    if (expanded) "收起" else "展开",
                    fontSize = 12.5.sp,
                    color = HanaTheme.Accent,
                    modifier = Modifier.hanaClickable { expanded = !expanded },
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            HanaPrimaryButton(text = "下载更新", onClick = { AppUpdate.downloadUpdate(context, info) })
            HanaSecondaryButton(text = "检查更新", onClick = { AppUpdate.checkNow(context) })
        }
    }
}

// ---- 引擎更新（docs/design/update.md §2）----

/** 关于页「引擎更新」一栏：读 [EngineUpdate.state] 画对应的状态字与按钮。父层只在装了引擎时调用。 */
@Composable
private fun EngineUpdateSection() {
    val context = LocalContext.current
    when (val st = EngineUpdate.state) {
        EngineUpdateState.Idle -> Row {
            HanaSecondaryButton(text = "检查引擎更新", onClick = { EngineUpdate.checkNow(context) })
        }
        EngineUpdateState.Checking -> Text("引擎检查中…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is EngineUpdateState.UpToDate -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "引擎已是最新" + (st.installed?.let { "（$it）" } ?: ""),
                fontSize = 12.5.sp,
                color = HanaTheme.TextMuted,
                modifier = Modifier.weight(1f),
            )
            HanaSecondaryButton(text = "检查", onClick = { EngineUpdate.checkNow(context) })
        }
        is EngineUpdateState.Available -> EngineUpdateAvailableBlock(st.info, context)
        is EngineUpdateState.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (st.progress != null) "引擎下载中 ${st.progress}%" else "引擎下载中…",
                fontSize = 12.5.sp,
                color = HanaTheme.Text,
            )
            Row {
                HanaSecondaryButton(text = "取消", onClick = { EngineUpdate.cancelUpdate() })
            }
        }
        is EngineUpdateState.Verifying -> Text("引擎校验中…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is EngineUpdateState.Replacing -> Text(
            if (st.progress != null) "正在安装引擎 ${st.progress}%" else "正在安装引擎…",
            fontSize = 12.5.sp,
            color = HanaTheme.Text,
        )
        is EngineUpdateState.Restarting -> Text("正在重启引擎…", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        is EngineUpdateState.Done -> Text("引擎已更新到 ${st.version}", fontSize = 12.5.sp, color = HanaTheme.Text)
        is EngineUpdateState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(st.message, fontSize = 12.5.sp, color = HanaTheme.Danger)
            Row {
                HanaSecondaryButton(text = "重试", onClick = {
                    val info = st.info
                    if (info != null) EngineUpdate.startUpdate(context, info) else EngineUpdate.checkNow(context)
                })
                HanaSecondaryButton(text = "检查", onClick = { EngineUpdate.checkNow(context) })
            }
        }
    }
}

/** 新引擎块：版本号 + 更新说明（默认 3 行，可展开）+ 「更新引擎」（再点一次确认）。 */
@Composable
private fun EngineUpdateAvailableBlock(info: EngineUpdateInfo, context: Context) {
    val lines = remember(info) { cleanNotes(info.notes) }
    var expanded by remember(info) { mutableStateOf(false) }
    var confirming by remember(info) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Border, HanaRadius)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("新引擎 ${info.version}", fontSize = 14.sp, color = HanaTheme.Text)
        if (lines.isNotEmpty()) {
            val shown = if (expanded || lines.size <= 3) lines else lines.take(3)
            Text(
                shown.joinToString("\n"),
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = HanaTheme.TextLight,
            )
            if (lines.size > 3) {
                Text(
                    if (expanded) "收起" else "展开",
                    fontSize = 12.5.sp,
                    color = HanaTheme.Accent,
                    modifier = Modifier.hanaClickable { expanded = !expanded },
                )
            }
        }
        if (confirming) {
            Text(
                "更新会先停掉引擎、换运行环境再重启（约一分钟）；聊天记录、设置与工作区会保留。",
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = HanaTheme.TextLight,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                HanaPrimaryButton(text = "确认更新", onClick = {
                    confirming = false
                    EngineUpdate.startUpdate(context, info)
                })
                HanaSecondaryButton(text = "取消", onClick = { confirming = false })
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HanaPrimaryButton(text = "更新引擎", onClick = { confirming = true })
                HanaSecondaryButton(text = "检查", onClick = { EngineUpdate.checkNow(context) })
            }
        }
    }
}

// ---- 应用设置贡献（schema 通用表单）----

internal data class SchemaField(
    val key: String,
    val type: String,
    val title: String,
    val description: String?,
    val sensitive: Boolean,
    val options: List<String>,
)

internal fun parseSchemaFields(schema: JSONObject?): List<SchemaField> {
    val props = schema?.optJSONObject("properties") ?: return emptyList()
    val keys = props.keys()
    val out = ArrayList<SchemaField>()
    while (keys.hasNext()) {
        val key = keys.next()
        val p = props.optJSONObject(key) ?: continue
        val enumArr = p.optJSONArray("enum")
        val options = ArrayList<String>()
        if (enumArr != null) {
            for (i in 0 until enumArr.length()) options.add(enumArr.opt(i)?.toString() ?: "")
        }
        out.add(
            SchemaField(
                key = key,
                type = p.optString("type", "string"),
                title = p.optString("title").ifBlank { key },
                description = p.optString("description").takeIf { it.isNotBlank() },
                sensitive = p.optBoolean("sensitive", false),
                options = options,
            )
        )
    }
    return out
}

@Composable
private fun AppSchemaDetail(
    contribution: SettingsContribution,
    client: HanaClient,
    onSaved: (String, JSONObject) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // object / array 这类嵌套类型本版表单画不了也不提交（否则会被字符串化写坏）
    val fields = remember(contribution) {
        parseSchemaFields(contribution.schema).filter { it.type in setOf("boolean", "integer", "number", "string") }
    }
    val initial: Map<String, Any> = remember(contribution) {
        val values = contribution.values ?: JSONObject()
        val props = contribution.schema?.optJSONObject("properties") ?: JSONObject()
        val m = HashMap<String, Any>()
        fields.forEach { f ->
            val raw: Any? = if (values.has(f.key) && !values.isNull(f.key)) values.opt(f.key) else props.optJSONObject(f.key)?.opt("default")
            m[f.key] = when (f.type) {
                "boolean" -> raw as? Boolean ?: false
                "integer" -> (raw as? Number)?.toLong()?.toString() ?: raw?.toString().orEmpty()
                "number" -> (raw as? Number)?.toString() ?: raw?.toString().orEmpty()
                else -> raw?.toString().orEmpty()
            }
        }
        m
    }
    val draft = remember(contribution.id) { mutableStateMapOf<String, Any>().apply { putAll(initial) } }
    var showSensitive by remember { mutableStateOf<Set<String>>(emptySet()) }
    var saving by remember { mutableStateOf(false) }
    var savedMsg by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }

    if (fields.isEmpty()) {
        Text("这个应用没有可填的设置项", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
        return
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HanaPrimaryButton(
                text = if (saving) "保存中…" else "保存",
                enabled = !saving,
                onClick = {
                    if (saving) return@HanaPrimaryButton
                    saving = true
                    savedMsg = null
                    saveError = null
                    scope.launch {
                        var sent: JSONObject? = null
                        val err = withContext(Dispatchers.IO) {
                            runCatching {
                                val values = JSONObject()
                                fields.forEach { f ->
                                    val raw = draft[f.key]
                                    when (f.type) {
                                        "boolean" -> values.put(f.key, raw as? Boolean ?: false)
                                        "integer" -> {
                                            val s = raw?.toString()?.trim().orEmpty()
                                            val n = s.toLongOrNull() ?: throw IOException("「${f.title}」要填整数")
                                            values.put(f.key, n)
                                        }
                                        "number" -> {
                                            val s = raw?.toString()?.trim().orEmpty()
                                            val n = s.toDoubleOrNull() ?: throw IOException("「${f.title}」要填数字")
                                            values.put(f.key, n)
                                        }
                                        else -> values.put(f.key, raw?.toString().orEmpty())
                                    }
                                }
                                client.saveSettingsContribution(contribution.id, values)
                                sent = values
                            }.exceptionOrNull()?.message
                        }
                        saving = false
                        if (err == null) {
                            savedMsg = "已保存"
                            sent?.let { onSaved(contribution.id, it) }
                        } else {
                            saveError = err
                        }
                    }
                },
            )
            Spacer(Modifier.width(10.dp))
            savedMsg?.let { Text(it, fontSize = 12.5.sp, color = HanaTheme.Green) }
        }
        saveError?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger)
        }
        Spacer(Modifier.height(12.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(HanaRadius)
                .background(HanaTheme.BgCard)
                .border(1.dp, HanaTheme.Border, HanaRadius),
        ) {
            fields.forEachIndexed { idx, f ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    when (f.type) {
                        "boolean" -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(f.title, fontSize = 13.1.sp, color = HanaTheme.Text)
                                f.description?.let {
                                    Spacer(Modifier.height(2.dp))
                                    Text(it, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            HanaToggle(
                                checked = draft[f.key] as? Boolean ?: false,
                                onCheckedChange = { draft[f.key] = it; savedMsg = null },
                                enabled = !saving,
                            )
                        }
                        else -> {
                            Text(f.title, fontSize = 13.1.sp, color = HanaTheme.Text)
                            f.description?.let {
                                Spacer(Modifier.height(2.dp))
                                Text(it, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                            }
                            Spacer(Modifier.height(6.dp))
                            if (f.options.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    f.options.forEach { opt ->
                                        val chosen = (draft[f.key]?.toString() ?: "") == opt
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(HanaRadius)
                                                .background(if (chosen) HanaTheme.AccentLight else HanaTheme.Bg)
                                                .border(1.dp, if (chosen) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                                                .hanaClickable(enabled = !saving) {
                                                    draft[f.key] = opt
                                                    savedMsg = null
                                                }
                                                .padding(horizontal = 10.dp, vertical = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                opt,
                                                fontSize = 12.5.sp,
                                                color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (chosen) Text("✓", fontSize = 12.sp, color = HanaTheme.Accent)
                                        }
                                    }
                                }
                            } else if (f.type == "string" && f.sensitive) {
                                val plain = f.key in showSensitive
                                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    HanaTextField(
                                        value = draft[f.key]?.toString().orEmpty(),
                                        onValueChange = { draft[f.key] = it; savedMsg = null },
                                        enabled = !saving,
                                        visualTransformation = if (plain) VisualTransformation.None else PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                        modifier = Modifier.weight(1f),
                                    )
                                    HanaSmallButton(
                                        text = if (plain) "隐藏" else "显示",
                                        onClick = { showSensitive = if (plain) showSensitive - f.key else showSensitive + f.key },
                                        modifier = Modifier.padding(bottom = 1.dp),
                                    )
                                }
                            } else {
                                HanaTextField(
                                    value = draft[f.key]?.toString().orEmpty(),
                                    onValueChange = { draft[f.key] = it; savedMsg = null },
                                    enabled = !saving,
                                    keyboardOptions = when (f.type) {
                                        "integer" -> KeyboardOptions(keyboardType = KeyboardType.Number)
                                        "number" -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                        else -> KeyboardOptions.Default
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
                if (idx != fields.lastIndex) HanaHairline(color = HanaTheme.OverlaySubtle)
            }
        }
    }
}
