package com.hanago.app

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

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

    private val palette: Palette get() = if (isDark) Dark else Light

    val Bg: Color get() = palette.bg
    // 液态玻璃：卡片半透明（真模糊只 API 31+，低版本就靠半透明 + 高光描边）
    val BgCard: Color get() = if (glassState) palette.bgCard.copy(alpha = 0.72f) else palette.bgCard
    val Sidebar: Color get() = palette.sidebar
    val Text: Color get() = palette.text
    val TextLight: Color get() = palette.textLight
    val TextMuted: Color get() = palette.textMuted
    val Border: Color get() = if (glassState) palette.accent.copy(alpha = 0.45f) else palette.border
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
}
