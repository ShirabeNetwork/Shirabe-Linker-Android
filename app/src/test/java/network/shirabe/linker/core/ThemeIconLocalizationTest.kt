package network.shirabe.linker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeIconLocalizationTest {

    @Test
    fun allSixLocalesHaveCompleteNonEmptyTranslationsAndZeroBiometrics() {
        assertEquals(6, CompanionLocale.entries.size)
        val forbiddenBiometricTerms = listOf(
            "face id",
            "touch id",
            "windows hello",
            "fingerprint",
            "biometric",
            "指纹",
            "面容",
            "生物识别",
        )

        for (key in L10nKey.entries) {
            val table = L10n.translations[key]
            assertTrue("Missing translation table for $key", table != null)
            for (locale in CompanionLocale.entries) {
                val value = L10n.tr(key, locale)
                assertTrue("Empty translation for $key [$locale]", value.trim().isNotEmpty())
                assertNotEquals("Fallback enum name leaked for $key [$locale]", key.name, value)
                val lower = value.lowercase()
                for (forbidden in forbiddenBiometricTerms) {
                    assertFalse(
                        "Zero-biometrics invariant violated in $key [$locale]: $value",
                        lower.contains(forbidden),
                    )
                }
            }
        }

        // Verify all pairing & intermediate Wi-Fi SSID picker keys have full 6-locale parity
        val wifiPickerKeys = listOf(
            L10nKey.PAIR_CONNECTING,
            L10nKey.PAIR_RETRY,
            L10nKey.PAIR_SCAN_NEW_QR,
            L10nKey.PAIR_WINDOW_CLOSED_ERROR,
            L10nKey.PAIR_RATE_LIMITED_ERROR,
            L10nKey.PICK_WIFI_TITLE,
            L10nKey.PICK_WIFI_SUBTITLE,
            L10nKey.PICK_WIFI_CONNECTED_BADGE,
            L10nKey.PICK_WIFI_SHIZUKU_BADGE,
            L10nKey.PICK_WIFI_SCAN_BUTTON,
            L10nKey.PICK_WIFI_REFRESH_BUTTON,
            L10nKey.PICK_WIFI_SCANNING,
            L10nKey.PICK_WIFI_LOCATION_HINT,
            L10nKey.PICK_WIFI_EMPTY_HINT,
            L10nKey.PICK_WIFI_MANUAL_LABEL,
            L10nKey.PICK_WIFI_SKIP,
            L10nKey.PICK_WIFI_SAVED_TOAST,
            L10nKey.PICK_WIFI_AUTO_DETECTED_TOAST,
            L10nKey.CHANGE_WIFI_BUTTON,
            L10nKey.STATUS_GATEWAY_PAUSED,
            L10nKey.STATUS_LEFT_REGISTERED_LAN,
            L10nKey.GATEWAY_PAUSED_RESTARTING,
            L10nKey.GATEWAY_PAUSED_DISABLED,
            L10nKey.GATEWAY_PAUSED_ENHANCED_OFF,
            L10nKey.GATEWAY_PAUSED_SHUTTING_DOWN,
            L10nKey.GATEWAY_PAIRING_REVOKED_NOTICE,
        )
        for (key in wifiPickerKeys) {
            val table = L10n.translations[key]!!
            assertEquals("Expected all 6 locales for $key", 6, table.size)
            for (locale in CompanionLocale.entries) {
                assertTrue("Missing $locale for $key", table[locale]?.isNotBlank() == true)
            }
        }
    }

    @Test
    fun fourShirabeThemesMatchDesktopAndIosExactHexTokens() {
        assertEquals(4, ShirabeThemeScheme.entries.size)

        val darkGold = ShirabeThemeScheme.GRAPHITE_GOLD.palette
        assertTrue(darkGold.isDark)
        assertEquals("#1C1B1A", darkGold.windowBg.hexString)
        assertEquals("#272624", darkGold.cardBg.hexString)
        assertEquals("#E2A345", darkGold.accent.hexString)
        assertEquals("#E5735C", darkGold.statusDanger.hexString)

        val darkMono = ShirabeThemeScheme.GRAPHITE_MONO.palette
        assertTrue(darkMono.isDark)
        assertEquals("#141414", darkMono.windowBg.hexString)
        assertEquals("#EDEBE7", darkMono.accent.hexString)

        val paperMono = ShirabeThemeScheme.PAPER_MONO.palette
        assertFalse(paperMono.isDark)
        assertEquals("#F6F5F2", paperMono.windowBg.hexString)
        assertEquals("#1C1B1A", paperMono.accent.hexString)

        val lightGold = ShirabeThemeScheme.GRAPHITE_GOLD_LIGHT.palette
        assertFalse(lightGold.isDark)
        assertEquals("#F6F5F2", lightGold.windowBg.hexString)
        assertEquals("#A0691B", lightGold.accent.hexString)
    }

    @Test
    fun appIconCatalogHasSixUniqueNeutralEcgVariantsAndSingleDefault() {
        val icons = AppIconVariant.entries
        assertEquals(6, icons.size)
        assertEquals(6, icons.map { it.id }.toSet().size)
        assertEquals(6, icons.map { it.aliasClassName }.toSet().size)

        val defaults = icons.filter { it.isDefault }
        assertEquals(1, defaults.size)
        assertEquals(AppIconVariant.PULSE_DEFAULT, defaults.single())
        assertEquals("#DF4D45", AppIconVariant.PULSE_DEFAULT.previewStrokeLeft.hexString)
        assertEquals("#E0A63E", AppIconVariant.PULSE_DEFAULT.previewStrokeRight.hexString)

        // Verify round-trip lookup
        for (icon in icons) {
            assertEquals(icon, AppIconVariant.fromId(icon.id))
            for (locale in CompanionLocale.entries) {
                assertTrue(L10n.tr(icon.labelKey, locale).isNotBlank())
            }
        }
    }
}
