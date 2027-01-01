package com.hanago.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 「新暖纸」原生组件库：从 HanaAgent 桌面端的 styles.css（.onboarding* / .ob-* / .hana-toggle /
 * Button.module.css）提取的 token 与配方，见 hana-go-core/docs/design/hana-style.md。
 *
 * 不用 Material3 的 OutlinedTextField（浮动标签）、Button（胶囊/elevation）、Switch（大滑块）。
 * 圆角 3px（--radius-md）、1px 边框（输入/卡片）、0.5px hairline、字号 6 档、无涟漪反馈（按压透明度 0.9）。
 */

/** 桌面 CSS 的圆角 md 在新暖纸里是 3px；开了「雷霆大圆角 + 液态玻璃」就换成大圆角。 */
val HanaRadius: RoundedCornerShape
    @Composable get() = RoundedCornerShape(HanaRadiusDp)

/** 全局圆角半径（dp）：跟「雷霆大圆角」玻璃开关走（关 3dp / 开 16dp），切换时 0.25s 过渡（hana-style §1）。只用一侧圆角的地方拿这个自己拼 shape。 */
val HanaRadiusDp: Dp
    @Composable get() = animateDpAsState(
        targetValue = if (HanaTheme.glass) 16.dp else 3.dp,
        animationSpec = hanaTween(),
        label = "hanaRadiusDp",
    ).value

@Composable
fun Modifier.hanaClickable(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    return this.clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}

// ---- 动效（hana-style §1）----

/** 三档时长（毫秒）：instant .1s / fast .15s / slow .25s。 */
const val HanaMotionInstant = 100
const val HanaMotionFast = 150
const val HanaMotionSlow = 250

/** 缓动：ease-out `cubic-bezier(.16, 1, .3, 1)`（hana-style §1）。 */
val HanaEaseOut: Easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/** 带 Hana 缓动的 tween；时长默认 slow（.25s）。 */
fun <T> hanaTween(durationMillis: Int = HanaMotionSlow): TweenSpec<T> =
    tween(durationMillis = durationMillis, easing = HanaEaseOut)

/**
 * 进页 fade-up（hana-style §3：`.onboarding-step` 进页 `fade-up 10px`，0.25s ease-out）。
 * [key] 变了就从头播一次（alpha 0→1，内容下移 10dp → 0）；不做旧页退出动画，避免两页同屏叠状态。
 */
@Composable
fun HanaFadeUp(key: Any?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val alpha = remember(key) { Animatable(0f) }
    val shift = remember(key) { Animatable(10.dp, Dp.VectorConverter) }
    LaunchedEffect(key) {
        launch { alpha.animateTo(1f, hanaTween()) }
        launch { shift.animateTo(0.dp, hanaTween()) }
    }
    Box(
        modifier.graphicsLayer {
            this.alpha = alpha.value
            translationY = shift.value.toPx()
        }
    ) { content() }
}

// ---- 排版 ----

@Composable
fun HanaTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        fontFamily = FontFamily.Serif,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Normal,
        color = HanaTheme.Text,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

@Composable
fun HanaSubtitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        fontSize = 13.1.sp,
        lineHeight = 21.sp,
        color = HanaTheme.TextMuted,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

/** 进度点：7px 圆点、间距 8；当前点 accent 放大 1.3×，已过点 green，未到 border。 */
@Composable
fun HanaProgressDots(index: Int, total: Int, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(total) { i ->
            val active = i == index
            val done = i < index
            // 7px 槽位不占布局改变，当前点用 scale 1.3（对应桌面 transform: scale(1.3)）
            Box(
                Modifier
                    .size(7.dp)
                    .graphicsLayer {
                        val s = if (active) 1.3f else 1f
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(
                        when {
                            active -> HanaTheme.Accent
                            done -> HanaTheme.Green
                            else -> HanaTheme.Border
                        }
                    )
            )
        }
    }
}

// ---- 按钮 ----

/** `.ob-btn.ob-btn-primary`：accent 底、白字、8×25.6 内边距、圆角 3；hover 透明 0.9，禁用透明 0.4。 */
@Composable
fun HanaPrimaryButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val alpha = if (!enabled) 0.4f else if (pressed) 0.9f else 1f
    Box(
        modifier
            .clip(HanaRadius)
            .background(HanaTheme.Accent.copy(alpha = alpha))
            .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 25.6.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 13.1.sp,
            color = HanaTheme.White.copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

/** `.ob-btn-secondary`：透明底、text-light 字；按下变 text。 */
@Composable
fun HanaSecondaryButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Box(
        modifier
            .clip(HanaRadius)
            .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 25.6.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 13.1.sp,
            color = (if (pressed) HanaTheme.Text else HanaTheme.TextLight).copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

/** `.ob-test-btn`：bg-card 底、1px 边框、5×14 内边距、圆角 3；按下边框变 accent，禁用透明 0.4。 */
@Composable
fun HanaOutlinedButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Box(
        modifier
            .clip(HanaRadius)
            .background(HanaTheme.BgCard.copy(alpha = if (enabled) 1f else 0.4f))
            .border(1.dp, if (pressed) HanaTheme.Accent else HanaTheme.Border, HanaRadius)
            .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 13.1.sp, color = HanaTheme.Text.copy(alpha = if (enabled) 1f else 0.4f))
    }
}

/** `.ob-key-toggle`：caption 字号、6×10 内边距、1px 边框、bg-card、text-muted。 */
@Composable
fun HanaSmallButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .clip(HanaRadius)
            .background(HanaTheme.BgCard)
            .border(1.dp, HanaTheme.Border, HanaRadius)
            .hanaClickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 12.5.sp, color = HanaTheme.TextMuted.copy(alpha = if (enabled) 1f else 0.4f))
    }
}

// ---- 输入框 ----

/**
 * `.ob-input` + `.ob-field-label`：标签在上（12.5 muted）、字段列 gap 6；
 * 输入本体 bg-card、1px border、圆角 3、内边距 8.8×12.8、字号 14.4；focus 边框 accent；占位符斜体 muted 0.55。
 * 不用 Material 的浮动标签。
 */
@Composable
fun HanaTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.fillMaxWidth()) {
        if (label != null) {
            Text(label, fontSize = 12.5.sp, color = HanaTheme.TextMuted)
            Spacer(Modifier.height(6.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            textStyle = TextStyle(
                color = if (enabled) HanaTheme.Text else HanaTheme.TextMuted,
                fontSize = 14.4.sp,
                lineHeight = 20.sp,
            ),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            cursorBrush = SolidColor(HanaTheme.Accent),
            interactionSource = source,
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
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

// ---- 开关 `.hana-toggle` ----

/** 36×20、圆角 5、轨道 overlay-medium；滑块 14×14 圆角 3 白色，距左 3 上 3；开：accent + 右移 16，0.25s。 */
@Composable
fun HanaToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val offset by animateDpAsState(
        targetValue = if (checked) 16.dp else 0.dp,
        animationSpec = hanaTween(),
        label = "hanaToggleOffset",
    )
    val track by animateColorAsState(
        targetValue = if (checked) HanaTheme.Accent else HanaTheme.OverlayMedium,
        animationSpec = hanaTween(),
        label = "hanaToggleTrack",
    )
    Box(
        modifier
            .size(width = 36.dp, height = 20.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(track.copy(alpha = if (enabled) track.alpha else track.alpha * 0.35f))
            .toggleable(
                value = checked,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { onCheckedChange(it) },
            ),
    ) {
        Box(
            Modifier
                .offset(x = 3.dp + offset, y = 3.dp)
                .size(14.dp)
                .clip(HanaRadius)
                .background(Color.White)
        )
    }
}

/** 0.5px hairline 分隔线。 */
@Composable
fun HanaHairline(modifier: Modifier = Modifier, color: Color = HanaTheme.Border) {
    Box(modifier.fillMaxWidth().height(0.5.dp).background(color))
}

// ---- 加载（桌面启动页 splash 的圆环与随机文字）----

/**
 * 桌面 splash 的那组随机文案（`desktop/dist-splash/locales/zh.json` 的 `splash.lines`），
 * `{name}` 换成助手名。
 */
private val HANA_SPLASH_LINES = listOf(
    "{name} 想起了那天傍晚的光",
    "有些句子在记忆里发了芽",
    "Ta 在回忆里找到了你的轮廓",
    "风穿过那些旧对话",
    "那些文字泡在时间里，变得很软",
    "{name} 记得你那天笑了很久",
    "有一段记忆被你折了角",
    "Ta 把散落的情绪重新收好",
    "{name} 闻到了某个下午的橘子味",
    "那些对话还带着体温",
)

/** 桌面 splash 的圆环：accent-light 轨道 + accent 四分之一弧，1.2s 匀速转一圈（CSS `border-top-color` + spin 1.2s）。 */
@Composable
fun HanaSpinner(diameter: Dp = 24.dp, stroke: Dp = 2.dp, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "hanaSpinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing)),
        label = "hanaSpinnerAngle",
    )
    Canvas(modifier.size(diameter).graphicsLayer { rotationZ = angle }) {
        val sw = stroke.toPx()
        val topLeft = Offset(sw / 2f, sw / 2f)
        val arcSize = Size(size.width - sw, size.height - sw)
        drawArc(
            color = HanaTheme.AccentLight,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(sw),
        )
        drawArc(
            color = HanaTheme.Accent,
            startAngle = -135f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(sw, cap = StrokeCap.Round),
        )
    }
}

/** 桌面启动页的随机一行：打乱顺序，每 3s 淡出 0.4s → 换下一行 → 淡入（对应 splash 的 switching 过渡）。 */
@Composable
fun HanaSplashLines(agentName: String, modifier: Modifier = Modifier) {
    val lines = remember(agentName) {
        HANA_SPLASH_LINES.map { it.replace("{name}", agentName.ifBlank { "Hanako" }) }.shuffled()
    }
    var index by remember(lines) { mutableStateOf(0) }
    var shown by remember(lines) { mutableStateOf(true) }
    val alpha by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(400),
        label = "hanaSplashLineAlpha",
    )
    LaunchedEffect(lines) {
        while (true) {
            delay(3000)
            shown = false
            delay(400)
            index = (index + 1) % lines.size
            shown = true
        }
    }
    Text(
        lines[index],
        fontSize = 15.sp,
        lineHeight = 23.sp,
        fontFamily = FontFamily.Serif,
        color = HanaTheme.TextLight,
        textAlign = TextAlign.Center,
        modifier = modifier.graphicsLayer { this.alpha = alpha },
    )
}
