package network.shirabe.linker.core

import kotlinx.serialization.Serializable

/**
 * 6 neutral ECG adaptive launcher icons matching Shirabe Linker's iOS icon catalog.
 *
 * Each entry corresponds 1:1 to an `<activity-alias>` declared in `AndroidManifest.xml`
 * and toggled via `PackageManager.setComponentEnabledSetting(..., DONT_KILL_APP)`.
 */
@Serializable
enum class AppIconVariant(
    val id: String,
    val aliasClassName: String,
    val labelKey: L10nKey,
    val previewBg: ShirabeRgb,
    val previewStrokeLeft: ShirabeRgb,
    val previewStrokeRight: ShirabeRgb,
    val isDefault: Boolean = false,
) {
    PULSE_DEFAULT(
        id = "PulseDefault",
        aliasClassName = "network.shirabe.linker.LauncherPulseDefault",
        labelKey = L10nKey.ICON_PULSE_DEFAULT,
        previewBg = ShirabeRgb(0x1C, 0x1B, 0x1A),
        previewStrokeLeft = ShirabeRgb(0xDF, 0x4D, 0x45),
        previewStrokeRight = ShirabeRgb(0xE0, 0xA6, 0x3E),
        isDefault = true,
    ),
    PULSE_LIGHT(
        id = "PulseLight",
        aliasClassName = "network.shirabe.linker.LauncherPulseLight",
        labelKey = L10nKey.ICON_PULSE_LIGHT,
        previewBg = ShirabeRgb(0xF6, 0xF5, 0xF2),
        previewStrokeLeft = ShirabeRgb(0xCF, 0x38, 0x2F),
        previewStrokeRight = ShirabeRgb(0xC6, 0x88, 0x1E),
    ),
    GRAPHITE_MONO(
        id = "GraphiteMono",
        aliasClassName = "network.shirabe.linker.LauncherGraphiteMono",
        labelKey = L10nKey.ICON_GRAPHITE_MONO,
        previewBg = ShirabeRgb(0x14, 0x14, 0x14),
        previewStrokeLeft = ShirabeRgb(0xED, 0xEB, 0xE7),
        previewStrokeRight = ShirabeRgb(0xED, 0xEB, 0xE7),
    ),
    PAPER_MONO(
        id = "PaperMono",
        aliasClassName = "network.shirabe.linker.LauncherPaperMono",
        labelKey = L10nKey.ICON_PAPER_MONO,
        previewBg = ShirabeRgb(0xF6, 0xF5, 0xF2),
        previewStrokeLeft = ShirabeRgb(0x1C, 0x1B, 0x1A),
        previewStrokeRight = ShirabeRgb(0x1C, 0x1B, 0x1A),
    ),
    AMBER_GOLD(
        id = "AmberGold",
        aliasClassName = "network.shirabe.linker.LauncherAmberGold",
        labelKey = L10nKey.ICON_AMBER_GOLD,
        previewBg = ShirabeRgb(0x1C, 0x1B, 0x1A),
        previewStrokeLeft = ShirabeRgb(0xE2, 0xA3, 0x45),
        previewStrokeRight = ShirabeRgb(0xE2, 0xA3, 0x45),
    ),
    PULSE_ADAPTIVE(
        id = "PulseAdaptive",
        aliasClassName = "network.shirabe.linker.LauncherPulseAdaptive",
        labelKey = L10nKey.ICON_PULSE_ADAPTIVE,
        previewBg = ShirabeRgb(0x2B, 0x2A, 0x28),
        previewStrokeLeft = ShirabeRgb(0xE2, 0xA3, 0x45),
        previewStrokeRight = ShirabeRgb(0xED, 0xEB, 0xE7),
    );

    companion object {
        val defaultVariant: AppIconVariant = PULSE_DEFAULT

        fun fromId(raw: String?): AppIconVariant =
            entries.firstOrNull { it.id == raw } ?: defaultVariant
    }
}
