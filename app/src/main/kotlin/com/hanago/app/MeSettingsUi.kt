package com.hanago.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hanago.app.data.HanaClient
import com.hanago.app.data.MeSettings
import com.hanago.app.data.UsageDay
import com.hanago.app.data.UsageSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/**
 * 设置 → 我与助手 → 我。
 *
 * 对应桌面版「我」页：个人资料（名字 / 关于你）、我的一天什么时候结束（0–8 点）、Token 用量（30 天汇总 + 每日热图）。
 * 账号区块不做：桌面版里这一块也只写着「此发行版未配置账号服务」，手机上同样没有账号体系可接。
 */
@Composable
internal fun MeDetail(client: HanaClient) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }

    // 个人资料：每改一字段停手 1 秒自动存；savedName / savedAbout 是「上次成功保存的值」，
    // 对比它就不把刚加载出来的值当成一次编辑去重存。
    // aboutReadable=false（GET /api/user-profile 失败）时输入框禁用、也不参与自动保存：
    // 读不到就不应该把空草稿 PUT 回去。savedAbout 用 null 开局，没读到时不拿它当比较基准。
    var name by remember { mutableStateOf("") }
    var about by remember { mutableStateOf("") }
    var aboutReadable by remember { mutableStateOf(false) }
    var savedName by remember { mutableStateOf("") }
    var savedAbout by remember { mutableStateOf<String?>(null) }

    // 一天的边界
    var boundaryHour by remember { mutableStateOf(4) }
    var boundaryExpanded by remember { mutableStateOf(false) }
    var savingBoundary by remember { mutableStateOf(false) }

    // Token 用量
    var summary by remember { mutableStateOf<UsageSummary?>(null) }
    var daily by remember { mutableStateOf<List<UsageDay>>(emptyList()) }
    var usageLoading by remember { mutableStateOf(false) }
    var usageError by remember { mutableStateOf<String?>(null) }

    // 进页 / 重试时一次性拉配置和用量（都是阻塞调用，放 IO）
    LaunchedEffect(attempt) {
        loading = true
        loadError = null
        val outcome = withContext(Dispatchers.IO) {
            runCatching {
                val me = client.getMeSettings()
                // 用量接口单独兜住：它挂了也不该让整页打不开
                val summaryRes = runCatching { client.getUsageSummary() }
                val dailyRes = runCatching { client.getUsageDaily() }
                MePageData(
                    me = me,
                    summary = summaryRes.getOrNull(),
                    daily = dailyRes.getOrNull().orEmpty(),
                    usageError = summaryRes.exceptionOrNull()?.message
                        ?: dailyRes.exceptionOrNull()?.message,
                )
            }
        }
        loading = false
        outcome.fold(
            onSuccess = { d ->
                name = d.me.name
                savedName = d.me.name.trim()
                val loadedAbout = d.me.about
                if (loadedAbout != null) {
                    about = loadedAbout
                    savedAbout = loadedAbout
                    aboutReadable = true
                } else {
                    // 读不到：保持空草稿与禁用态，比较基准不种子化（下次重试成功再说）
                    about = ""
                    savedAbout = null
                    aboutReadable = false
                }
                boundaryHour = d.me.dayBoundaryHour
                summary = d.summary
                daily = d.daily
                usageError = d.usageError
            },
            onFailure = { loadError = it.message ?: "读取个人资料失败" },
        )
    }

    // 离场补存：换条目 / 关设置时整块被移除组合，下面两个防抖 LaunchedEffect 会被取消，
    // 最后不到 1 秒的输入就静默丢了。所以另起一个不受组合生命周期约束的作用域，
    // 离场时把还没落盘的草稿立刻存一次（成功 / 失败照样弹底部提示）。
    // onDispose 闭包只建一次，读「最新」的草稿与已保存值得走 rememberUpdatedState，不能直接捕旧局部变量。
    val flushScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    val nameNow by rememberUpdatedState(name)
    val savedNameNow by rememberUpdatedState(savedName)
    val aboutNow by rememberUpdatedState(about)
    val savedAboutNow by rememberUpdatedState(savedAbout)
    val aboutReadableNow by rememberUpdatedState(aboutReadable)
    DisposableEffect(Unit) {
        onDispose {
            val pendingName = nameNow.trim()
            if (pendingName.isNotEmpty() && pendingName != savedNameNow) {
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { client.saveUserName(pendingName) }.exceptionOrNull()?.message
                    }
                    if (err == null) SettingsNotice.saved() else SettingsNotice.failed(err)
                }
            }
            // 关于你没读到（GET 失败）就不 flush：空草稿不能盖掉用户写的资料
            if (aboutReadableNow && aboutNow != savedAboutNow) {
                val draft = aboutNow
                flushScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { client.saveUserProfile(draft) }.exceptionOrNull()?.message
                    }
                    if (err == null) SettingsNotice.saved() else SettingsNotice.failed(err)
                }
            }
        }
    }

    // 名字：停手 1 秒自动保存。trim 后为空不存（保留旧值，不弹错误）；与上次保存的值相同不重发。
    // 键是 name：每次输入都会取消上一个还在等待的保存。
    // savedName 也进键：某次 PUT 成功把基准值改了，而草稿此时已经被改回旧值（不等于新基准）时，
    // 效应会重跑并再存一次（否则这一次「改回去」就再也不发了）。
    LaunchedEffect(name, savedName) {
        val next = name.trim()
        if (next.isEmpty() || next == savedName) return@LaunchedEffect
        delay(1000)
        val err = withContext(Dispatchers.IO) {
            runCatching { client.saveUserName(next) }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedName = next
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    // 关于你：同样停手 1 秒自动保存；比较用原样文本（不动换行）。
    // 没读到（aboutReadable=false）就不存——不然会把空串写回去，盖掉用户写的资料。
    LaunchedEffect(about, aboutReadable, savedAbout) {
        if (!aboutReadable) return@LaunchedEffect
        if (about == savedAbout) return@LaunchedEffect
        delay(1000)
        val draft = about
        val err = withContext(Dispatchers.IO) {
            runCatching { client.saveUserProfile(draft) }.exceptionOrNull()?.message
        }
        if (err == null) {
            savedAbout = draft
            SettingsNotice.saved()
        } else {
            SettingsNotice.failed(err)
        }
    }

    when {
        loading -> Text("加载中…", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
        loadError != null -> Column {
            Text(loadError ?: "", fontSize = 12.5.sp, color = HanaTheme.Danger)
            Spacer(Modifier.height(10.dp))
            HanaOutlinedButton("重试", onClick = { attempt++ })
        }
        else -> Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            // ---- 个人资料 ----
            Column {
                Text("个人资料", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                Spacer(Modifier.height(6.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard)
                        .border(1.dp, HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 头像先做占位圆（不做上传 / 更换），有名字就显示首字
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(HanaTheme.AccentLight)
                                .border(1.dp, HanaTheme.Border, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                meAvatarChar(name),
                                fontSize = 16.sp,
                                color = HanaTheme.Accent,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            aboutSummaryText(name, if (aboutReadable) about else null),
                            fontSize = 11.2.sp,
                            color = HanaTheme.TextMuted,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    HanaTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = "名字",
                        placeholder = "助手怎么称呼你",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // 空名字不存也不再默不作声：给一行小字（不拦输入）
                    if (name.isBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text("名字不能为空，不会保存", fontSize = 11.2.sp, color = HanaTheme.TextMuted)
                    }
                    Spacer(Modifier.height(12.dp))
                    MeMultilineField(
                        value = about,
                        onValueChange = { about = it },
                        label = "关于你",
                        placeholder = "想让助手知道的事：工作、习惯、偏好…",
                        enabled = aboutReadable,
                    )
                    if (!aboutReadable) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "读不到你写的资料，暂时不能改它",
                            fontSize = 11.2.sp,
                            color = HanaTheme.TextMuted,
                        )
                    }
                }
            }

            // ---- 我的一天什么时候结束 ----
            Column {
                Text("我的一天什么时候结束", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                Spacer(Modifier.height(6.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard)
                        .border(1.dp, HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        "这关系到 Agent 后台整理的时间，建议选择你熟睡的时候。",
                        fontSize = 11.2.sp,
                        lineHeight = 16.sp,
                        color = HanaTheme.TextMuted,
                    )
                    Spacer(Modifier.height(10.dp))
                    // 当前值框（锚点）+ 浮层菜单：选项不再内联铺进页面，弹出时不推挤下面的内容
                    var anchorWidthPx by remember { mutableStateOf(0) }
                    val anchorWidth = with(LocalDensity.current) { anchorWidthPx.toDp() }
                    Box(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .onSizeChanged { anchorWidthPx = it.width }
                                .clip(HanaRadius)
                                .background(HanaTheme.BgCard)
                                .border(
                                    1.dp,
                                    if (boundaryExpanded) HanaTheme.Accent else HanaTheme.Border,
                                    HanaRadius,
                                )
                                .hanaClickable(enabled = !savingBoundary) { boundaryExpanded = !boundaryExpanded }
                                .padding(horizontal = 12.8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                boundaryLabel(boundaryHour),
                                fontSize = 13.1.sp,
                                color = HanaTheme.Text,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (boundaryExpanded) "▴" else "▾",
                                fontSize = 12.5.sp,
                                color = HanaTheme.TextMuted,
                            )
                        }
                        DropdownMenu(
                            expanded = boundaryExpanded,
                            onDismissRequest = { boundaryExpanded = false },
                            modifier = if (anchorWidthPx > 0) Modifier.width(anchorWidth) else Modifier,
                            shape = HanaRadius,
                            // 弹窗是独立窗口，不能像页内那样叠在 Bg 上做半透明：液态玻璃下也取不透明卡片色
                            containerColor = HanaTheme.BgCard.copy(alpha = 1f),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                            border = BorderStroke(1.dp, HanaTheme.Border),
                        ) {
                            Column(
                                Modifier.padding(horizontal = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                (0..8).forEach { h ->
                                    val chosen = h == boundaryHour
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(HanaRadius)
                                            .background(if (chosen) HanaTheme.AccentLight else Color.Transparent)
                                            .border(
                                                1.dp,
                                                if (chosen) HanaTheme.Accent else Color.Transparent,
                                                HanaRadius,
                                            )
                                            .hanaClickable(enabled = !savingBoundary) {
                                                // 点选即收起菜单；值没变就不发请求
                                                boundaryExpanded = false
                                                if (savingBoundary || h == boundaryHour) return@hanaClickable
                                                savingBoundary = true
                                                scope.launch {
                                                    val err = withContext(Dispatchers.IO) {
                                                        runCatching { client.saveDayBoundaryHour(h) }.exceptionOrNull()?.message
                                                    }
                                                    savingBoundary = false
                                                    if (err == null) {
                                                        boundaryHour = h
                                                        SettingsNotice.saved()
                                                    } else {
                                                        // 没改过 boundaryHour，失败就等于保持旧值；提示失败
                                                        SettingsNotice.failed(err)
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            boundaryLabel(h),
                                            fontSize = 13.1.sp,
                                            color = if (chosen) HanaTheme.Accent else HanaTheme.Text,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (chosen) Text("✓", fontSize = 13.sp, color = HanaTheme.Accent)
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (savingBoundary) "保存中…" else "改动选中即保存",
                        fontSize = 11.2.sp,
                        color = HanaTheme.TextMuted,
                    )
                }
            }

            // ---- Token 用量 ----
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Token 用量",
                        fontSize = 12.5.sp,
                        color = HanaTheme.TextMuted,
                        modifier = Modifier.weight(1f),
                    )
                    HanaSmallButton(
                        text = if (usageLoading) "刷新中…" else "刷新用量",
                        enabled = !usageLoading,
                        onClick = {
                            if (usageLoading) return@HanaSmallButton
                            usageLoading = true
                            usageError = null
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val s = client.getUsageSummary()
                                        val d = client.getUsageDaily()
                                        s to d
                                    }
                                }
                                usageLoading = false
                                res.fold(
                                    onSuccess = { (s, d) ->
                                        summary = s
                                        daily = d
                                    },
                                    onFailure = { usageError = it.message ?: "刷新用量失败" },
                                )
                            }
                        },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard)
                        .border(1.dp, HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    val s = summary
                    if (s == null) {
                        // 没数据（读失败 / 还没成功过）就不画四个 0，直接说读不到
                        Text("用量读取失败", fontSize = 13.1.sp, color = HanaTheme.TextMuted)
                        val err = usageError
                        if (err != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(err, fontSize = 11.2.sp, color = HanaTheme.Danger)
                        }
                    } else {
                        Text("过去 30 天", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                        Spacer(Modifier.height(10.dp))
                        // 手机上 4 列太挤，排成 2×2
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            UsageStat("总 Token", compactCount(s.totalTokens), Modifier.weight(1f))
                            UsageStat("输入 Token", compactCount(s.inputTokens), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            UsageStat("输出 Token", compactCount(s.outputTokens), Modifier.weight(1f))
                            UsageStat("请求次数", compactCount(s.requests), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(12.dp))
                        HanaHairline()
                        Spacer(Modifier.height(12.dp))
                        Text("每日活动", fontSize = 12.5.sp, color = HanaTheme.TextMuted)
                        Spacer(Modifier.height(8.dp))
                        UsageHeatmap(daily)
                        usageError?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, fontSize = 12.5.sp, color = HanaTheme.Danger)
                        }
                    }
                }
            }
        }
    }
}

/** 页面一次加载的结果（用量两个接口各自可为空，出错只记消息）。 */
private data class MePageData(
    val me: MeSettings,
    val summary: UsageSummary?,
    val daily: List<UsageDay>,
    val usageError: String?,
)

/** 头像旁的一句话：没名字也没内容时给一句提示（[about] 为 null 表示读不到「关于你」）。 */
private fun aboutSummaryText(name: String, about: String?): String {
    val n = name.trim()
    val a = about?.trim().orEmpty()
    return when {
        n.isBlank() && a.isBlank() -> if (about == null) "还没有填写名字" else "还没有填写名字和关于你"
        n.isBlank() -> "还没有填写名字"
        else -> "助手会叫你「$n」"
    }
}

/** 头像占位用的首字：按码点取一个字符，别把 emoji 劈成半个。 */
private fun meAvatarChar(name: String): String {
    val t = name.trim()
    if (t.isEmpty()) return "我"
    val end = t.offsetByCodePoints(0, 1)
    return t.substring(0, end)
}

/** 一天的边界显示成 `04:00`。 */
private fun boundaryLabel(hour: Int): String = String.format(Locale.US, "%02d:00", hour)

/** 紧凑格式：1.2K / 3.4M / 5B；小于 1000 原样。 */
private fun compactCount(v: Long): String {
    val d = v.toDouble()
    return when {
        v >= 1_000_000_000L -> trimZero(String.format(Locale.US, "%.1f", d / 1_000_000_000.0)) + "B"
        v >= 1_000_000L -> trimZero(String.format(Locale.US, "%.1f", d / 1_000_000.0)) + "M"
        v >= 1_000L -> trimZero(String.format(Locale.US, "%.1f", d / 1_000.0)) + "K"
        else -> v.toString()
    }
}

private fun trimZero(s: String): String = if (s.endsWith(".0")) s.dropLast(2) else s

/** 热图档位（Accent 透明度）：0 表示当天没有用量。 */
private fun heatAlpha(tokens: Long, max: Long): Float {
    if (tokens <= 0L || max <= 0L) return 0f
    val ratio = tokens.toDouble() / max.toDouble()
    return when {
        ratio >= 0.75 -> 1f
        ratio >= 0.5 -> 0.68f
        ratio >= 0.25 -> 0.45f
        else -> 0.24f
    }
}

@Composable
private fun UsageStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 11.2.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(2.dp))
        Text(value, fontSize = 14.4.sp, color = HanaTheme.Text)
    }
}

/**
 * 近 30 天每日活动热图：按日期升序补空（没数据的日子补 0），6 列 × 5 行。
 * 全 0 时就是一片 Border 色的空格子，不报错。
 */
@Composable
private fun UsageHeatmap(daily: List<UsageDay>) {
    val days = remember(daily) {
        val byDate = daily.associate { it.date to it.totalTokens }
        val today = LocalDate.now()
        (29 downTo 0).map { back ->
            val d = today.minusDays(back.toLong()).toString()
            byDate[d] ?: 0L
        }
    }
    val max = days.maxOrNull() ?: 0L
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        days.chunked(6).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                row.forEach { tokens ->
                    val alpha = heatAlpha(tokens, max)
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(HanaRadius)
                            .background(if (alpha == 0f) HanaTheme.Border else HanaTheme.Accent.copy(alpha = alpha))
                    )
                }
                // 末尾不足一行时补空位，保持网格对齐
                repeat(6 - row.size) { Spacer(Modifier.size(22.dp)) }
            }
        }
    }
}

/**
 * 多行输入框：与 [HanaTextField] 同一套框线样式（bg-card、1px border、圆角 HanaRadius、focus 变 accent），
 * 只是 singleLine = false 并给了最小高度。
 */
@Composable
private fun MeMultilineField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String? = null,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = false,
            textStyle = TextStyle(
                color = if (enabled) HanaTheme.Text else HanaTheme.TextMuted,
                fontSize = 14.4.sp,
                lineHeight = 20.sp,
            ),
            cursorBrush = SolidColor(HanaTheme.Accent),
            interactionSource = source,
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 88.dp)
                        .clip(HanaRadius)
                        .background(HanaTheme.BgCard.copy(alpha = if (enabled) 1f else 0.5f))
                        .border(1.dp, if (focused) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
                        .padding(horizontal = 12.8.dp, vertical = 8.8.dp),
                ) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(
                            placeholder,
                            fontSize = 14.4.sp,
                            lineHeight = 20.sp,
                            color = HanaTheme.TextMuted.copy(alpha = 0.55f),
                            fontStyle = FontStyle.Italic,
                        )
                    }
                    inner()
                }
            },
        )
    }
}
