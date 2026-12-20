package network.shirabe.linker.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import network.shirabe.linker.core.CompanionQRPayload
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.PairingErrorClassifier
import network.shirabe.linker.core.PairingErrorKind
import network.shirabe.linker.service.GatewayUiState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Modal QR scanner (100% open-source CameraX + ZXing pure Java, ZERO Play Services) +
 * manual pairing URL importer + 6-digit SAS verification card.
 *
 * UI invariant: closes ONLY via explicit Cancel/Close button or Back press (`dismissOnClickOutside = false`).
 */
@Composable
fun QrScannerDialog(
    state: GatewayUiState,
    onSubmitQr: (String) -> String?,
    onStartNativePairing: (String) -> Unit,
    onCancelPairing: () -> Unit,
    onScanNewQr: () -> Unit,
    onDismissPairingError: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = state.palette
    val context = LocalContext.current
    var manualLink by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    var scannerResetKey by remember { mutableIntStateOf(0) }
    var lastClassifiedKind by remember { mutableStateOf<PairingErrorKind>(PairingErrorKind.Generic) }
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    fun resetToFreshScanner() {
        localError = null
        manualLink = ""
        scannerResetKey += 1
        onScanNewQr()
    }

    fun handleDetected(raw: String) {
        if (state.isStartingPairing || state.pendingPairingSas != null) return
        val clean = raw.trim()
        if (clean.isEmpty()) return
        val parsed = CompanionQRPayload.parse(clean)
        if (parsed?.sourceKind is CompanionQRPayload.SourceKind.ShirabePairingLink) {
            localError = null
            onStartNativePairing(clean)
            return
        }
        val err = onSubmitQr(clean)
        if (err == null) {
            onDismiss()
        } else {
            localError = err
        }
    }

    val shownError = localError ?: state.pairingError
    val errorKind = shownError?.let { PairingErrorClassifier.classify(rawMessage = it) }

    Dialog(
        onDismissRequest = {
            onCancelPairing()
            onDismiss()
        },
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
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (state.isDeepLinkPairingMode) {
                        state.t(L10nKey.PAIR_NATIVE_TITLE)
                    } else {
                        state.t(L10nKey.SCAN_QR)
                    },
                    color = p.textPrimary.toColor(),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(
                    onClick = {
                        onCancelPairing()
                        onDismiss()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = state.t(L10nKey.CANCEL),
                        tint = p.textSecondary.toColor(),
                    )
                }
            }

            val sas = state.pendingPairingSas
            if (sas != null) {
                ShirabeCard(palette = p) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ShirabeLinkerPulseMark(palette = p, size = 42.dp)
                        Text(
                            text = state.t(L10nKey.PAIR_NATIVE_TITLE),
                            color = p.textPrimary.toColor(),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.t(L10nKey.PAIR_SAS_INSTRUCTION),
                            color = p.textSecondary.toColor(),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.elevatedBg.toColor())
                                .border(1.dp, p.accent.toColor().copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 22.dp, vertical = 10.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    text = "${sas.take(3)} ${sas.drop(3)}",
                                    color = p.accent.toColor(),
                                    fontSize = 32.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = p.accent.toColor(),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = state.t(L10nKey.PAIR_WAITING_APPROVAL),
                                color = p.textSecondary.toColor(),
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            } else if (state.isStartingPairing) {
                ShirabeCard(palette = p) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ShirabeLinkerPulseMark(palette = p, size = 40.dp)
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = p.accent.toColor(),
                            strokeWidth = 2.5.dp,
                        )
                        Text(
                            text = state.t(L10nKey.PAIR_CONNECTING),
                            color = p.textSecondary.toColor(),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else if (!state.isDeepLinkPairingMode) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(p.railBg.toColor())
                        .border(1.dp, p.border.toColor(), RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (hasCameraPermission) {
                        key(scannerResetKey) {
                            CameraXQrPreview(
                                modifier = Modifier.fillMaxSize(),
                                onQrDetected = ::handleDetected,
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = state.t(L10nKey.CAMERA_UNAVAILABLE_HINT),
                                color = p.textSecondary.toColor(),
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center,
                            )
                            ShirabePrimaryButton(
                                text = state.t(L10nKey.CAMERA_PERMISSION_BUTTON),
                                palette = p,
                                icon = Icons.Rounded.CameraAlt,
                                onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                            )
                        }
                    }
                }
            }

            if (shownError != null) {
                val activeKind = errorKind ?: PairingErrorKind.Generic
                ShirabeErrorBanner(
                    summary = activeKind.localizedExplanationKey?.let(state::t),
                    message = shownError,
                    copyLabel = state.t(L10nKey.COPY_RAW_ERROR),
                    palette = p,
                    onCopy = { onCopyText(shownError) },
                    onDismiss = {
                        lastClassifiedKind = activeKind
                        localError = null
                        onDismissPairingError()
                    },
                )
            }

            if (!state.isStartingPairing && sas == null) {
                val effectiveKind = errorKind ?: lastClassifiedKind
                val retryUrl = state.pendingPairingUrl
                if (state.isDeepLinkPairingMode) {
                    ShirabeCard(palette = p) {
                        if (effectiveKind.requiresNewQrScan || retryUrl == null) {
                            ShirabePrimaryButton(
                                text = state.t(L10nKey.PAIR_SCAN_NEW_QR),
                                palette = p,
                                icon = Icons.Rounded.QrCodeScanner,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = ::resetToFreshScanner,
                            )
                        } else {
                            ShirabePrimaryButton(
                                text = state.t(L10nKey.PAIR_RETRY),
                                palette = p,
                                icon = Icons.Rounded.Refresh,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    localError = null
                                    onStartNativePairing(retryUrl)
                                },
                            )
                            ShirabeSubtleButton(
                                text = state.t(L10nKey.PAIR_SCAN_NEW_QR),
                                palette = p,
                                icon = Icons.Rounded.QrCodeScanner,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = ::resetToFreshScanner,
                            )
                        }
                    }
                } else {
                    if (shownError != null && errorKind != null) {
                        if (errorKind.requiresNewQrScan) {
                            ShirabePrimaryButton(
                                text = state.t(L10nKey.PAIR_SCAN_NEW_QR),
                                palette = p,
                                icon = Icons.Rounded.QrCodeScanner,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = ::resetToFreshScanner,
                            )
                        } else if (errorKind is PairingErrorKind.RateLimited && retryUrl != null) {
                            ShirabePrimaryButton(
                                text = state.t(L10nKey.PAIR_RETRY),
                                palette = p,
                                icon = Icons.Rounded.Refresh,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    localError = null
                                    onStartNativePairing(retryUrl)
                                },
                            )
                        }
                    }

                    ShirabeCard(palette = p) {
                        OutlinedTextField(
                            value = manualLink,
                            onValueChange = { manualLink = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    text = state.t(L10nKey.PASTE_QR_PLACEHOLDER),
                                    color = p.textTertiary.toColor(),
                                    fontSize = 12.5.sp,
                                )
                            },
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = p.textPrimary.toColor(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                            ),
                            minLines = 2,
                            maxLines = 4,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = p.accent.toColor(),
                                unfocusedBorderColor = p.border.toColor(),
                                focusedContainerColor = p.elevatedBg.toColor(),
                                unfocusedContainerColor = p.elevatedBg.toColor(),
                            ),
                            shape = RoundedCornerShape(10.dp),
                        )
                        ShirabePrimaryButton(
                            text = state.t(L10nKey.IMPORT_QR_BUTTON),
                            palette = p,
                            icon = Icons.Rounded.Download,
                            enabled = manualLink.trim().isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { handleDetected(manualLink) },
                        )
                    }
                }
            }

            ShirabeSubtleButton(
                text = state.t(L10nKey.CANCEL),
                palette = p,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onCancelPairing()
                    onDismiss()
                },
            )
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}

@Composable
private fun CameraXQrPreview(
    modifier: Modifier = Modifier,
    onQrDetected: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val delivered = remember { AtomicBoolean(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val previewView = remember { PreviewView(context) }

    DisposableEffect(lifecycleOwner) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        cameraProviderFuture.addListener(
            {
                runCatching {
                    val cameraProvider = cameraProviderFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analyzer = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { analysis ->
                            analysis.setAnalyzer(
                                executor,
                                ZxingQrImageAnalyzer { decoded ->
                                    if (delivered.compareAndSet(false, true)) {
                                        mainExecutor.execute { onQrDetected(decoded) }
                                    }
                                },
                            )
                        }
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analyzer,
                    )
                }
            },
            mainExecutor,
        )

        onDispose {
            runCatching { cameraProviderFuture.get().unbindAll() }
            executor.shutdown()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier,
    )
}

private class ZxingQrImageAnalyzer(
    private val onDecoded: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            val width = image.width
            val height = image.height
            val source = PlanarYUVLuminanceSource(
                data,
                plane.rowStride,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = reader.decodeWithState(bitmap)
            val text = result.text?.trim()
            if (!text.isNullOrEmpty()) {
                onDecoded(text)
            }
        } catch (_: Exception) {
            // Frame had no readable QR code; ignore and continue scanning.
        } finally {
            reader.reset()
            image.close()
        }
    }
}
