package network.shirabe.linker.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Default relative LAN HTTPS path for the bidirectional Companion lifecycle SSE stream. */
const val DEFAULT_COMPANION_EVENTS_PATH: String = "/api/v1/companion/events"

/** Default relative LAN HTTPS path for signed Gateway online health probing. */
const val DEFAULT_GATEWAY_HEALTH_PATH: String = "/health"

/** Gateway offline reasons sent in SSE `event: gateway_going_offline`. */
enum class GatewayOfflineReason(val wireValue: String) {
    RESTARTING("restarting"),
    GATEWAY_DISABLED("gateway_disabled"),
    ENHANCED_MODE_DISABLED("enhanced_mode_disabled"),
    SHUTTING_DOWN("shutting_down"),
    REVOKED("revoked"),
    UNKNOWN("unknown");

    /** `true` only when the Mac Gateway explicitly revoked this companion's pairing. */
    val wipesPairingCredentials: Boolean
        get() = this == REVOKED

    companion object {
        fun fromWireValue(raw: String?): GatewayOfflineReason {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: UNKNOWN
        }
    }
}

/** High-level companion gateway lifecycle state driven by SSE events and `/health` recovery. */
enum class GatewayLifecycleState {
    /** No active lifecycle stream yet (unpaired or not yet subscribed). */
    IDLE,
    /** Connected to the Mac Gateway lifecycle stream with gateway online. */
    CONNECTED,
    /**
     * Gateway announced a non-revoked offline transition (`restarting`, `gateway_disabled`,
     * `enhanced_mode_disabled`, `shutting_down`). Pairing credentials remain intact, system
     * HTTP proxy is immediately cleared (`:0`), and periodic `GET /health` probes await return.
     */
    STANDBY_PAUSED,
    /**
     * Gateway explicitly revoked this companion (`reason == "revoked"`). Pairing credentials
     * and cached relay credentials are deleted and system proxy is cleared (`:0`).
     */
    REVOKED,
}

/** Typed events parsed from `GET /api/v1/companion/events`. */
sealed class CompanionGatewaySseEvent {
    data class Status(
        val online: Boolean,
        val relayAvailable: Boolean,
        val generation: Long,
    ) : CompanionGatewaySseEvent()

    data class GatewayGoingOffline(
        val reason: GatewayOfflineReason,
        val expectReturn: Boolean,
        val graceMs: Long,
    ) : CompanionGatewaySseEvent()

    data class Unknown(
        val eventType: String,
        val rawData: String,
    ) : CompanionGatewaySseEvent()
}

/** Parsed response from signed `GET /health`. */
data class GatewayHealthStatus(
    val online: Boolean,
    val relayAvailable: Boolean? = null,
    val generation: Long? = null,
)

/**
 * Pure-Kotlin, zero-Android-dependency Server-Sent Events (SSE) parser for Kirika Core's
 * `/api/v1/companion/events` stream.
 *
 * Cleanly ignores `: keepalive` comments (sent every 10s), handles LF/CRLF line endings,
 * supports multi-line `data:` payloads, and decodes `status` and `gateway_going_offline`.
 */
class CompanionSseParser {
    private var currentEventType: String? = null
    private val dataLines = mutableListOf<String>()

    /**
     * Feeds a single line (without trailing `\r` or `\n`; stray `\r` is stripped safely).
     * Returns a parsed [CompanionGatewaySseEvent] when an empty delimiter line finishes a frame,
     * or `null` for comments / intermediate lines / malformed frames.
     */
    fun feedLine(rawLine: String): CompanionGatewaySseEvent? {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) {
            return flushEvent()
        }
        // SSE comment line (e.g. ": keepalive") — ignore cleanly.
        if (line.startsWith(":")) {
            return null
        }

        val colonIdx = line.indexOf(':')
        val field: String
        val value: String
        if (colonIdx == -1) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIdx)
            val afterColon = line.substring(colonIdx + 1)
            // Per WHATWG SSE spec, strip at most one leading single space.
            value = if (afterColon.startsWith(" ")) afterColon.substring(1) else afterColon
        }

        when (field) {
            "event" -> currentEventType = value
            "data" -> dataLines.add(value)
            "id", "retry" -> Unit
            else -> Unit
        }
        return null
    }

    /** Convenience helper for parsing an entire SSE text payload (useful for tests). */
    fun parseAll(streamText: String): List<CompanionGatewaySseEvent> {
        val events = mutableListOf<CompanionGatewaySseEvent>()
        val normalized = streamText.replace("\r\n", "\n").replace('\r', '\n')
        for (line in normalized.split('\n')) {
            feedLine(line)?.let { events.add(it) }
        }
        return events
    }

    fun reset() {
        currentEventType = null
        dataLines.clear()
    }

    private fun flushEvent(): CompanionGatewaySseEvent? {
        val eventName = currentEventType?.trim().orEmpty()
        if (dataLines.isEmpty()) {
            currentEventType = null
            return null
        }
        val payload = dataLines.joinToString("\n")
        currentEventType = null
        dataLines.clear()

        val effectiveEvent = eventName.ifEmpty { "message" }
        return parseTypedEvent(effectiveEvent, payload)
    }

    companion object {
        private val lenientJson = Json { ignoreUnknownKeys = true }

        fun parseTypedEvent(eventType: String, rawData: String): CompanionGatewaySseEvent? {
            val trimmedData = rawData.trim()
            return when (eventType) {
                "status" -> parseStatusPayload(trimmedData)
                "gateway_going_offline" -> parseGoingOfflinePayload(trimmedData)
                else -> CompanionGatewaySseEvent.Unknown(eventType = eventType, rawData = rawData)
            }
        }

        private fun parseStatusPayload(rawData: String): CompanionGatewaySseEvent.Status? {
            val obj = parseJsonObject(rawData) ?: return null
            val online = obj["online"]?.jsonPrimitive?.booleanOrNull ?: return null
            val relayAvailable = obj["relay_available"]?.jsonPrimitive?.booleanOrNull
                ?: obj["relayAvailable"]?.jsonPrimitive?.booleanOrNull
                ?: false
            val generation = obj["generation"]?.jsonPrimitive?.longOrNull ?: 0L
            return CompanionGatewaySseEvent.Status(
                online = online,
                relayAvailable = relayAvailable,
                generation = generation,
            )
        }

        private fun parseGoingOfflinePayload(rawData: String): CompanionGatewaySseEvent.GatewayGoingOffline? {
            val obj = parseJsonObject(rawData) ?: return null
            val reasonRaw = obj["reason"]?.jsonPrimitive?.contentOrNull
            val reason = GatewayOfflineReason.fromWireValue(reasonRaw)
            val expectReturn = obj["expect_return"]?.jsonPrimitive?.booleanOrNull
                ?: obj["expectReturn"]?.jsonPrimitive?.booleanOrNull
                ?: (reason == GatewayOfflineReason.RESTARTING)
            val graceMs = (obj["grace_ms"]?.jsonPrimitive?.longOrNull
                ?: obj["graceMs"]?.jsonPrimitive?.longOrNull
                ?: 0L).coerceAtLeast(0L)
            return CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = reason,
                expectReturn = expectReturn,
                graceMs = graceMs,
            )
        }

        private fun parseJsonObject(raw: String): JsonObject? =
            runCatching { lenientJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    }
}

/** Pure parser for `GET /health` HTTP 200 response bodies. */
object GatewayHealthParser {
    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun parseHttp200Body(body: String): GatewayHealthStatus {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            return GatewayHealthStatus(online = true)
        }
        val obj = runCatching { lenientJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return GatewayHealthStatus(online = true)

        val explicitOnline = obj["online"]?.jsonPrimitive?.booleanOrNull
        val statusText = obj["status"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val online = explicitOnline ?: when (statusText) {
            "offline", "paused", "stopping", "disabled", "down", "revoked" -> false
            else -> true
        }
        val relayAvailable = obj["relay_available"]?.jsonPrimitive?.booleanOrNull
            ?: obj["relayAvailable"]?.jsonPrimitive?.booleanOrNull
        val generation = obj["generation"]?.jsonPrimitive?.longOrNull
        return GatewayHealthStatus(
            online = online,
            relayAvailable = relayAvailable,
            generation = generation,
        )
    }
}

/** Deterministic side effects emitted by [GatewayLifecycleStateMachine]. */
sealed class GatewayLifecycleAction {
    /** Immediately write `:0` to `Settings.Global.HTTP_PROXY` so Android returns to direct LAN. */
    data object ClearSystemProxy : GatewayLifecycleAction()

    /** Delete cached relay bearer token & clear stale relay session state so stale creds are never reused. */
    data object ClearCachedRelayState : GatewayLifecycleAction()

    /** Wipe stored pairing identity & private key from hardware-backed Android Keystore vault. */
    data object DeletePairingCredentials : GatewayLifecycleAction()

    /** Display localized unpaired / revoked notification banner in UI. */
    data object ShowRevokedNotice : GatewayLifecycleAction()

    /** Enter Standby / Gateway Paused state and start periodic `GET /health` polling (keeping pairing). */
    data class EnterStandbyAndProbeHealth(
        val reason: GatewayOfflineReason,
        val expectReturn: Boolean,
        val graceMs: Long,
    ) : GatewayLifecycleAction()

    /**
     * Gateway is confirmed online after Standby: call `SelfRegisterCompanionDevice` to refresh
     * proxy/relay config, re-apply `Settings.Global.HTTP_PROXY` if [shouldReapplyProxy] is `true`,
     * and re-subscribe to `GET /api/v1/companion/events`.
     */
    data class RefreshRegistrationAndResume(
        val shouldReapplyProxy: Boolean,
    ) : GatewayLifecycleAction()
}

/**
 * Pure, deterministic bidirectional Gateway lifecycle state machine.
 *
 * Guarantees:
 * - `reason == "revoked"` immediately wipes pairing credentials, clears `HTTP_PROXY` (`:0`),
 *   clears cached relay credentials, and surfaces the revoked notice (no auto-resume).
 * - All other offline reasons (`restarting`, `gateway_disabled`, `enhanced_mode_disabled`,
 *   `shutting_down`) KEEP pairing credentials intact, immediately clear `HTTP_PROXY` (`:0`),
 *   clear stale relay state, enter [GatewayLifecycleState.STANDBY_PAUSED], and probe `GET /health`.
 * - Once `GET /health` confirms `online`, emits [GatewayLifecycleAction.RefreshRegistrationAndResume]
 *   with `shouldReapplyProxy = userWantsProxyEnabled && isOnHomeWifi`.
 */
class GatewayLifecycleStateMachine {
    var state: GatewayLifecycleState = GatewayLifecycleState.IDLE
        private set
    var lastOfflineReason: GatewayOfflineReason? = null
        private set
    var lastExpectReturn: Boolean = false
        private set
    var lastGraceMs: Long = 0L
        private set
    var lastGeneration: Long? = null
        private set
    var relayAvailable: Boolean = true
        private set

    fun reset() {
        state = GatewayLifecycleState.IDLE
        lastOfflineReason = null
        lastExpectReturn = false
        lastGraceMs = 0L
        lastGeneration = null
        relayAvailable = true
    }

    fun onSseConnected() {
        if (state == GatewayLifecycleState.IDLE) {
            state = GatewayLifecycleState.CONNECTED
        }
    }

    fun onSseEvent(
        event: CompanionGatewaySseEvent,
        userWantsProxyEnabled: Boolean,
        isOnHomeWifi: Boolean,
    ): List<GatewayLifecycleAction> = when (event) {
        is CompanionGatewaySseEvent.Status -> handleStatusEvent(
            event = event,
            userWantsProxyEnabled = userWantsProxyEnabled,
            isOnHomeWifi = isOnHomeWifi,
        )
        is CompanionGatewaySseEvent.GatewayGoingOffline -> handleGoingOfflineEvent(event)
        is CompanionGatewaySseEvent.Unknown -> emptyList()
    }

    fun onHealthProbeResult(
        health: GatewayHealthStatus,
        userWantsProxyEnabled: Boolean,
        isOnHomeWifi: Boolean,
    ): List<GatewayLifecycleAction> {
        if (state == GatewayLifecycleState.REVOKED) {
            return emptyList()
        }
        if (!health.online) {
            return emptyList()
        }

        val actions = mutableListOf<GatewayLifecycleAction>()
        health.generation?.let { lastGeneration = it }
        if (health.relayAvailable != null) {
            relayAvailable = health.relayAvailable
            if (!health.relayAvailable) {
                actions.add(GatewayLifecycleAction.ClearCachedRelayState)
            }
        }

        if (state == GatewayLifecycleState.STANDBY_PAUSED) {
            state = GatewayLifecycleState.CONNECTED
            lastOfflineReason = null
            lastExpectReturn = false
            lastGraceMs = 0L
            actions.add(
                GatewayLifecycleAction.RefreshRegistrationAndResume(
                    shouldReapplyProxy = userWantsProxyEnabled && isOnHomeWifi,
                ),
            )
        }
        return actions
    }

    /**
     * Marks recovery as pending again if `SelfRegisterCompanionDevice` fails during auto-resume
     * so stale proxy/relay credentials are never applied and `/health` polling continues cleanly.
     */
    fun onResumeRefreshFailed(): List<GatewayLifecycleAction> {
        if (state == GatewayLifecycleState.REVOKED) return emptyList()
        val reason = lastOfflineReason ?: GatewayOfflineReason.RESTARTING
        state = GatewayLifecycleState.STANDBY_PAUSED
        lastOfflineReason = reason
        relayAvailable = false
        return listOf(
            GatewayLifecycleAction.ClearSystemProxy,
            GatewayLifecycleAction.ClearCachedRelayState,
            GatewayLifecycleAction.EnterStandbyAndProbeHealth(
                reason = reason,
                expectReturn = true,
                graceMs = 0L,
            ),
        )
    }

    private fun handleStatusEvent(
        event: CompanionGatewaySseEvent.Status,
        userWantsProxyEnabled: Boolean,
        isOnHomeWifi: Boolean,
    ): List<GatewayLifecycleAction> {
        if (state == GatewayLifecycleState.REVOKED) return emptyList()
        lastGeneration = event.generation
        relayAvailable = event.relayAvailable

        if (!event.online) {
            val reason = lastOfflineReason ?: GatewayOfflineReason.GATEWAY_DISABLED
            state = GatewayLifecycleState.STANDBY_PAUSED
            lastOfflineReason = reason
            lastExpectReturn = true
            lastGraceMs = 0L
            return listOf(
                GatewayLifecycleAction.ClearSystemProxy,
                GatewayLifecycleAction.ClearCachedRelayState,
                GatewayLifecycleAction.EnterStandbyAndProbeHealth(
                    reason = reason,
                    expectReturn = true,
                    graceMs = 0L,
                ),
            )
        }

        val actions = mutableListOf<GatewayLifecycleAction>()
        if (!event.relayAvailable) {
            actions.add(GatewayLifecycleAction.ClearCachedRelayState)
        }
        val wasPaused = (state == GatewayLifecycleState.STANDBY_PAUSED)
        state = GatewayLifecycleState.CONNECTED
        lastOfflineReason = null
        lastExpectReturn = false
        lastGraceMs = 0L
        if (wasPaused) {
            actions.add(
                GatewayLifecycleAction.RefreshRegistrationAndResume(
                    shouldReapplyProxy = userWantsProxyEnabled && isOnHomeWifi,
                ),
            )
        }
        return actions
    }

    private fun handleGoingOfflineEvent(
        event: CompanionGatewaySseEvent.GatewayGoingOffline,
    ): List<GatewayLifecycleAction> {
        lastOfflineReason = event.reason
        lastExpectReturn = event.expectReturn
        lastGraceMs = event.graceMs
        relayAvailable = false

        if (event.reason.wipesPairingCredentials) {
            state = GatewayLifecycleState.REVOKED
            return listOf(
                GatewayLifecycleAction.ClearSystemProxy,
                GatewayLifecycleAction.ClearCachedRelayState,
                GatewayLifecycleAction.DeletePairingCredentials,
                GatewayLifecycleAction.ShowRevokedNotice,
            )
        }

        state = GatewayLifecycleState.STANDBY_PAUSED
        return listOf(
            GatewayLifecycleAction.ClearSystemProxy,
            GatewayLifecycleAction.ClearCachedRelayState,
            GatewayLifecycleAction.EnterStandbyAndProbeHealth(
                reason = event.reason,
                expectReturn = event.expectReturn,
                graceMs = event.graceMs,
            ),
        )
    }
}
