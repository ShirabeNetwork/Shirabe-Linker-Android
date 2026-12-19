package network.shirabe.linker.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.service.GatewayUiState

@Composable
fun HostsScreen(
    state: GatewayUiState,
    onSelectHost: (String) -> Unit,
    onEditHost: (GatewayHostProfile) -> Unit,
    onDeleteHost: (String) -> Unit,
    onAddHost: () -> Unit,
    onOpenQrScanner: () -> Unit,
) {
    val p = state.palette

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(p.windowBg.toColor()),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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

        if (state.hosts.isEmpty()) {
            item(key = "empty") {
                ShirabeCard(palette = p) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = state.t(L10nKey.HOSTS_EMPTY_TITLE),
                            color = p.textPrimary.toColor(),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.t(L10nKey.HOSTS_EMPTY_BODY),
                            color = p.textSecondary.toColor(),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            items(state.hosts, key = { it.id }) { host ->
                HostCardRow(
                    state = state,
                    host = host,
                    isActive = state.activeHost?.id == host.id,
                    onSelect = { onSelectHost(host.id) },
                    onEdit = { onEditHost(host) },
                    onDelete = { onDeleteHost(host.id) },
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun HostCardRow(
    state: GatewayUiState,
    host: GatewayHostProfile,
    isActive: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = state.palette
    ShirabeCard(palette = p) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = host.displayName,
                    color = p.textPrimary.toColor(),
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (isActive) {
                    ShirabePill(
                        text = state.t(L10nKey.ACTIVE_HOST),
                        fg = p.accent.toColor(),
                        bg = p.accentSoft.toColor(),
                    )
                }
            }
            Text(
                text = "${host.sanitizedHost}:${host.webUiPort} · Proxy :${host.httpProxyPort}",
                color = p.textSecondary.toColor(),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        if (host.normalizedSsids.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (ssid in host.normalizedSsids) {
                    ShirabePill(
                        text = ssid,
                        fg = p.textPrimary.toColor(),
                        bg = p.pillBg.toColor(),
                        icon = Icons.Rounded.Wifi,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!isActive) {
                ShirabePrimaryButton(
                    text = state.t(L10nKey.ACTIVE_HOST),
                    palette = p,
                    modifier = Modifier.weight(1f),
                    onClick = onSelect,
                )
            }
            ShirabeSubtleButton(
                text = state.t(L10nKey.EDIT_HOST),
                palette = p,
                icon = Icons.Rounded.Edit,
                modifier = Modifier.weight(1f),
                onClick = onEdit,
            )
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.elevatedBg.toColor()),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = state.t(L10nKey.DELETE_HOST),
                    tint = p.statusDanger.toColor(),
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}
