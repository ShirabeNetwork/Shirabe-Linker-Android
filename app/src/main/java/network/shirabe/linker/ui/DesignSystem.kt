package network.shirabe.linker.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import network.shirabe.linker.core.AppIconVariant
import network.shirabe.linker.core.ShirabePalette
import network.shirabe.linker.core.ShirabeRgb

fun ShirabeRgb.toColor(): Color = Color(r, g, b)

/**
 * Minimalist Left-Red -> Right-Gold ECG heartbeat pulse mark matching Shirabe Linker iOS
 * with contact-point-only blend right at the R peak.
 */
@Composable
fun ShirabeLinkerPulseMark(
    leftColor: Color,
    rightColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
) {
    Canvas(modifier = modifier.size(width = size, height = size * 0.72f)) {
        val w = this.size.width
        val h = this.size.height
        val baseY = h * 0.54f
        val path = Path().apply {
            moveTo(w * 0.04f, baseY)
            lineTo(w * 0.21f, baseY)
            quadraticTo(w * 0.27f, baseY - h * 0.22f, w * 0.33f, baseY)
            lineTo(w * 0.38f, baseY)
            lineTo(w * 0.43f, baseY + h * 0.22f)
            lineTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.57f, h * 0.92f)
            lineTo(w * 0.62f, baseY)
            lineTo(w * 0.68f, baseY)
            quadraticTo(w * 0.76f, baseY - h * 0.26f, w * 0.84f, baseY)
            lineTo(w * 0.96f, baseY)
        }
        val brush = Brush.linearGradient(
            0.0f to leftColor,
            0.47f to leftColor,
            0.53f to rightColor,
            1.0f to rightColor,
            start = Offset(0f, baseY),
            end = Offset(w, baseY),
        )
        drawPath(
            path = path,
            brush = brush,
            style = Stroke(
                width = maxOf(2.2.dp.toPx(), w * 0.082f),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

@Composable
fun ShirabeLinkerPulseMark(
    palette: ShirabePalette,
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
) {
    ShirabeLinkerPulseMark(
        leftColor = Color(0xFFDF4D45),
        rightColor = if (palette.isDark) Color(0xFFE0A63E) else palette.accent.toColor(),
        modifier = modifier,
        size = size,
    )
}

@Composable
fun AppIconPreviewBadge(
    variant: AppIconVariant,
    borderColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(12.dp))
            .background(variant.previewBg.toColor())
            .border(1.dp, borderColor, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        ShirabeLinkerPulseMark(
            leftColor = variant.previewStrokeLeft.toColor(),
            rightColor = variant.previewStrokeRight.toColor(),
            size = size * 0.72f,
        )
    }
}

@Composable
fun ShirabeCard(
    palette: ShirabePalette,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardBg.toColor())
            .border(1.dp, palette.border.toColor(), RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
fun ShirabePill(
    text: String,
    fg: Color,
    bg: Color,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 9.dp, vertical = 4.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(12.dp),
            )
        }
        Text(
            text = text,
            color = fg,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ShirabePrimaryButton(
    text: String,
    palette: ShirabePalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(42.dp),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.accent.toColor(),
            contentColor = palette.accentFg.toColor(),
            disabledContainerColor = palette.accent.toColor().copy(alpha = 0.4f),
            disabledContentColor = palette.accentFg.toColor().copy(alpha = 0.7f),
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(
            text = text,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ShirabeSubtleButton(
    text: String,
    palette: ShirabePalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(42.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, palette.border.toColor()),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = palette.elevatedBg.toColor(),
            contentColor = palette.textPrimary.toColor(),
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ShirabeDangerButton(
    text: String,
    palette: ShirabePalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val danger = palette.statusDanger.toColor()
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, danger.copy(alpha = 0.45f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = danger.copy(alpha = if (palette.isDark) 0.14f else 0.09f),
            contentColor = danger,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(modifier = Modifier.width(7.dp))
        }
        Text(
            text = text,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Selectable + one-click copyable raw error banner matching Shirabe desktop & iOS invariants.
 */
@Composable
fun ShirabeErrorBanner(
    message: String,
    copyLabel: String,
    palette: ShirabePalette,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    val danger = palette.statusDanger.toColor()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(danger.copy(alpha = if (palette.isDark) 0.14f else 0.09f))
            .border(1.dp, danger.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = danger,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(16.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!summary.isNullOrEmpty()) {
                    Text(
                        text = summary,
                        color = palette.textPrimary.toColor(),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 18.sp,
                    )
                }
                SelectionContainer {
                    Text(
                        text = message,
                        color = if (summary.isNullOrEmpty()) {
                            palette.textPrimary.toColor()
                        } else {
                            palette.textSecondary.toColor()
                        },
                        fontSize = if (summary.isNullOrEmpty()) 12.5.sp else 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = palette.textSecondary.toColor(),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    tint = danger,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = copyLabel,
                    color = danger,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
