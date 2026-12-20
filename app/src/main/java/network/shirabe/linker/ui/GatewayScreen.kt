package network.shirabe.linker.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PhonelinkSetup
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import network.shirabe.linker.core.DEFAULT_KIRIKA_TUN_DNS_IPV4
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.GatewayLifecycleState
import network.shirabe.linker.core.GatewayOfflineReason
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.PacScriptGenerator
import network.shirabe.linker.core.PairingErrorClassifier
import network.shirabe.linker.core.ProxySpec
import network.shirabe.linker.core.SelfHealStateMachine
import network.shirabe.linker.proxy.ActivePrivilegeBackend
import network.shirabe.linker.service.GatewayUiState

@Composable
fun GatewayScreen(
    state: GatewayUiState,
    onToggleProxy: (Boolean) -> Unit,
    onProbeNow: () -> Unit,
    onSyncDeviceNow: () -> Unit,
    onChangeHomeWifi: (String) -> Unit,
    onOpenQrScanner: () -> Unit,
    onOpenHostEditor: (GatewayHostProfile?) -> Unit,
    onOpenWebUi: (String) -> Unit,
    onOpenCaGuide: () -> Unit,
    onRequestShizuku: () -> Unit,
    onSelfGrantViaShizuku: () -> Unit,
    onRecheckPrivileges: () -> Unit,
    onEmergencyClearProxy: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismissError: () -> Unit,
) {
    val p = state.palette
    val host = state.activeHost

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(p.windowBg.toColor()),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (state.lastError != null) {
            item(key = "error") {
                val errorKind = PairingErrorClassifier.classify(rawMessage = state.lastError)
                ShirabeErrorBanner(
                    summary = errorKind.localizedExplanationKey?.let(state::t),
                    message = state.lastError,
                    copyLabel = state.t(L10nKey.COPY_RAW_ERROR),
                    palette = p,
                    onCopy = { onCopyText(state.lastError) },
                    onDismiss = onDismissError,
                )
            }
        }

        if (host != null) {
            item(key = "hero") {
                HeroStatusCard(
                    state = state,
                    host = host,
                    onToggleProxy = onToggleProxy,
                    onChangeHomeWifi = { onChangeHomeWifi(host.id) },
                    onOpenWebUi = onOpenWebUi,
                    onOpenCaGuide = onOpenCaGuide,
                )
            }
            item(key = "permission") {
                PermissionSetupCard(
                    state = state,
                    onRequestShizuku = onRequestShizuku,
                    onSelfGrantViaShizuku = onSelfGrantViaShizuku,
                    onRecheckPrivileges = onRecheckPrivileges,
                    onCopyText = onCopyText,
                )
            }
            item(key = "emergency") {
                EmergencyResetCard(
                    state = state,
                    onEmergencyClearProxy = onEmergencyClearProxy,
                )
            }
            item(key = "device_sync") {
                DeviceRegistrationCard(
                    state = state,
                    host = host,
                    onSyncDeviceNow = onSyncDeviceNow,
                    onOpenQrScanner = onOpenQrScanner,
                )
            }
            item(key = "heartbeat") {
                HeartbeatCard(
                    state = state,
                    host = host,
                    onProbeNow = onProbeNow,
                )
            }
            item(key = "quick_copy") {
                QuickCopyCard(
                    state = state,
                    host = host,
                    onCopyText = onCopyText,
                )
            }
        } else {
            item(key = "empty") {
                EmptyStateCard(
                    state = state,
                    onOpenQrScanner = onOpenQrScanner,
                    onAddHost = { onOpenHostEditor(null) },
                )
            }
            item(key = "permission_empty") {
                PermissionSetupCard(
                    state = state,
                    onRequestShizuku = onRequestShizuku,
                    onSelfGrantViaShizuku = onSelfGrantViaShizuku,
                    onRecheckPrivileges = onRecheckPrivileges,
                    onCopyText = onCopyText,
                )
            }
            item(key = "emergency_empty") {
                EmergencyResetCard(
                    state = state,
                    onEmergencyClearProxy = onEmergencyClearProxy,
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun HeroStatusCard(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onToggleProxy: (Boolean) -> Unit,
    onChangeHomeWifi: () -> Unit,
    onOpenWebUi: (String) -> Unit,
    onOpenCaGuide: () -> Unit,
) {
    val p = state.palette
    val (statusTitle, statusColor) = when {
        state.userWantsProxyEnabled && state.gatewayLifecycleState == GatewayLifecycleState.LEFT_REGISTERED_LAN ->
            state.t(L10nKey.STATUS_LEFT_REGISTERED_LAN) to p.statusWarn.toColor()
        state.gatewayLifecycleState.paused ->
            state.t(L10nKey.STATUS_GATEWAY_PAUSED) to p.statusWarn.toColor()
        state.selfHealPhase == SelfHealStateMachine.Phase.AUTO_PAUSED ->
            state.t(L10nKey.STATUS_AUTO_PAUSED) to p.statusWarn.toColor()
        state.userWantsProxyEnabled && state.privilegeStatus.isGlobalProxyActive ->
            state.t(L10nKey.STATUS_ACTIVE) to p.statusOk.toColor()
        state.userWantsProxyEnabled ->
            state.t(L10nKey.STATUS_STANDBY) to p.info.toColor()
        else ->
            state.t(L10nKey.STATUS_DISABLED) to p.textTertiary.toColor()
    }

    ShirabeCard(palette = p) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(p.elevatedBg.toColor())
                    .border(1.dp, p.border.toColor(), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                ShirabeLinkerPulseMark(palette = p, size = 30.dp)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Text(
                        text = statusTitle,
                        color = p.textPrimary.toColor(),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "${host.displayName} · ${host.sanitizedHost}:${host.httpProxyPort}",
                    color = p.textSecondary.toColor(),
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        ShirabePill(
            text = state.t(L10nKey.NON_VPN_BADGE),
            fg = p.accent.toColor(),
            bg = p.accentSoft.toColor(),
            icon = Icons.Rounded.VerifiedUser,
        )

        HorizontalDivider(color = p.divider.toColor(), thickness = 1.dp)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = state.t(L10nKey.TOGGLE_PROXY_TITLE),
                    color = p.textPrimary.toColor(),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = state.t(L10nKey.TOGGLE_PROXY_SUBTITLE),
                    color = p.textSecondary.toColor(),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            if (state.isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    color = p.accent.toColor(),
                    strokeWidth = 2.5.dp,
                )
            } else {
                Switch(
                    checked = state.userWantsProxyEnabled,
                    onCheckedChange = onToggleProxy,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = p.accentFg.toColor(),
                        checkedTrackColor = p.accent.toColor(),
                        uncheckedThumbColor = p.textSecondary.toColor(),
                        uncheckedTrackColor = p.trackBg.toColor(),
                        uncheckedBorderColor = p.border.toColor(),
                    ),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (state.isOnWifi) Icons.Rounded.Wifi else Icons.Rounded.WifiOff,
                contentDescription = null,
                tint = p.textSecondary.toColor(),
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = state.t(L10nKey.CURRENT_WIFI),
                color = p.textSecondary.toColor(),
                fontSize = 12.5.sp,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (!state.isOnWifi) {
                Text(
                    text = state.t(L10nKey.WIFI_DISCONNECTED),
                    color = p.textTertiary.toColor(),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                val ssidLabel = state.currentSsid ?: state.t(L10nKey.WIFI_SSID_UNAVAILABLE)
                Text(
                    text = ssidLabel,
                    color = p.textPrimary.toColor(),
                    fontSize = 12.sp,
                    fontFamily = if (state.currentSsid != null) FontFamily.Monospace else FontFamily.Default,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val pillText = when {
                    host.normalizedSsids.isEmpty() -> state.t(L10nKey.WIFI_ANY_MATCHED)
                    state.isOnTargetNetwork -> state.t(L10nKey.WIFI_MATCHED)
                    else -> state.t(L10nKey.WIFI_NOT_MATCHED)
                }
                val matched = state.isOnTargetNetwork
                ShirabePill(
                    text = pillText,
                    fg = if (matched) p.statusOk.toColor() else p.textSecondary.toColor(),
                    bg = if (matched) p.statusOk.toColor().copy(alpha = 0.16f) else p.pillBg.toColor(),
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.accentSoft.toColor())
                    .clickable(onClick = onChangeHomeWifi)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = state.t(L10nKey.CHANGE_WIFI_BUTTON),
                    color = p.accent.toColor(),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val webUiUrl = host.webUiBaseUrl
            if (webUiUrl != null) {
                ShirabePrimaryButton(
                    text = state.t(L10nKey.OPEN_WEBUI),
                    palette = p,
                    icon = Icons.Rounded.Language,
                    modifier = Modifier.weight(1f),
                    onClick = { onOpenWebUi(webUiUrl) },
                )
            }
            if (host.gatewayCaDownloadUrl != null) {
                ShirabeSubtleButton(
                    text = state.t(L10nKey.INSTALL_GATEWAY_CA),
                    palette = p,
                    icon = Icons.Rounded.Security,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenCaGuide,
                )
            }
        }
    }
}

@Composable
private fun PermissionSetupCard(
    state: GatewayUiState,
    onRequestShizuku: () -> Unit,
    onSelfGrantViaShizuku: () -> Unit,
    onRecheckPrivileges: () -> Unit,
    onCopyText: (String) -> Unit,
) {
    val p = state.palette
    val priv = state.privilegeStatus

    val (badgeText, badgeFg, badgeBg) = when (priv.activeBackend) {
        ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS -> Triple(
            state.t(L10nKey.PERMISSION_READY_DIRECT),
            p.statusOk.toColor(),
            p.statusOk.toColor().copy(alpha = 0.15f),
        )
        ActivePrivilegeBackend.SHIZUKU -> Triple(
            state.t(L10nKey.PERMISSION_READY_SHIZUKU),
            p.statusOk.toColor(),
            p.statusOk.toColor().copy(alpha = 0.15f),
        )
        ActivePrivilegeBackend.NONE -> Triple(
            state.t(L10nKey.PERMISSION_MISSING),
            p.statusWarn.toColor(),
            p.statusWarn.toColor().copy(alpha = 0.16f),
        )
    }

    ShirabeCard(palette = p) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = state.t(L10nKey.PERMISSION_CARD_TITLE),
                color = p.textPrimary.toColor(),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            ShirabePill(text = badgeText, fg = badgeFg, bg = badgeBg)
        }

        if (!priv.isReady || !priv.hasWriteSecureSettings) {
            if (!priv.isReady) {
                Text(
                    text = state.t(L10nKey.PERMISSION_GUIDANCE_BODY),
                    color = p.textSecondary.toColor(),
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (priv.shizukuBinderAlive && priv.shizukuPermissionGranted && !priv.hasWriteSecureSettings) {
                    ShirabePrimaryButton(
                        text = state.t(L10nKey.SHIZUKU_SELF_GRANT_BUTTON),
                        palette = p,
                        icon = Icons.Rounded.CheckCircle,
                        modifier = Modifier.weight(1f),
                        onClick = onSelfGrantViaShizuku,
                    )
                } else if (!priv.isReady) {
                    ShirabePrimaryButton(
                        text = if (priv.shizukuBinderAlive) {
                            state.t(L10nKey.SHIZUKU_REQUEST_BUTTON)
                        } else {
                            state.t(L10nKey.SHIZUKU_NOT_RUNNING)
                        },
                        palette = p,
                        enabled = priv.shizukuBinderAlive,
                        modifier = Modifier.weight(1f),
                        onClick = onRequestShizuku,
                    )
                }

                ShirabeSubtleButton(
                    text = state.t(L10nKey.RECHECK_STATUS),
                    palette = p,
                    icon = Icons.Rounded.Refresh,
                    onClick = onRecheckPrivileges,
                )
            }

            if (!priv.hasWriteSecureSettings) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(p.elevatedBg.toColor())
                        .border(1.dp, p.border.toColor(), RoundedCornerShape(9.dp))
                        .padding(10.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = ProxySpec.ADB_GRANT_COMMAND,
                            color = p.textPrimary.toColor(),
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                ShirabeSubtleButton(
                    text = state.t(L10nKey.COPY_ADB_COMMAND),
                    palette = p,
                    icon = Icons.Rounded.ContentCopy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onCopyText(ProxySpec.ADB_GRANT_COMMAND) },
                )
            }
        }
    }
}

@Composable
private fun EmergencyResetCard(
    state: GatewayUiState,
    onEmergencyClearProxy: () -> Unit,
) {
    val p = state.palette
    val rawProxy = state.privilegeStatus.currentGlobalHttpProxy
    val displayProxy = if (ProxySpec.isProxyActiveValue(rawProxy)) {
        rawProxy.orEmpty()
    } else {
        state.t(L10nKey.GLOBAL_PROXY_CLEARED_VALUE)
    }

    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.EMERGENCY_RESET_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = state.t(L10nKey.CURRENT_GLOBAL_PROXY_LABEL),
                color = p.textSecondary.toColor(),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            ShirabePill(
                text = displayProxy,
                fg = if (ProxySpec.isProxyActiveValue(rawProxy)) p.accent.toColor() else p.statusOk.toColor(),
                bg = if (ProxySpec.isProxyActiveValue(rawProxy)) p.accentSoft.toColor() else p.statusOk.toColor().copy(alpha = 0.15f),
            )
        }
        ShirabeDangerButton(
            text = state.t(L10nKey.EMERGENCY_RESET_BUTTON),
            palette = p,
            icon = Icons.Rounded.RestartAlt,
            modifier = Modifier.fillMaxWidth(),
            onClick = onEmergencyClearProxy,
        )
    }
}

@Composable
private fun DeviceRegistrationCard(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onSyncDeviceNow: () -> Unit,
    onOpenQrScanner: () -> Unit,
) {
    val p = state.palette
    ShirabeCard(palette = p) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = state.t(L10nKey.DEVICE_SYNC_TITLE),
                color = p.textPrimary.toColor(),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            val reg = host.lastRegistration
            if (reg != null && reg.registeredInDevices) {
                ShirabePill(
                    text = state.t(L10nKey.DEVICE_SYNC_CORE_OK),
                    fg = p.statusOk.toColor(),
                    bg = p.statusOk.toColor().copy(alpha = 0.15f),
                )
            }
        }

        if (host.pairedIdentity != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhonelinkSetup,
                    contentDescription = null,
                    tint = p.statusOk.toColor(),
                    modifier = Modifier.size(20.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = state.t(L10nKey.DEVICE_SYNC_PAIRED),
                        color = p.textPrimary.toColor(),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    val reg = host.lastRegistration
                    if (reg != null) {
                        val macPart = reg.observedPeerMac.ifEmpty { state.t(L10nKey.DEVICE_SYNC_ARP_PENDING) }
                        SelectionContainer {
                            Text(
                                text = "${reg.observedPeerIp} · $macPart",
                                color = p.textSecondary.toColor(),
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
                if (state.isSyncingDevice) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = p.accent.toColor(),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(p.accentSoft.toColor())
                            .clickable(onClick = onSyncDeviceNow)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = state.t(L10nKey.DEVICE_SYNC_NOW),
                            color = p.accent.toColor(),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = state.t(L10nKey.DEVICE_SYNC_UNPAIRED),
                    color = p.textSecondary.toColor(),
                    fontSize = 12.5.sp,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(p.accent.toColor())
                        .clickable(onClick = onOpenQrScanner)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = state.t(L10nKey.SCAN_QR),
                        color = p.accentFg.toColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun HeartbeatCard(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onProbeNow: () -> Unit,
) {
    val p = state.palette
    val (phaseColor: Color, phaseText: String) = when {
        state.userWantsProxyEnabled && state.gatewayLifecycleState == GatewayLifecycleState.LEFT_REGISTERED_LAN ->
            p.statusWarn.toColor() to state.t(L10nKey.STATUS_LEFT_REGISTERED_LAN)
        state.gatewayLifecycleState.paused -> {
            val pausedKey = when (state.gatewayOfflineReason) {
                GatewayOfflineReason.RESTARTING -> L10nKey.GATEWAY_PAUSED_RESTARTING
                GatewayOfflineReason.ENHANCED_MODE_DISABLED -> L10nKey.GATEWAY_PAUSED_ENHANCED_OFF
                GatewayOfflineReason.SHUTTING_DOWN -> L10nKey.GATEWAY_PAUSED_SHUTTING_DOWN
                else -> L10nKey.GATEWAY_PAUSED_DISABLED
            }
            p.statusWarn.toColor() to state.t(pausedKey)
        }
        state.selfHealPhase == SelfHealStateMachine.Phase.HEALTHY ->
            p.statusOk.toColor() to state.t(L10nKey.HEARTBEAT_HEALTHY)
        state.selfHealPhase == SelfHealStateMachine.Phase.DEGRADED ->
            p.statusWarn.toColor() to state.t(L10nKey.HEARTBEAT_DEGRADED)
        state.selfHealPhase == SelfHealStateMachine.Phase.AUTO_PAUSED ->
            p.statusDanger.toColor() to state.t(L10nKey.HEARTBEAT_AUTO_PAUSED)
        else ->
            p.textTertiary.toColor() to state.t(L10nKey.HEARTBEAT_IDLE)
    }

    ShirabeCard(palette = p) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = state.t(L10nKey.HEARTBEAT_TITLE),
                color = p.textPrimary.toColor(),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (host.autoHealEnabled) {
                ShirabePill(
                    text = state.t(L10nKey.SELF_HEAL_BADGE),
                    fg = p.statusOk.toColor(),
                    bg = p.statusOk.toColor().copy(alpha = 0.14f),
                    icon = Icons.Rounded.Favorite,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(phaseColor),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = phaseText,
                    color = p.textPrimary.toColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                val probe = state.lastProbe
                if (probe != null) {
                    val rtt = probe.latencyMs?.let { "$it ms · " }.orEmpty()
                    Text(
                        text = "$rtt${probe.detail}",
                        color = p.textSecondary.toColor(),
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.accentSoft.toColor())
                    .clickable(onClick = onProbeNow)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = state.t(L10nKey.CHECK_NOW),
                    color = p.accent.toColor(),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun QuickCopyCard(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onCopyText: (String) -> Unit,
) {
    val p = state.palette
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.MANUAL_COPY_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ShirabeSubtleButton(
                text = "${state.t(L10nKey.COPY_ROUTER)} · ${host.sanitizedHost}",
                palette = p,
                modifier = Modifier.weight(1f),
                onClick = { onCopyText(host.sanitizedHost) },
            )
            ShirabeSubtleButton(
                text = state.t(L10nKey.COPY_DNS),
                palette = p,
                modifier = Modifier.weight(1f),
                onClick = { onCopyText(DEFAULT_KIRIKA_TUN_DNS_IPV4) },
            )
        }
        ShirabeSubtleButton(
            text = state.t(L10nKey.COPY_PAC_SCRIPT),
            palette = p,
            icon = Icons.Rounded.ContentCopy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val pac = PacScriptGenerator.generatePacScript(
                    hostAddress = host.sanitizedHost,
                    httpProxyPort = host.httpProxyPort,
                    excludedDomains = host.excludedDomains,
                )
                onCopyText(pac)
            },
        )
    }
}

@Composable
private fun EmptyStateCard(
    state: GatewayUiState,
    onOpenQrScanner: () -> Unit,
    onAddHost: () -> Unit,
) {
    val p = state.palette
    ShirabeCard(palette = p) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ShirabeLinkerPulseMark(palette = p, size = 58.dp)
            Text(
                text = state.t(L10nKey.HOSTS_EMPTY_TITLE),
                color = p.textPrimary.toColor(),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = state.t(L10nKey.HOSTS_EMPTY_BODY),
                color = p.textSecondary.toColor(),
                fontSize = 13.5.sp,
                textAlign = TextAlign.Center,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShirabePrimaryButton(
                    text = state.t(L10nKey.SCAN_QR),
                    palette = p,
                    icon = Icons.Rounded.QrCodeScanner,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenQrScanner,
                )
                ShirabeSubtleButton(
                    text = state.t(L10nKey.ADD_HOST),
                    palette = p,
                    icon = Icons.Rounded.Add,
                    modifier = Modifier.weight(1f),
                    onClick = onAddHost,
                )
            }
        }
    }
}
