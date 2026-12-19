package network.shirabe.linker.core

import kotlinx.serialization.Serializable

/**
 * Straight sRGB 8-bit color token mirrored 1:1 from Shirabe Desktop (`crates/theme/src/lib.rs`)
 * and iOS `ShirabeLinkerCore/Theme.swift`.
 */
data class ShirabeRgb(
    val r: Int,
    val g: Int,
    val b: Int,
) {
    init {
        require(r in 0..255 && g in 0..255 && b in 0..255) { "RGB components must be in 0..255" }
    }

    val argbLong: Long
        get() = (0xFFL shl 24) or ((r.toLong() and 0xFFL) shl 16) or ((g.toLong() and 0xFFL) shl 8) or (b.toLong() and 0xFFL)

    val hexString: String
        get() = "#%02X%02X%02X".format(r, g, b)
}

/** Official Shirabe built-in color schemes (exact parity with desktop Shirabe & iOS Shirabe Linker). */
@Serializable
enum class ShirabeThemeScheme(
    val wireValue: String,
    val displayName: String,
    val isDark: Boolean,
) {
    GRAPHITE_GOLD("graphite-gold", "Graphite & Gold", true),
    GRAPHITE_MONO("graphite-mono", "Graphite Mono", true),
    PAPER_MONO("paper-mono", "Paper Mono", false),
    GRAPHITE_GOLD_LIGHT("graphite-gold-light", "Graphite & Gold Light", false);

    val palette: ShirabePalette
        get() = when (this) {
            GRAPHITE_GOLD -> ShirabePalette(
                isDark = true,
                windowBg = ShirabeRgb(0x1C, 0x1B, 0x1A),
                railBg = ShirabeRgb(0x18, 0x17, 0x16),
                cardBg = ShirabeRgb(0x27, 0x26, 0x24),
                cardHover = ShirabeRgb(0x32, 0x30, 0x2E),
                elevatedBg = ShirabeRgb(0x2B, 0x2A, 0x28),
                border = ShirabeRgb(0x34, 0x32, 0x30),
                divider = ShirabeRgb(0x31, 0x30, 0x2E),
                textPrimary = ShirabeRgb(0xED, 0xEB, 0xE7),
                textSecondary = ShirabeRgb(0xB5, 0xB0, 0xA8),
                textTertiary = ShirabeRgb(0x9A, 0x94, 0x8A),
                accent = ShirabeRgb(0xE2, 0xA3, 0x45),
                accentFg = ShirabeRgb(0x1C, 0x1B, 0x1A),
                accentSoft = ShirabeRgb(0x41, 0x38, 0x29),
                statusOk = ShirabeRgb(0x7C, 0xC4, 0x8A),
                statusWarn = ShirabeRgb(0xE2, 0xA3, 0x45),
                statusDanger = ShirabeRgb(0xE5, 0x73, 0x5C),
                info = ShirabeRgb(0x6F, 0xA8, 0xE8),
                pillBg = ShirabeRgb(0x3D, 0x3B, 0x38),
                trackBg = ShirabeRgb(0x16, 0x15, 0x14),
            )
            GRAPHITE_MONO -> ShirabePalette(
                isDark = true,
                windowBg = ShirabeRgb(0x14, 0x14, 0x14),
                railBg = ShirabeRgb(0x11, 0x11, 0x11),
                cardBg = ShirabeRgb(0x1F, 0x1F, 0x1F),
                cardHover = ShirabeRgb(0x2B, 0x2B, 0x2B),
                elevatedBg = ShirabeRgb(0x26, 0x26, 0x26),
                border = ShirabeRgb(0x2E, 0x2E, 0x2E),
                divider = ShirabeRgb(0x2B, 0x2B, 0x2B),
                textPrimary = ShirabeRgb(0xEF, 0xEF, 0xEF),
                textSecondary = ShirabeRgb(0xA8, 0xA8, 0xA8),
                textTertiary = ShirabeRgb(0x84, 0x84, 0x84),
                accent = ShirabeRgb(0xED, 0xEB, 0xE7),
                accentFg = ShirabeRgb(0x14, 0x14, 0x14),
                accentSoft = ShirabeRgb(0x34, 0x34, 0x34),
                statusOk = ShirabeRgb(0x7C, 0xC4, 0x8A),
                statusWarn = ShirabeRgb(0xE2, 0xA3, 0x45),
                statusDanger = ShirabeRgb(0xE5, 0x73, 0x5C),
                info = ShirabeRgb(0x6F, 0xA8, 0xE8),
                pillBg = ShirabeRgb(0x32, 0x32, 0x32),
                trackBg = ShirabeRgb(0x0E, 0x0E, 0x0E),
            )
            PAPER_MONO -> ShirabePalette(
                isDark = false,
                windowBg = ShirabeRgb(0xF6, 0xF5, 0xF2),
                railBg = ShirabeRgb(0xE6, 0xE5, 0xE1),
                cardBg = ShirabeRgb(0xFF, 0xFF, 0xFF),
                cardHover = ShirabeRgb(0xEF, 0xED, 0xE8),
                elevatedBg = ShirabeRgb(0xF4, 0xF3, 0xEF),
                border = ShirabeRgb(0xE4, 0xE3, 0xDF),
                divider = ShirabeRgb(0xEA, 0xE9, 0xE5),
                textPrimary = ShirabeRgb(0x1C, 0x1B, 0x1A),
                textSecondary = ShirabeRgb(0x5C, 0x58, 0x52),
                textTertiary = ShirabeRgb(0x7A, 0x75, 0x6D),
                accent = ShirabeRgb(0x1C, 0x1B, 0x1A),
                accentFg = ShirabeRgb(0xFF, 0xFF, 0xFF),
                accentSoft = ShirabeRgb(0xEA, 0xE9, 0xE5),
                statusOk = ShirabeRgb(0x2E, 0x8B, 0x47),
                statusWarn = ShirabeRgb(0xB7, 0x79, 0x1F),
                statusDanger = ShirabeRgb(0xC9, 0x3B, 0x2B),
                info = ShirabeRgb(0x2B, 0x6C, 0xB0),
                pillBg = ShirabeRgb(0xE8, 0xE7, 0xE3),
                trackBg = ShirabeRgb(0xE4, 0xE3, 0xDE),
            )
            GRAPHITE_GOLD_LIGHT -> ShirabePalette(
                isDark = false,
                windowBg = ShirabeRgb(0xF6, 0xF5, 0xF2),
                railBg = ShirabeRgb(0xEB, 0xE9, 0xE4),
                cardBg = ShirabeRgb(0xFF, 0xFF, 0xFF),
                cardHover = ShirabeRgb(0xEF, 0xED, 0xE8),
                elevatedBg = ShirabeRgb(0xF4, 0xF3, 0xEF),
                border = ShirabeRgb(0xE4, 0xE2, 0xDC),
                divider = ShirabeRgb(0xEA, 0xE8, 0xE2),
                textPrimary = ShirabeRgb(0x1C, 0x1B, 0x1A),
                textSecondary = ShirabeRgb(0x5C, 0x58, 0x52),
                textTertiary = ShirabeRgb(0x7A, 0x75, 0x6D),
                accent = ShirabeRgb(0xA0, 0x69, 0x1B),
                accentFg = ShirabeRgb(0xFF, 0xFF, 0xFF),
                accentSoft = ShirabeRgb(0xF5, 0xEC, 0xDB),
                statusOk = ShirabeRgb(0x2E, 0x8B, 0x47),
                statusWarn = ShirabeRgb(0xB7, 0x79, 0x1F),
                statusDanger = ShirabeRgb(0xC9, 0x3B, 0x2B),
                info = ShirabeRgb(0x2B, 0x6C, 0xB0),
                pillBg = ShirabeRgb(0xE8, 0xE7, 0xE3),
                trackBg = ShirabeRgb(0xE4, 0xE3, 0xDE),
            )
        }

    companion object {
        fun fromWireValue(raw: String?): ShirabeThemeScheme =
            entries.firstOrNull { it.wireValue == raw } ?: GRAPHITE_GOLD
    }
}

data class ShirabePalette(
    val isDark: Boolean,
    val windowBg: ShirabeRgb,
    val railBg: ShirabeRgb,
    val cardBg: ShirabeRgb,
    val cardHover: ShirabeRgb,
    val elevatedBg: ShirabeRgb,
    val border: ShirabeRgb,
    val divider: ShirabeRgb,
    val textPrimary: ShirabeRgb,
    val textSecondary: ShirabeRgb,
    val textTertiary: ShirabeRgb,
    val accent: ShirabeRgb,
    val accentFg: ShirabeRgb,
    val accentSoft: ShirabeRgb,
    val statusOk: ShirabeRgb,
    val statusWarn: ShirabeRgb,
    val statusDanger: ShirabeRgb,
    val info: ShirabeRgb,
    val pillBg: ShirabeRgb,
    val trackBg: ShirabeRgb,
)
