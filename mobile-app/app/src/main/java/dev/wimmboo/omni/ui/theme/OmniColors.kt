package dev.wimmboo.omni.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class OmniColorPalette(
    val bg: Color,
    val bgSidebar: Color,
    val bgElevated: Color,
    val bgHover: Color,
    val bgActive: Color,
    val bgComposer: Color,
    val bgChip: Color,
    val bgModal: Color,
    val bgCodeBlock: Color,
    val bgCodeHeader: Color,
    val bgInlineCode: Color,
    val bgUserBubble: Color,
    val bgSuggestionChip: Color,
    val bgInputField: Color,
    val bgControl: Color,
    val border: Color,
    val borderSoft: Color,
    val borderStrong: Color,
    val text: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val textFaint: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val danger: Color,
    val dangerSoft: Color,
    val dangerBorder: Color,
    val success: Color,
    val successSoft: Color,
    val agentActive: Color,
    val agentActiveSoft: Color,
    val speed1: Color,
    val speed2: Color,
    val speed3: Color,
    val speed4: Color,
    val statusGood: Color,
    val statusWarning: Color,
    val statusSerious: Color,
    val statusCritical: Color,
    val incognito: Color,
    val incognitoSoft: Color,
    val emptyTitle: Color,
    val sendReadyBg: Color,
    val sendReadyFg: Color,
    val sendIdleBg: Color,
    val toastErrorBg: Color,
    val toastErrorBorder: Color,
    val toastErrorText: Color,
    val toastInfoBg: Color,
    val toastInfoBorder: Color,
    val toastInfoText: Color,
    val isIncognito: Boolean,
)

// Layered near-black (OLED-inspired) system, mirrored 1:1 from the web app's
// :root tokens in index.html: canvas -> sidebar -> surface -> elevated ->
// controls, separated by hairline white borders so controls stay legible.
val OmniDarkPalette = OmniColorPalette(
    bg = Color(0xFF0C0C0E),
    bgSidebar = Color(0xFF070708),
    bgElevated = Color(0xFF17171B),
    bgHover = Color(0xFF1F1F25),
    bgActive = Color(0xFF27272F),
    bgComposer = Color(0xFF141418),
    bgChip = Color(0xFF16161B),
    bgModal = Color(0xFF131316),
    bgCodeBlock = Color(0xFF070709),
    bgCodeHeader = Color(0xFF131316),
    bgInlineCode = Color(0xFF1D1D23),
    bgUserBubble = Color(0xFF17171C),
    bgSuggestionChip = Color(0xFF16161B),
    bgInputField = Color(0xFF0E0E11),
    bgControl = Color(0xFF1D1D23),
    border = Color(0x14FFFFFF),
    borderSoft = Color(0x1FFFFFFF),
    borderStrong = Color(0x33FFFFFF),
    text = Color(0xFFEFEDEA),
    textSecondary = Color(0xFFB9B7B1),
    textMuted = Color(0xFF8B8983),
    textFaint = Color(0xFF6F6D68),
    accent = Color(0xFFD9A782),
    accentSoft = Color(0x26D9A782),
    accentBorder = Color(0x57D9A782),
    danger = Color(0xFFE07B7B),
    dangerSoft = Color(0x24E07B7B),
    dangerBorder = Color(0x52E07B7B),
    success = Color(0xFF7AAD8A),
    successSoft = Color(0x297AAD8A),
    agentActive = Color(0xFF34D399),
    agentActiveSoft = Color(0x1F34D399),
    speed1 = Color(0xFFC69A70),
    speed2 = Color(0xFFDDB595),
    speed3 = Color(0xFFF0D0B6),
    speed4 = Color(0xFFFDEDDC),
    statusGood = Color(0xFF17B317),
    statusWarning = Color(0xFFFAB219),
    statusSerious = Color(0xFFEC835A),
    statusCritical = Color(0xFFD47878),
    incognito = Color(0xFFA89FD4),
    incognitoSoft = Color(0x24A89FD4),
    emptyTitle = Color(0xFFEFEDEA),
    sendReadyBg = Color(0xFFEFEDEA),
    sendReadyFg = Color(0xFF09090B),
    sendIdleBg = Color(0xFF1D1D23),
    toastErrorBg = Color(0xFF1A1214),
    toastErrorBorder = Color(0x52E07B7B),
    toastErrorText = Color(0xFFF0B6B6),
    toastInfoBg = Color(0xFF14141C),
    toastInfoBorder = Color(0x57A89FD4),
    toastInfoText = Color(0xFFD0C8EC),
    isIncognito = false,
)

val OmniIncognitoPalette = OmniDarkPalette.copy(
    bg = Color(0xFF0A0A0F),
    bgSidebar = Color(0xFF06060A),
    bgElevated = Color(0xFF15151F),
    bgHover = Color(0xFF1E1E2C),
    bgActive = Color(0xFF272738),
    bgComposer = Color(0xFF12121B),
    bgChip = Color(0xFF161621),
    bgModal = Color(0xFF111118),
    bgCodeBlock = Color(0xFF06060B),
    bgCodeHeader = Color(0xFF111118),
    bgInlineCode = Color(0xFF1C1C29),
    bgUserBubble = Color(0xFF161622),
    bgSuggestionChip = Color(0xFF161621),
    bgInputField = Color(0xFF0C0C13),
    bgControl = Color(0xFF1C1C29),
    accent = Color(0xFFA89FD4),
    accentSoft = Color(0x29A89FD4),
    accentBorder = Color(0x57A89FD4),
    emptyTitle = Color(0xFFCFC9E0),
    sendReadyBg = Color(0xFFA89FD4),
    sendReadyFg = Color(0xFF09090D),
    sendIdleBg = Color(0xFF1C1C29),
    isIncognito = true,
)

object ModeBadgeColors {
    @Immutable
    data class Style(val bg: Color, val fg: Color, val border: Color)

    val purple = Style(Color(0x2EA855F7), Color(0xFFD8B4FE), Color(0x59A855F7))
    val blue = Style(Color(0x2E3B82F6), Color(0xFF93C5FD), Color(0x593B82F6))
    val amber = Style(Color(0x2EF59E0B), Color(0xFFFCD34D), Color(0x59F59E0B))
    val emerald = Style(Color(0x2E10B981), Color(0xFF6EE7B7), Color(0x5910B981))
    val pink = Style(Color(0x2EF472B6), Color(0xFFF472B6), Color(0x59F472B6))

    fun forName(name: String?): Style = when (name?.lowercase()) {
        "purple" -> purple
        "blue" -> blue
        "emerald" -> emerald
        "pink" -> pink
        else -> amber
    }
}

val LocalOmniColors = staticCompositionLocalOf { OmniDarkPalette }
