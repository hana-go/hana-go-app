package com.hanago.app

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Hana 桌面端「新暖纸」主题（desktop/src/themes/new-warm-paper.css）的 Compose 对照。
 * 纸本 + 墨 5 档 + 印章青蓝 accent + 0.5px hairline + 极方圆角：
 *   bg #F5EFE4 · card #FBF7EE · sidebar #EFE8DB · text #2A2622 · border #D8CFBE · accent #537D96
 */
object HanaTheme {
    val Bg = Color(0xFFF5EFE4)
    val BgCard = Color(0xFFFBF7EE)
    val Sidebar = Color(0xFFEFE8DB)
    val Text = Color(0xFF2A2622)
    val TextLight = Color(0xFF4A433C)
    val TextMuted = Color(0xFF6B6158)
    val Border = Color(0xFFD8CFBE)
    val Accent = Color(0xFF537D96)
    val AccentLight = Color(0x14537D96) // rgba(83,125,150,0.08)
    val Green = Color(0xFF4A6B4A)
    val Danger = Color(0xFF8B2C1F)
    val Hairline = Color(0x14000000) // rgba(0,0,0,0.08)
    val UserBubble = Color(0x0B000000) // rgba(0,0,0,0.045)
    val ToolBg = Color(0x082A2622) // rgba(42,38,34,0.03)
    val OverlaySubtle = Color(0x082A2622)
    val White = Color(0xFFFFFFFF)

    val scheme = lightColorScheme(
        primary = Accent,
        onPrimary = White,
        primaryContainer = AccentLight,
        onPrimaryContainer = Text,
        secondary = Accent,
        onSecondary = White,
        background = Bg,
        onBackground = Text,
        surface = BgCard,
        onSurface = Text,
        surfaceVariant = Sidebar,
        onSurfaceVariant = TextMuted,
        outline = Border,
        outlineVariant = Hairline,
        error = Danger,
        onError = White,
    )
}
