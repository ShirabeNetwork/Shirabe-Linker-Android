package network.shirabe.linker.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiFind
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import network.shirabe.linker.core.DiscoveredWifiNetwork
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.WifiDiscoverySource
import network.shirabe.linker.service.GatewayUiState

/**
 * Calm intermediate Home Wi-Fi SSID picker shown right after pairing when the Mac QR did not
 * include `&ssid=`. Supports one-tap selection from:
 * - Path A: Shizuku (`cmd wifi status` + `cmd wifi list-scan-results`, zero Location permission)
 * - Path B: Standard Android `WifiManager` (requests `ACCESS_FINE_LOCATION` on-demand ONLY when
 *   user taps "Scan Wi-Fi")
 * plus manual SSID input fallback and Skip (Any Wi-Fi).
 *
 * UI invariant: closes ONLY via explicit Save / Skip / Close or Back press (`dismissOnClickOutside = false`).
 */
@Composable
fun WifiSsidPickerDialog(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onRefreshWifi: (triggerActiveScan: Boolean) -> Unit,
    onSaveSsids: (List<String>) -> Unit,
    onSkip: () -> Unit,
) {
    val p = state.palette
    val context = LocalContext.current
    val discovery = state.wifiDiscovery

    val selectedSsids = remember(host.id, host.normalizedSsids) {
        mutableStateListOf<String>().apply { addAll(host.normalizedSsids) }
    }
    var userEditedSelection by remember(host.id) { mutableStateOf(false) }
    var manualSsid by remember(host.id) { mutableStateOf("") }

    // Pre-select the currently connected active Wi-Fi once on initial discovery when no SSID is
    // selected yet (never picks an arbitrary non-connected scan result).
    LaunchedEffect(discovery.connectedSsid) {
        val connected = discovery.connectedSsid
        if (!userEditedSelection && selectedSsids.isEmpty() && !connected.isNullOrBlank()) {
            selectedSsids.add(connected)
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            onRefreshWifi(true)
        }
    }

    fun triggerScanOrRequestPermission() {
        if (discovery.source == WifiDiscoverySource.SHIZUKU) {
            onRefreshWifi(true)
            return
        }
        val hasFineLocation = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasFineLocation) {
            onRefreshWifi(true)
        } else {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun toggleSsid(ssid: String) {
        userEditedSelection = true
        if (selectedSsids.contains(ssid)) {
            selectedSsids.remove(ssid)
        } else {
            selectedSsids.add(ssid)
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = p.accent.toColor(),
        unfocusedBorderColor = p.border.toColor(),
        focusedContainerColor = p.elevatedBg.toColor(),
        unfocusedContainerColor = p.elevatedBg.toColor(),
    )

    Dialog(
        onDismissRequest = onSkip,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .clip(RoundedCornerShape(16.dp))
                .background(p.windowBg.toColor())
                .border(1.dp, p.border.toColor(), RoundedCornerShape(16.dp))
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = p.accent.toColor(),
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = state.t(L10nKey.PICK_WIFI_TITLE),
                        color = p.textPrimary.toColor(),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onSkip) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = state.t(L10nKey.CLOSE),
                        tint = p.textSecondary.toColor(),
                    )
                }
            }

            Text(
                text = state.t(L10nKey.PICK_WIFI_SUBTITLE),
                color = p.textSecondary.toColor(),
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
            )

            Text(
                text = "${host.displayName} · ${host.sanitizedHost}",
                color = p.textTertiary.toColor(),
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // Discovered Wi-Fi Networks Card
            ShirabeCard(palette = p) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (discovery.source == WifiDiscoverySource.SHIZUKU) {
                        ShirabePill(
                            text = state.t(L10nKey.PICK_WIFI_SHIZUKU_BADGE),
                            fg = p.statusOk.toColor(),
                            bg = p.statusOk.toColor().copy(alpha = 0.15f),
                            icon = Icons.Rounded.VerifiedUser,
                        )
                    } else {
                        Text(
                            text = state.t(L10nKey.CURRENT_WIFI),
                            color = p.textPrimary.toColor(),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    if (state.isScanningWifi) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = p.accent.toColor(),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.accentSoft.toColor())
                                .clickable(onClick = ::triggerScanOrRequestPermission)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (discovery.needsLocationPermission) {
                                    Icons.Rounded.WifiFind
                                } else {
                                    Icons.Rounded.Refresh
                                },
                                contentDescription = null,
                                tint = p.accent.toColor(),
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = if (discovery.needsLocationPermission) {
                                    state.t(L10nKey.PICK_WIFI_SCAN_BUTTON)
                                } else {
                                    state.t(L10nKey.PICK_WIFI_REFRESH_BUTTON)
                                },
                                color = p.accent.toColor(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                if (state.isScanningWifi && discovery.networks.isEmpty()) {
                    Text(
                        text = state.t(L10nKey.PICK_WIFI_SCANNING),
                        color = p.textSecondary.toColor(),
                        fontSize = 12.5.sp,
                    )
                } else if (discovery.networks.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (network in discovery.networks) {
                            WifiCandidateRow(
                                network = network,
                                selected = selectedSsids.contains(network.ssid),
                                connectedLabel = state.t(L10nKey.PICK_WIFI_CONNECTED_BADGE),
                                palette = p,
                                onClick = { toggleSsid(network.ssid) },
                            )
                        }
                    }
                } else if (discovery.needsLocationPermission) {
                    Text(
                        text = state.t(L10nKey.PICK_WIFI_LOCATION_HINT),
                        color = p.textSecondary.toColor(),
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    )
                    ShirabePrimaryButton(
                        text = state.t(L10nKey.PICK_WIFI_SCAN_BUTTON),
                        palette = p,
                        icon = Icons.Rounded.WifiFind,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = ::triggerScanOrRequestPermission,
                    )
                } else {
                    Text(
                        text = state.t(L10nKey.PICK_WIFI_EMPTY_HINT),
                        color = p.textSecondary.toColor(),
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    )
                }

                // Display any manually added SSIDs that were not in the discovered scan list.
                val discoveredSet = discovery.networks.map { it.ssid }.toSet()
                val customSelected = selectedSsids.filterNot { it in discoveredSet }
                for (custom in customSelected) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.accentSoft.toColor())
                            .border(1.dp, p.accent.toColor().copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Wifi,
                            contentDescription = null,
                            tint = p.accent.toColor(),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = custom,
                            color = p.textPrimary.toColor(),
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconButton(
                            onClick = {
                                userEditedSelection = true
                                selectedSsids.remove(custom)
                            },
                            modifier = Modifier.size(26.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.RemoveCircleOutline,
                                contentDescription = state.t(L10nKey.DELETE_HOST),
                                tint = p.statusDanger.toColor(),
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }
            }

            // Manual SSID Input Fallback
            ShirabeCard(palette = p) {
                Text(
                    text = state.t(L10nKey.PICK_WIFI_MANUAL_LABEL),
                    color = p.textPrimary.toColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = manualSsid,
                        onValueChange = { manualSsid = it },
                        placeholder = {
                            Text(
                                text = state.t(L10nKey.ADD_SSID_PLACEHOLDER),
                                color = p.textTertiary.toColor(),
                                fontSize = 12.sp,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = TextStyle(color = p.textPrimary.toColor(), fontSize = 13.sp),
                        colors = fieldColors,
                        shape = RoundedCornerShape(10.dp),
                    )
                    IconButton(
                        onClick = {
                            val clean = manualSsid.trim()
                            if (clean.isNotEmpty()) {
                                userEditedSelection = true
                                if (!selectedSsids.contains(clean)) {
                                    selectedSsids.add(clean)
                                }
                                manualSsid = ""
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = p.accent.toColor(),
                        )
                    }
                }
            }

            // Footer: Skip / Save
            val canSave = selectedSsids.isNotEmpty() || manualSsid.trim().isNotEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShirabeSubtleButton(
                    text = state.t(L10nKey.PICK_WIFI_SKIP),
                    palette = p,
                    modifier = Modifier.weight(1f),
                    onClick = onSkip,
                )
                ShirabePrimaryButton(
                    text = state.t(L10nKey.SAVE),
                    palette = p,
                    enabled = canSave,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val finalList = LinkedHashSet<String>(selectedSsids)
                        val pendingManual = manualSsid.trim()
                        if (pendingManual.isNotEmpty()) {
                            finalList.add(pendingManual)
                        }
                        onSaveSsids(finalList.toList())
                    },
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}

@Composable
private fun WifiCandidateRow(
    network: DiscoveredWifiNetwork,
    selected: Boolean,
    connectedLabel: String,
    palette: network.shirabe.linker.core.ShirabePalette,
    onClick: () -> Unit,
) {
    val bgColor = if (selected) palette.accentSoft.toColor() else palette.elevatedBg.toColor()
    val borderColor = when {
        selected -> palette.accent.toColor().copy(alpha = 0.7f)
        network.isConnected -> palette.statusOk.toColor().copy(alpha = 0.5f)
        else -> palette.border.toColor()
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Wifi,
            contentDescription = null,
            tint = when {
                selected -> palette.accent.toColor()
                network.isConnected -> palette.statusOk.toColor()
                else -> palette.textSecondary.toColor()
            },
            modifier = Modifier.size(18.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = network.ssid,
                    color = palette.textPrimary.toColor(),
                    fontSize = 13.5.sp,
                    fontWeight = if (network.isConnected || selected) FontWeight.SemiBold else FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (network.isConnected) {
                    ShirabePill(
                        text = connectedLabel,
                        fg = palette.statusOk.toColor(),
                        bg = palette.statusOk.toColor().copy(alpha = 0.16f),
                    )
                }
            }
            if (network.rssiDbm != null) {
                Text(
                    text = "${network.rssiDbm} dBm",
                    color = palette.textTertiary.toColor(),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (selected) palette.accent.toColor() else palette.textTertiary.toColor(),
            modifier = Modifier.size(20.dp),
        )
    }
}
