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
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import network.shirabe.linker.core.AppIconVariant
import network.shirabe.linker.core.CompanionLocale
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.ProxyBackendPreference
import network.shirabe.linker.core.ShirabeThemeScheme
import network.shirabe.linker.service.GatewayUiState

@Composable
fun SettingsScreen(
    state: GatewayUiState,
    onSelectTheme: (ShirabeThemeScheme) -> Unit,
    onSelectIcon: (AppIconVariant) -> Unit,
    onSelectLocale: (CompanionLocale) -> Unit,
    onSelectBackend: (ProxyBackendPreference) -> Unit,
    onUpdateHost: (GatewayHostProfile) -> Unit,
    onEmergencyClearProxy: () -> Unit,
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
        item(key = "theme") {
            ThemePickerCard(state = state, onSelectTheme = onSelectTheme)
        }
        item(key = "icon") {
            AppIconPickerCard(state = state, onSelectIcon = onSelectIcon)
        }
        item(key = "language") {
            LanguagePickerCard(state = state, onSelectLocale = onSelectLocale)
        }
        item(key = "backend") {
            BackendPreferenceCard(state = state, onSelectBackend = onSelectBackend)
        }
        if (host != null) {
            item(key = "self_heal") {
                SelfHealSettingsCard(
                    state = state,
                    host = host,
                    onUpdateHost = onUpdateHost,
                )
            }
            item(key = "excluded") {
                ShirabeCard(palette = p) {
                    Text(
                        text = state.t(L10nKey.EXCLUDED_DOMAINS_TITLE),
                        color = p.textPrimary.toColor(),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SelectionContainer {
                        Text(
                            text = host.excludedDomains.joinToString(", "),
                            color = p.textSecondary.toColor(),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
        item(key = "cleanup") {
            ShirabeCard(palette = p) {
                ShirabeDangerButton(
                    text = state.t(L10nKey.EMERGENCY_RESET_BUTTON),
                    palette = p,
                    icon = Icons.Rounded.RestartAlt,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onEmergencyClearProxy,
                )
            }
        }
        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ThemePickerCard(
    state: GatewayUiState,
    onSelectTheme: (ShirabeThemeScheme) -> Unit,
) {
    val p = state.palette
    val schemes = ShirabeThemeScheme.entries
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.THEME_SECTION_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        for (row in schemes.chunked(2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (scheme in row) {
                    val selected = state.themeScheme == scheme
                    val sp = scheme.palette
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background((if (selected) p.elevatedBg else p.windowBg).toColor())
                            .border(
                                width = 1.dp,
                                color = (if (selected) p.accent else p.border).toColor(),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .clickable { onSelectTheme(scheme) }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(sp.windowBg.toColor())
                                    .border(0.8.dp, sp.border.toColor(), CircleShape),
                            )
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(sp.accent.toColor()),
                            )
                        }
                        Text(
                            text = scheme.displayName,
                            color = p.textPrimary.toColor(),
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppIconPickerCard(
    state: GatewayUiState,
    onSelectIcon: (AppIconVariant) -> Unit,
) {
    val p = state.palette
    val icons = AppIconVariant.entries
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.ICON_SECTION_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        for (row in icons.chunked(3)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (variant in row) {
                    val selected = state.selectedIcon == variant
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background((if (selected) p.elevatedBg else p.windowBg).toColor())
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = (if (selected) p.accent else p.border).toColor(),
                                shape = RoundedCornerShape(12.dp),
                            )
                            .clickable { onSelectIcon(variant) }
                            .padding(vertical = 10.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        AppIconPreviewBadge(
                            variant = variant,
                            borderColor = p.border.toColor(),
                            size = 44.dp,
                        )
                        Text(
                            text = state.t(variant.labelKey),
                            color = if (selected) p.accent.toColor() else p.textPrimary.toColor(),
                            fontSize = 11.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguagePickerCard(
    state: GatewayUiState,
    onSelectLocale: (CompanionLocale) -> Unit,
) {
    val p = state.palette
    val locales = CompanionLocale.entries
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.LANGUAGE_SECTION_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        for (row in locales.chunked(3)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (loc in row) {
                    val selected = state.locale == loc
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background((if (selected) p.accent else p.elevatedBg).toColor())
                            .border(
                                width = 1.dp,
                                color = (if (selected) p.accent else p.border).toColor(),
                                shape = RoundedCornerShape(9.dp),
                            )
                            .clickable { onSelectLocale(loc) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = loc.nativeLabel,
                            color = (if (selected) p.accentFg else p.textPrimary).toColor(),
                            fontSize = 12.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackendPreferenceCard(
    state: GatewayUiState,
    onSelectBackend: (ProxyBackendPreference) -> Unit,
) {
    val p = state.palette
    val options = listOf(
        ProxyBackendPreference.AUTO to L10nKey.BACKEND_AUTO,
        ProxyBackendPreference.DIRECT_SECURE_SETTINGS to L10nKey.BACKEND_DIRECT,
        ProxyBackendPreference.SHIZUKU to L10nKey.BACKEND_SHIZUKU,
    )
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.BACKEND_SECTION_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        for ((pref, labelKey) in options) {
            val selected = state.backendPreference == pref
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background((if (selected) p.elevatedBg else p.windowBg).toColor())
                    .border(
                        width = 1.dp,
                        color = (if (selected) p.accent else p.border).toColor(),
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable { onSelectBackend(pref) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = (if (selected) p.accent else p.textTertiary).toColor(),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = state.t(labelKey),
                    color = p.textPrimary.toColor(),
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun SelfHealSettingsCard(
    state: GatewayUiState,
    host: GatewayHostProfile,
    onUpdateHost: (GatewayHostProfile) -> Unit,
) {
    val p = state.palette
    ShirabeCard(palette = p) {
        Text(
            text = state.t(L10nKey.SELF_HEAL_SECTION_TITLE),
            color = p.textPrimary.toColor(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = state.t(L10nKey.AUTO_HEAL_TOGGLE),
                color = p.textPrimary.toColor(),
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = host.autoHealEnabled,
                onCheckedChange = { enabled ->
                    onUpdateHost(host.copy(autoHealEnabled = enabled))
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = p.accentFg.toColor(),
                    checkedTrackColor = p.accent.toColor(),
                    uncheckedThumbColor = p.textSecondary.toColor(),
                    uncheckedTrackColor = p.trackBg.toColor(),
                    uncheckedBorderColor = p.border.toColor(),
                ),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = state.t(L10nKey.FAILURE_THRESHOLD_LABEL),
                color = p.textSecondary.toColor(),
                fontSize = 12.5.sp,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    val next = (host.clampedFailureThreshold - 1).coerceAtLeast(1)
                    onUpdateHost(host.copy(selfHealFailureThreshold = next))
                },
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.elevatedBg.toColor()),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Remove,
                    contentDescription = null,
                    tint = p.textPrimary.toColor(),
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = "${host.clampedFailureThreshold}×",
                color = p.accent.toColor(),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            )
            IconButton(
                onClick = {
                    val next = (host.clampedFailureThreshold + 1).coerceAtMost(6)
                    onUpdateHost(host.copy(selfHealFailureThreshold = next))
                },
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.elevatedBg.toColor()),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    tint = p.textPrimary.toColor(),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
