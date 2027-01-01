package com.hanago.app

import androidx.compose.animation.core.Animatable
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

/** 外观：浅色用桌面「新暖纸」，深色用桌面「青夜」。跟随时看系统。 */
enum class ThemeMode(val wire: String, val label: String) {
    System("system", "跟随系统"),
    Light("light", "浅色"),
    Dark("dark", "深色");

    companion object {
        fun parse(wire: String?): ThemeMode = entries.firstOrNull { it.wire == wire } ?: System
    }
}

/**
 * Hana 桌面端「新暖纸」主题（desktop/src/themes/new-warm-paper.css）的 Compose 对照，
 * 外加桌面「青夜」（midnight.css）作为深色。
 * 纸本 + 墨 5 档 + 印章青蓝 accent + 0.5px hairline + 极方圆角：
 *   bg #F5EFE4 · card #FBF7EE · sidebar #EFE8DB · text #2A2622 · border #D8CFBE · accent #537D96
 *
 * 颜色是随 [mode] 变化的 getter：在 Compose 里读它们会自动订阅变化，切换外观立即重组。
 */
object HanaTheme {

    data class Palette(
        val bg: Color,
        val bgCard: Color,
        val sidebar: Color,
        val text: Color,
        val textLight: Color,
        val textMuted: Color,
        val border: Color,
        val accent: Color,
        val accentLight: Color,
        val green: Color,
        val danger: Color,
        val hairline: Color,
        val userBubble: Color,
        val toolBg: Color,
        val overlaySubtle: Color,
        val overlayLight: Color,
        val overlayMedium: Color,
        val onAccent: Color,
    )

    private val Light = Palette(
        bg = Color(0xFFF5EFE4),
        bgCard = Color(0xFFFBF7EE),
        sidebar = Color(0xFFEFE8DB),
        text = Color(0xFF2A2622),
        textLight = Color(0xFF4A433C),
        textMuted = Color(0xFF6B6158),
        border = Color(0xFFD8CFBE),
        accent = Color(0xFF537D96),
        accentLight = Color(0x14537D96), // rgba(83,125,150,0.08)
        green = Color(0xFF4A6B4A),
        danger = Color(0xFF8B2C1F),
        hairline = Color(0x14000000), // rgba(0,0,0,0.08)
        userBubble = Color(0x0B000000), // rgba(0,0,0,0.045)
        toolBg = Color(0x082A2622), // rgba(42,38,34,0.03)
        overlaySubtle = Color(0x082A2622),
        overlayLight = Color(0x0A2A2622), // rgba(42,38,34,0.04)
        overlayMedium = Color(0x142A2622), // rgba(42,38,34,0.08)
        onAccent = Color(0xFFFFFFFF),
    )

    /** 桌面「青夜」：深青蓝底 + 暖玫瑰 accent。 */
    private val Dark = Palette(
        bg = Color(0xFF3B4A54),
        bgCard = Color(0xFF445560),
        sidebar = Color(0xFF34424B),
        text = Color(0xFFE1EAF0),
        textLight = Color(0xFFB7C5CE),
        textMuted = Color(0xFFA3B5C0),
        border = Color(0x29AA798D), // rgba(170,121,141,0.16)
        accent = Color(0xFFC99AAF),
        accentLight = Color(0x1CC99AAF), // rgba(201,154,175,0.11)
        green = Color(0xFF8CC790),
        danger = Color(0xFFC77070),
        hairline = Color(0x14FFFFFF), // rgba(255,255,255,0.08)
        userBubble = Color(0x1AAA798D), // rgba(170,121,141,0.10)
        toolBg = Color(0x08FFFFFF), // rgba(255,255,255,0.03)
        overlaySubtle = Color(0x08FFFFFF),
        overlayLight = Color(0x0DFFFFFF), // rgba(255,255,255,0.05)
        overlayMedium = Color(0x14FFFFFF), // rgba(255,255,255,0.08)
        onAccent = Color(0xFF2A2622),
    )

    private var modeState by mutableStateOf(ThemeMode.System)
    private var systemDarkState by mutableStateOf(false)
    private var glassState by mutableStateOf(false)

    // 显示中的调色板与玻璃因子（由 [HanaThemeAnimator] 逐帧推进；静止时就是目标值）。
    // 颜色读取都走这两个 state，所以主题 / 玻璃切换时读色的组件自动逐帧重组。
    private var shownPalette by mutableStateOf(Light)
    private var glassFactor by mutableStateOf(0f)

    /** 外观页的独立开关「启用雷霆大圆角 + 液态玻璃」（叠加在浅/深/跟随系统上，不是第三套主题）。 */
    fun setGlass(on: Boolean) {
        glassState = on
    }

    val glass: Boolean get() = glassState

    val isDark: Boolean
        get() = when (modeState) {
            ThemeMode.System -> systemDarkState
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
        }

    private val palette: Palette get() = shownPalette

    val Bg: Color get() = palette.bg
    // 液态玻璃：卡片半透明（真模糊只 API 31+，低版本就靠半透明 + 高光描边）；透明度跟 glassFactor 走才可过渡
    val BgCard: Color get() = palette.bgCard.copy(alpha = palette.bgCard.alpha * (1f - 0.28f * glassFactor))
    val Sidebar: Color get() = palette.sidebar
    val Text: Color get() = palette.text
    val TextLight: Color get() = palette.textLight
    val TextMuted: Color get() = palette.textMuted
    val Border: Color
        get() = if (glassFactor <= 0f) palette.border
        else lerp(palette.border, palette.accent.copy(alpha = 0.45f), glassFactor)
    val Accent: Color get() = palette.accent
    val AccentLight: Color get() = palette.accentLight
    val Green: Color get() = palette.green
    val Danger: Color get() = palette.danger
    val Hairline: Color get() = palette.hairline
    val UserBubble: Color get() = palette.userBubble
    val ToolBg: Color get() = palette.toolBg
    val OverlaySubtle: Color get() = palette.overlaySubtle
    val OverlayLight: Color get() = palette.overlayLight
    val OverlayMedium: Color get() = palette.overlayMedium

    /** 印章色块上的前景（浅色纸上是白，青夜里是深墨）。 */
    val White: Color get() = palette.onAccent

    val scheme get() = if (isDark) darkScheme else lightScheme

    private val lightScheme = lightColorScheme(
        primary = Light.accent,
        onPrimary = Light.onAccent,
        primaryContainer = Light.accentLight,
        onPrimaryContainer = Light.text,
        secondary = Light.accent,
        onSecondary = Light.onAccent,
        background = Light.bg,
        onBackground = Light.text,
        surface = Light.bgCard,
        onSurface = Light.text,
        surfaceVariant = Light.sidebar,
        onSurfaceVariant = Light.textMuted,
        outline = Light.border,
        outlineVariant = Light.hairline,
        error = Light.danger,
        onError = Light.onAccent,
    )

    private val darkScheme = darkColorScheme(
        primary = Dark.accent,
        onPrimary = Dark.onAccent,
        primaryContainer = Dark.accentLight,
        onPrimaryContainer = Dark.text,
        secondary = Dark.accent,
        onSecondary = Dark.onAccent,
        background = Dark.bg,
        onBackground = Dark.text,
        surface = Dark.bgCard,
        onSurface = Dark.text,
        surfaceVariant = Dark.sidebar,
        onSurfaceVariant = Dark.textMuted,
        outline = Dark.border,
        outlineVariant = Dark.hairline,
        error = Dark.danger,
        onError = Dark.onAccent,
    )

    fun setMode(next: ThemeMode) {
        if (modeState != next) modeState = next
    }

    fun setSystemDark(dark: Boolean) {
        if (systemDarkState != dark) systemDarkState = dark
    }

    // ---- 过渡（由 HanaThemeAnimator 驱动）----

    internal fun targetPalette(dark: Boolean): Palette = if (dark) Dark else Light

    internal fun displayedPalette(): Palette = shownPalette

    internal fun displayedGlass(): Float = glassFactor

    /** 直接落到目标（首次组合）：不播动画。 */
    internal fun settle(dark: Boolean, glass: Boolean) {
        shownPalette = targetPalette(dark)
        glassFactor = if (glass) 1f else 0f
    }

    /** 过渡中的一帧：调色板与玻璃因子按 t 插值。 */
    internal fun applyFrame(from: Palette, to: Palette, t: Float, glassFrom: Float, glassTo: Float) {
        shownPalette = if (t >= 1f) to else lerpPalette(from, to, t)
        glassFactor = glassFrom + (glassTo - glassFrom) * t
    }

    private fun lerpPalette(a: Palette, b: Palette, t: Float): Palette = Palette(
        bg = lerp(a.bg, b.bg, t),
        bgCard = lerp(a.bgCard, b.bgCard, t),
        sidebar = lerp(a.sidebar, b.sidebar, t),
        text = lerp(a.text, b.text, t),
        textLight = lerp(a.textLight, b.textLight, t),
        textMuted = lerp(a.textMuted, b.textMuted, t),
        border = lerp(a.border, b.border, t),
        accent = lerp(a.accent, b.accent, t),
        accentLight = lerp(a.accentLight, b.accentLight, t),
        green = lerp(a.green, b.green, t),
        danger = lerp(a.danger, b.danger, t),
        hairline = lerp(a.hairline, b.hairline, t),
        userBubble = lerp(a.userBubble, b.userBubble, t),
        toolBg = lerp(a.toolBg, b.toolBg, t),
        overlaySubtle = lerp(a.overlaySubtle, b.overlaySubtle, t),
        overlayLight = lerp(a.overlayLight, b.overlayLight, t),
        overlayMedium = lerp(a.overlayMedium, b.overlayMedium, t),
        onAccent = lerp(a.onAccent, b.onAccent, t),
    )
}

/**
 * 外观切换过渡（hana-style §1，slow .25s ease-out）：深/浅色之间 18 个颜色逐帧 lerp，
 * 玻璃开关的因子（大圆角之外的卡片透明度、高亮描边）走同一条时间轴。首次组合直接落到目标，不播动画。
 * 放在根部组合一次（MainActivity.HanaRoot）；圆角过渡在 HanaRadiusDp 里自己管。
 */
@Composable
fun HanaThemeAnimator() {
    val dark = HanaTheme.isDark
    val glass = HanaTheme.glass
    val target = HanaTheme.targetPalette(dark)
    val first = remember { booleanArrayOf(true) }
    val progress = remember { Animatable(1f) }

    if (first[0]) {
        // 首次组合：直接对齐当前目标（和 setMode / setGlass 同款的组合期写入，不闪一帧旧色）
        first[0] = false
        HanaTheme.settle(dark, glass)
    }

    LaunchedEffect(dark, glass) {
        val toGlass = if (glass) 1f else 0f
        val from = HanaTheme.displayedPalette()
        val fromGlass = HanaTheme.displayedGlass()
        if (from == target && fromGlass == toGlass) return@LaunchedEffect
        progress.snapTo(0f)
        progress.animateTo(1f, hanaTween()) {
            HanaTheme.applyFrame(from, target, value, fromGlass, toGlass)
        }
        HanaTheme.applyFrame(from, target, 1f, fromGlass, toGlass)
    }
}
