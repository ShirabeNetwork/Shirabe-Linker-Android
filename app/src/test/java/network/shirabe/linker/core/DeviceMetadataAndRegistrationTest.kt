package network.shirabe.linker.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceMetadataAndRegistrationTest {

    private val rpcJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun classifiesAndroidPhoneVsTabletFromWidthAndTabletFeature() {
        assertEquals(
            LAN_DEVICE_KIND_ANDROID_PHONE,
            DeviceMetadataClassifier.classifyDeviceKind(smallestScreenWidthDp = 360, hasTabletFeature = false),
        )
        assertEquals(
            LAN_DEVICE_KIND_ANDROID_PHONE,
            DeviceMetadataClassifier.classifyDeviceKind(smallestScreenWidthDp = 599, hasTabletFeature = false),
        )
        assertEquals(
            LAN_DEVICE_KIND_ANDROID_TABLET,
            DeviceMetadataClassifier.classifyDeviceKind(smallestScreenWidthDp = 600, hasTabletFeature = false),
        )
        assertEquals(
            LAN_DEVICE_KIND_ANDROID_TABLET,
            DeviceMetadataClassifier.classifyDeviceKind(smallestScreenWidthDp = 820, hasTabletFeature = false),
        )
        // Explicit tablet hardware feature overrides small width.
        assertEquals(
            LAN_DEVICE_KIND_ANDROID_TABLET,
            DeviceMetadataClassifier.classifyDeviceKind(smallestScreenWidthDp = 411, hasTabletFeature = true),
        )
    }

    @Test
    fun formatsChipNameFromApi31SocDeduplicatingVendorAndFallingBackToNonGenericHardware() {
        assertEquals(
            "Qualcomm SM8650",
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "Qualcomm",
                socModel = "SM8650",
                hardware = "qcom",
            ),
        )
        assertEquals(
            "Google Tensor G4",
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "Google",
                socModel = "Tensor G4",
                hardware = "caiman",
            ),
        )
        // Avoid duplicating manufacturer when socModel already starts with it.
        assertEquals(
            "Google Tensor G4",
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "Google",
                socModel = "Google Tensor G4",
                hardware = "caiman",
            ),
        )
        // API < 31 / unknown SoC falls back to non-generic Build.HARDWARE.
        assertEquals(
            "exynos2100",
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = null,
                socModel = null,
                hardware = "exynos2100",
            ),
        )
        assertEquals(
            "mt6989",
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "unknown",
                socModel = "unknown",
                hardware = "mt6989",
            ),
        )
        // Generic / emulator / unknown hardware is omitted cleanly (null).
        assertNull(
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "unknown",
                socModel = "unknown",
                hardware = "qcom",
            ),
        )
        assertNull(
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = null,
                socModel = null,
                hardware = "ranchu",
            ),
        )
        assertNull(
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = null,
                socModel = null,
                hardware = "goldfish",
            ),
        )
        assertNull(
            DeviceMetadataClassifier.formatChipName(
                socManufacturer = "",
                socModel = "  ",
                hardware = "",
            ),
        )
    }

    @Test
    fun buildsFullDeviceMetadataAndSerializesProtoJsonRequestCleanly() {
        val phoneMeta = DeviceMetadataClassifier.buildMetadata(
            manufacturer = "Samsung",
            model = "SM-S928B",
            device = "e3q",
            release = "15",
            sdkInt = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            socManufacturer = "Qualcomm",
            socModel = "SM8650",
            hardware = "qcom",
            smallestScreenWidthDp = 411,
            hasTabletFeature = false,
        )
        assertEquals("Samsung SM-S928B", phoneMeta.deviceName)
        assertEquals("SM-S928B", phoneMeta.deviceModel)
        assertEquals(LAN_DEVICE_KIND_ANDROID_PHONE, phoneMeta.deviceKind)
        assertEquals("SM-S928B", phoneMeta.modelIdentifier)
        assertEquals("Android", phoneMeta.osName)
        assertEquals("15", phoneMeta.osVersion)
        assertEquals("arm64-v8a", phoneMeta.cpuArch)
        assertEquals("Qualcomm SM8650", phoneMeta.chipName)

        val request = SelfRegisterCompanionDeviceRequestDto(
            deviceName = phoneMeta.deviceName,
            deviceModel = phoneMeta.deviceModel,
            osVersion = phoneMeta.osVersion,
            appVersion = "0.1.0",
            currentSsid = "Home-5G",
            reportedLanIpv4 = "192.168.1.91",
            deviceKind = phoneMeta.deviceKind,
            modelIdentifier = phoneMeta.modelIdentifier,
            osName = phoneMeta.osName,
            cpuArch = phoneMeta.cpuArch,
            chipName = phoneMeta.chipName,
        )
        val encoded = rpcJson.encodeToString(request)
        val obj = rpcJson.parseToJsonElement(encoded).jsonObject

        assertEquals("Samsung SM-S928B", obj["deviceName"]?.jsonPrimitive?.content)
        assertEquals("SM-S928B", obj["deviceModel"]?.jsonPrimitive?.content)
        assertEquals("15", obj["osVersion"]?.jsonPrimitive?.content)
        assertEquals("0.1.0", obj["appVersion"]?.jsonPrimitive?.content)
        assertEquals("Home-5G", obj["currentSsid"]?.jsonPrimitive?.content)
        assertEquals("192.168.1.91", obj["reportedLanIpv4"]?.jsonPrimitive?.content)
        assertEquals("LAN_DEVICE_KIND_ANDROID_PHONE", obj["deviceKind"]?.jsonPrimitive?.content)
        assertEquals("SM-S928B", obj["modelIdentifier"]?.jsonPrimitive?.content)
        assertEquals("Android", obj["osName"]?.jsonPrimitive?.content)
        assertEquals("arm64-v8a", obj["cpuArch"]?.jsonPrimitive?.content)
        assertEquals("Qualcomm SM8650", obj["chipName"]?.jsonPrimitive?.content)

        // When chipName is null (generic hardware / API < 31), ProtoJSON omits the key cleanly.
        val tabletMetaNoChip = DeviceMetadataClassifier.buildMetadata(
            manufacturer = "Google",
            model = "Google Pixel Tablet",
            device = "tangorpro",
            release = "15",
            sdkInt = 35,
            supportedAbis = listOf("arm64-v8a"),
            socManufacturer = null,
            socModel = null,
            hardware = "ranchu",
            smallestScreenWidthDp = 720,
            hasTabletFeature = false,
        )
        assertEquals("Google Pixel Tablet", tabletMetaNoChip.deviceName)
        assertEquals(LAN_DEVICE_KIND_ANDROID_TABLET, tabletMetaNoChip.deviceKind)
        assertNull(tabletMetaNoChip.chipName)

        val tabletReq = SelfRegisterCompanionDeviceRequestDto(
            deviceName = tabletMetaNoChip.deviceName,
            deviceModel = tabletMetaNoChip.deviceModel,
            osVersion = tabletMetaNoChip.osVersion,
            appVersion = "0.1.0",
            currentSsid = "Home-5G",
            reportedLanIpv4 = "192.168.1.92",
            deviceKind = tabletMetaNoChip.deviceKind,
            modelIdentifier = tabletMetaNoChip.modelIdentifier,
            osName = tabletMetaNoChip.osName,
            cpuArch = tabletMetaNoChip.cpuArch,
            chipName = tabletMetaNoChip.chipName,
        )
        val tabletObj = rpcJson.parseToJsonElement(rpcJson.encodeToString(tabletReq)).jsonObject
        assertEquals("LAN_DEVICE_KIND_ANDROID_TABLET", tabletObj["deviceKind"]?.jsonPrimitive?.content)
        assertFalse("chipName must be omitted when null", tabletObj.containsKey("chipName"))
    }

    @Test
    fun parsesAndSanitizesOptionalEventsPathInSelfRegisterResponse() {
        val withCustomPath = """
        {
          "deviceId": "companion:cli_01",
          "observedPeerIp": "192.168.1.91",
          "observedPeerMac": "aa:bb:cc:dd:ee:ff",
          "registeredInDevices": true,
          "managedInDhcp": true,
          "updatedUnixSecs": "1797600123",
          "eventsPath": "/api/v1/companion/events"
        }
        """.trimIndent()
        val decoded = rpcJson.decodeFromString<SelfRegisterCompanionDeviceResponseDto>(withCustomPath)
        assertEquals("/api/v1/companion/events", decoded.eventsPath)
        assertEquals("/api/v1/companion/events", decoded.effectiveEventsPath)
        val snap = decoded.toSnapshot()
        assertEquals("/api/v1/companion/events", snap.eventsPath)
        assertEquals("/api/v1/companion/events", snap.effectiveEventsPath)

        // Custom valid relative path is preserved.
        val customRelative = """{"deviceId":"companion:cli_02","eventsPath":"/api/v2/events"}"""
        val decodedCustom = rpcJson.decodeFromString<SelfRegisterCompanionDeviceResponseDto>(customRelative)
        assertEquals("/api/v2/events", decodedCustom.effectiveEventsPath)
        assertEquals("/api/v2/events", decodedCustom.toSnapshot().effectiveEventsPath)

        // Missing, blank, or unsafe eventsPath defaults safely to /api/v1/companion/events.
        val omitted = rpcJson.decodeFromString<SelfRegisterCompanionDeviceResponseDto>("""{"deviceId":"c3"}""")
        assertNull(omitted.eventsPath)
        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, omitted.effectiveEventsPath)
        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, omitted.toSnapshot().effectiveEventsPath)

        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, sanitizeCompanionEventsPath(""))
        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, sanitizeCompanionEventsPath("https://evil.example/sse"))
        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, sanitizeCompanionEventsPath("/api/v1/events?x=1"))
        assertEquals(DEFAULT_COMPANION_EVENTS_PATH, sanitizeCompanionEventsPath("/api/../secret"))
        assertTrue(sanitizeOptionalEventsPath("/api/v1/companion/events") == "/api/v1/companion/events")
    }
}
