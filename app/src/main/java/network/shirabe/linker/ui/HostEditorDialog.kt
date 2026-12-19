package network.shirabe.linker.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.service.GatewayUiState

/**
 * Modal Mac Gateway host editor.
 * UI invariant: closes ONLY via explicit Save / Cancel or Back press (`dismissOnClickOutside = false`).
 */
@Composable
fun HostEditorDialog(
    state: GatewayUiState,
    existing: GatewayHostProfile?,
    onSave: (GatewayHostProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = state.palette
    val initial = remember(existing) {
        existing ?: GatewayHostProfile(displayName = "Mac Gateway")
    }
    var displayName by remember(existing) { mutableStateOf(initial.displayName) }
    var hostAddress by remember(existing) { mutableStateOf(initial.hostAddress) }
    var webPortText by remember(existing) { mutableStateOf(initial.webUiPort.toString()) }
    var proxyPortText by remember(existing) { mutableStateOf(initial.httpProxyPort.toString()) }
    var newSsid by remember { mutableStateOf("") }
    val ssids = remember(existing) {
        mutableStateListOf<String>().apply { addAll(initial.normalizedSsids) }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = p.accent.toColor(),
        unfocusedBorderColor = p.border.toColor(),
        focusedContainerColor = p.elevatedBg.toColor(),
        unfocusedContainerColor = p.elevatedBg.toColor(),
        focusedLabelColor = p.accent.toColor(),
        unfocusedLabelColor = p.textSecondary.toColor(),
    )

    Dialog(
        onDismissRequest = onDismiss,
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
            Text(
                text = if (existing == null) state.t(L10nKey.ADD_HOST) else state.t(L10nKey.EDIT_HOST),
                color = p.textPrimary.toColor(),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text(state.t(L10nKey.HOST_NAME_LABEL)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(color = p.textPrimary.toColor(), fontSize = 14.sp),
                colors = fieldColors,
                shape = RoundedCornerShape(10.dp),
            )

            OutlinedTextField(
                value = hostAddress,
                onValueChange = { hostAddress = it },
                label = { Text(state.t(L10nKey.HOST_ADDRESS_LABEL)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(
                    color = p.textPrimary.toColor(),
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                colors = fieldColors,
                shape = RoundedCornerShape(10.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = webPortText,
                    onValueChange = { webPortText = it.filter(Char::isDigit).take(5) },
                    label = { Text(state.t(L10nKey.WEBUI_PORT_LABEL), fontSize = 11.5.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(
                        color = p.textPrimary.toColor(),
                        fontFamily = FontFamily.Monospace,
                    ),
                    colors = fieldColors,
                    shape = RoundedCornerShape(10.dp),
                )
                OutlinedTextField(
                    value = proxyPortText,
                    onValueChange = { proxyPortText = it.filter(Char::isDigit).take(5) },
                    label = { Text(state.t(L10nKey.HTTP_PROXY_PORT_LABEL), fontSize = 11.5.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(
                        color = p.textPrimary.toColor(),
                        fontFamily = FontFamily.Monospace,
                    ),
                    colors = fieldColors,
                    shape = RoundedCornerShape(10.dp),
                )
            }

            ShirabeCard(palette = p) {
                Text(
                    text = state.t(L10nKey.TARGET_SSIDS_LABEL),
                    color = p.textPrimary.toColor(),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = state.t(L10nKey.TARGET_SSIDS_EMPTY_HINT),
                    color = p.textSecondary.toColor(),
                    fontSize = 12.sp,
                )

                for (ssid in ssids.toList()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(p.elevatedBg.toColor())
                            .padding(horizontal = 10.dp, vertical = 6.dp),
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
                            text = ssid,
                            color = p.textPrimary.toColor(),
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { ssids.remove(ssid) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.RemoveCircleOutline,
                                contentDescription = state.t(L10nKey.DELETE_HOST),
                                tint = p.statusDanger.toColor(),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = newSsid,
                        onValueChange = { newSsid = it },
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
                            val clean = newSsid.trim()
                            if (clean.isNotEmpty() && !ssids.contains(clean)) {
                                ssids.add(clean)
                                newSsid = ""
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

                val currentSsid = state.currentSsid
                if (!currentSsid.isNullOrBlank() && !ssids.contains(currentSsid)) {
                    ShirabeSubtleButton(
                        text = "${state.t(L10nKey.ADD_CURRENT_SSID)}: $currentSsid",
                        palette = p,
                        icon = Icons.Rounded.Wifi,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { ssids.add(currentSsid) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShirabeSubtleButton(
                    text = state.t(L10nKey.CANCEL),
                    palette = p,
                    modifier = Modifier.weight(1f),
                    onClick = onDismiss,
                )
                ShirabePrimaryButton(
                    text = state.t(L10nKey.SAVE),
                    palette = p,
                    enabled = hostAddress.trim().isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val updated = initial.copy(
                            displayName = displayName.trim().ifEmpty { hostAddress.trim() },
                            hostAddress = hostAddress.trim(),
                            webUiPort = webPortText.toIntOrNull()?.coerceIn(1, 65535) ?: initial.webUiPort,
                            httpProxyPort = proxyPortText.toIntOrNull()?.coerceIn(1, 65535) ?: initial.httpProxyPort,
                            targetSsids = ssids.toList(),
                        )
                        onSave(updated)
                        onDismiss()
                    },
                )
            }
        }
    }
}
