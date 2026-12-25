package com.secretarrow.flap.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.core.util.copyToClipboard
import kotlinx.coroutines.delay

/**
 * Severity of an [InlineBanner].
 *
 * NOTE: the app NEVER uses snackbars, toasts or floating text popups — feedback is
 * always rendered inline with this banner (requirement).
 */
enum class BannerSeverity { Success, Info, Warning, Error }

/**
 * Inline feedback banner. The single sanctioned way to communicate transient
 * results/messages to the user (no snackbars, no toasts, no dialogs for text-only
 * feedback).
 */
@Composable
fun InlineBanner(
    text: String,
    modifier: Modifier = Modifier,
    severity: BannerSeverity = BannerSeverity.Info,
    action: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val (container, content, icon) =
        when (severity) {
            BannerSeverity.Success -> Triple(scheme.tertiary.copy(alpha = 0.14f), scheme.tertiary, Icons.Default.CheckCircle)
            BannerSeverity.Info -> Triple(scheme.primary.copy(alpha = 0.12f), scheme.primary, Icons.Default.Info)
            BannerSeverity.Warning ->
                Triple(
                    LocalFlExtraColors.current.warningContainer,
                    LocalFlExtraColors.current.onWarningContainer,
                    Icons.Default.WarningAmber,
                )
            BannerSeverity.Error -> Triple(scheme.errorContainer, scheme.onErrorContainer, Icons.Default.ErrorOutline)
        }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(container, RoundedCornerShape(14.dp))
                .border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = content,
            modifier = Modifier.weight(1f),
        )
        action?.invoke()
    }
}

/** Section header with optional trailing content. */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        trailing?.invoke()
    }
}

/** Card-shaped stat tile (label + value + optional icon). */
@Composable
fun StatCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Default.Bolt,
    supporting: String? = null,
) {
    Column(
        modifier =
            modifier
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(18.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            value,
            style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (supporting != null) {
            Text(
                supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** Monospace chip that shows an SS58 address with masking + copy affordance. */
@Composable
fun AddressChip(
    address: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shown = if (address.length > 13) "${address.take(6)}…${address.takeLast(6)}" else address
    Text(
        text = shown,
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            modifier
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .clickable { onCopy(address) },
    )
}

/** How long the inline "copied" hint stays up after tapping a [CopyableMono]. */
private const val COPIED_HINT_MS = 1_500L

/**
 * Shortened monospace value (address, tx hash, …) that copies [fullValue] to
 * the clipboard when tapped and briefly swaps to an inline "copied" hint —
 * inline feedback only, never a snackbar or toast. [label] is the already
 * shortened text to render; [fullValue] is also exposed to accessibility
 * services through the content description.
 */
@Composable
fun CopyableMono(
    label: String,
    fullValue: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val context = LocalContext.current
    var copied by remember(fullValue) { mutableStateOf(false) }
    if (copied) {
        LaunchedEffect(fullValue) {
            delay(COPIED_HINT_MS)
            copied = false
        }
    }
    Text(
        text = if (copied) "copied ✓" else label,
        style = style.copy(fontFamily = FontFamily.Monospace),
        color = if (copied) MaterialTheme.colorScheme.tertiary else color,
        modifier =
            modifier
                .clickable {
                    copyToClipboard(context, fullValue)
                    copied = true
                }.semantics { contentDescription = fullValue },
    )
}

/** Determinate progress ring with a centered label. */
@Composable
fun ProgressRing(
    fraction: Float,
    modifier: Modifier = Modifier,
    strokeWidth: Float = 10f,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
) {
    val extra = LocalFlExtraColors.current
    androidx.compose.foundation.Canvas(modifier = modifier) {
        val stroke = strokeWidth
        drawArc(
            color = trackColor,
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            style = Stroke(width = stroke),
        )
        if (fraction > 0f) {
            drawArc(
                brush =
                    androidx.compose.ui.graphics.Brush.sweepGradient(
                        listOf(extra.gradientStart, extra.gradientEnd),
                    ),
                startAngle = -90f,
                sweepAngle = 360f * fraction.coerceIn(0f, 1f),
                useCenter = false,
                style = Stroke(width = stroke),
            )
        }
    }
}

/** Full-width loading block. */
@Composable
fun LoadingState(
    label: String = "Loading…",
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 3.dp,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** Offline / error state with a retry action. */
@Composable
fun ErrorState(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    retryLabel: String = "Retry",
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            Icons.Default.CloudOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(36.dp),
        )
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (onRetry != null) {
            FlButton(text = retryLabel, onClick = onRetry)
        }
    }
}

/** Empty state block. */
@Composable
fun EmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Default.Info,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(40.dp),
        )
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        action?.invoke()
    }
}
