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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.service.GatewayUiState

/**
 * Guided Gateway CA `.crt` download & Android 11+ installation modal.
 * UI invariant: closes ONLY via explicit Close button or Back press (`dismissOnClickOutside = false`).
 */
@Composable
fun CaInstallGuideDialog(
    state: GatewayUiState,
    isDownloading: Boolean,
    downloadError: String?,
    onDownloadAndInstall: () -> Unit,
    onOpenSecuritySettings: () -> Unit,
    onCopyError: (String) -> Unit,
    onDismissError: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = state.palette
    val caUrl = state.activeHost?.gatewayCaDownloadUrl.orEmpty()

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = state.t(L10nKey.CA_GUIDE_TITLE),
                    color = p.textPrimary.toColor(),
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = state.t(L10nKey.CLOSE),
                        tint = p.textSecondary.toColor(),
                    )
                }
            }

            if (caUrl.isNotEmpty()) {
                Text(
                    text = caUrl,
                    color = p.textSecondary.toColor(),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            if (downloadError != null) {
                ShirabeErrorBanner(
                    message = downloadError,
                    copyLabel = state.t(L10nKey.COPY_RAW_ERROR),
                    palette = p,
                    onCopy = { onCopyError(downloadError) },
                    onDismiss = onDismissError,
                )
            }

            if (isDownloading) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        color = p.accent.toColor(),
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                ShirabePrimaryButton(
                    text = state.t(L10nKey.CA_GUIDE_DOWNLOAD_AND_INSTALL),
                    palette = p,
                    icon = Icons.Rounded.Download,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDownloadAndInstall,
                )
            }

            ShirabeCard(palette = p) {
                Text(
                    text = state.t(L10nKey.CA_GUIDE_ANDROID11_NOTE),
                    color = p.textSecondary.toColor(),
                    fontSize = 12.5.sp,
                )
                Text(
                    text = state.t(L10nKey.CA_GUIDE_STEP_1),
                    color = p.textPrimary.toColor(),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = state.t(L10nKey.CA_GUIDE_STEP_2),
                    color = p.textPrimary.toColor(),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = state.t(L10nKey.CA_GUIDE_STEP_3),
                    color = p.textPrimary.toColor(),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                ShirabeSubtleButton(
                    text = state.t(L10nKey.CA_GUIDE_OPEN_SECURITY_SETTINGS),
                    palette = p,
                    icon = Icons.Rounded.Security,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenSecuritySettings,
                )
            }

            ShirabeSubtleButton(
                text = state.t(L10nKey.CLOSE),
                palette = p,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismiss,
            )
        }
    }
}
