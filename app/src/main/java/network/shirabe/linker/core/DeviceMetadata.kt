package network.shirabe.linker.core

/** ProtoJSON enum wire value for Android smartphones (`LanDeviceKind.LAN_DEVICE_KIND_ANDROID_PHONE`). */
const val LAN_DEVICE_KIND_ANDROID_PHONE: String = "LAN_DEVICE_KIND_ANDROID_PHONE"

/** ProtoJSON enum wire value for Android tablets (`LanDeviceKind.LAN_DEVICE_KIND_ANDROID_TABLET`). */
const val LAN_DEVICE_KIND_ANDROID_TABLET: String = "LAN_DEVICE_KIND_ANDROID_TABLET"

/** Canonical OS name sent in `SelfRegisterCompanionDeviceRequest.osName`. */
const val ANDROID_OS_NAME: String = "Android"

/**
 * Pure, testable device hardware/OS/SoC metadata bundle reported during
 * `NetworkService/SelfRegisterCompanionDevice`.
 */
data class CompanionDeviceMetadata(
    val deviceName: String,
    val deviceModel: String,
    val deviceKind: String,
    val modelIdentifier: String?,
    val osName: String = ANDROID_OS_NAME,
    val osVersion: String,
    val cpuArch: String?,
    val chipName: String?,
)

/**
 * Pure-Kotlin classifier and formatter for Android device hardware/OS/SoC metadata
 * (zero Android runtime calls, 100% JVM unit-testable).
 */
object DeviceMetadataClassifier {
    const val TABLET_SMALLEST_WIDTH_DP_THRESHOLD: Int = 600

    private val GENERIC_HARDWARE_NAMES: Set<String> = setOf(
        "unknown",
        "generic",
        "default",
        "ranchu",
        "goldfish",
        "cutf_cvm",
        "vbox86",
        "android",
        "android_x86",
        "emulator",
        "qcom",
    )

    /**
     * Classifies an Android device as tablet (`LAN_DEVICE_KIND_ANDROID_TABLET`) when
     * `smallestScreenWidthDp >= 600` or an explicit tablet feature flag is present,
     * otherwise phone (`LAN_DEVICE_KIND_ANDROID_PHONE`).
     */
    fun classifyDeviceKind(
        smallestScreenWidthDp: Int,
        hasTabletFeature: Boolean = false,
    ): String = if (smallestScreenWidthDp >= TABLET_SMALLEST_WIDTH_DP_THRESHOLD || hasTabletFeature) {
        LAN_DEVICE_KIND_ANDROID_TABLET
    } else {
        LAN_DEVICE_KIND_ANDROID_PHONE
    }

    /**
     * Formats the SoC / chip name from API 31+ `Build.SOC_MANUFACTURER` + `Build.SOC_MODEL`,
     * avoiding duplicated manufacturer prefixes (e.g. `"Google Tensor G4"` rather than
     * `"Google Google Tensor G4"`), falling back to non-generic `Build.HARDWARE`, or `null`
     * when unavailable/generic so the optional ProtoJSON field is omitted cleanly.
     */
    fun formatChipName(
        socManufacturer: String?,
        socModel: String?,
        hardware: String?,
    ): String? {
        val cleanManuf = cleanToken(socManufacturer)
        val cleanModel = cleanToken(socModel)
        if (cleanModel != null) {
            return combineVendorAndModel(cleanManuf, cleanModel)
        }

        val cleanHardware = cleanToken(hardware)?.takeUnless { candidate ->
            candidate.lowercase() in GENERIC_HARDWARE_NAMES
        }
        if (cleanHardware != null) {
            return combineVendorAndModel(cleanManuf, cleanHardware)
        }

        return null
    }

    /**
     * Resolves `modelIdentifier` (e.g. `"SM-S928B"`, `"Pixel 9 Pro"`), preferring `Build.MODEL`
     * and falling back to `Build.DEVICE`. Returns `null` if both are blank/unknown.
     */
    fun resolveModelIdentifier(model: String?, device: String?): String? =
        cleanToken(model) ?: cleanToken(device)

    /**
     * Formats a clean display name from `Build.MANUFACTURER` + `Build.MODEL`, avoiding duplicate
     * manufacturer prefixes (e.g. `"Google Pixel 9 Pro"`, `"Samsung SM-S928B"`).
     */
    fun resolveDeviceName(
        manufacturer: String?,
        model: String?,
        device: String? = null,
    ): String {
        val cleanManuf = cleanToken(manufacturer)
        val cleanModel = cleanToken(model)
        if (cleanModel != null) {
            return combineVendorAndModel(cleanManuf, cleanModel)
        }
        return cleanToken(device) ?: cleanManuf ?: "Android Device"
    }

    /** Resolves `osVersion` (e.g. `"15"` from `Build.VERSION.RELEASE`), falling back to `"API <n>"`. */
    fun resolveOsVersion(release: String?, sdkInt: Int): String =
        cleanToken(release) ?: if (sdkInt > 0) "API $sdkInt" else ""

    /** Resolves primary CPU ABI (e.g. `"arm64-v8a"`) from `Build.SUPPORTED_ABIS`. */
    fun resolveCpuArch(supportedAbis: List<String>): String? =
        supportedAbis.firstNotNullOfOrNull { cleanToken(it) }

    fun buildMetadata(
        manufacturer: String?,
        model: String?,
        device: String?,
        release: String?,
        sdkInt: Int,
        supportedAbis: List<String>,
        socManufacturer: String?,
        socModel: String?,
        hardware: String?,
        smallestScreenWidthDp: Int,
        hasTabletFeature: Boolean = false,
    ): CompanionDeviceMetadata {
        val modelId = resolveModelIdentifier(model = model, device = device)
        return CompanionDeviceMetadata(
            deviceName = resolveDeviceName(manufacturer = manufacturer, model = model, device = device),
            deviceModel = cleanToken(model) ?: modelId.orEmpty(),
            deviceKind = classifyDeviceKind(
                smallestScreenWidthDp = smallestScreenWidthDp,
                hasTabletFeature = hasTabletFeature,
            ),
            modelIdentifier = modelId,
            osName = ANDROID_OS_NAME,
            osVersion = resolveOsVersion(release = release, sdkInt = sdkInt),
            cpuArch = resolveCpuArch(supportedAbis),
            chipName = formatChipName(
                socManufacturer = socManufacturer,
                socModel = socModel,
                hardware = hardware,
            ),
        )
    }

    private fun combineVendorAndModel(vendor: String?, model: String): String {
        if (vendor == null) return model
        if (model.equals(vendor, ignoreCase = true)) return model
        if (model.startsWith(vendor, ignoreCase = true)) {
            val next = model.getOrNull(vendor.length)
            if (next == null || next == ' ' || next == '-' || next == '_') {
                return model
            }
        }
        return "$vendor $model"
    }

    private fun cleanToken(raw: String?): String? {
        val trimmed = raw?.trim()?.replace(Regex("""\s+"""), " ") ?: return null
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return null
        return trimmed
    }
}
