package com.secretarrow.flap.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Primary gradient CTA. The gradient paints the FL palette (theme-dependent:
 * bright cyan→violet in dark, deep cyan-600→violet-700 in light) over a
 * transparent Material container, and the label is pinned to the scheme's
 * [androidx.compose.material3.MaterialTheme.colorScheme.onPrimary] so it keeps
 * its contrast against the gradient in BOTH themes.
 */
@Composable
fun FlButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
) {
    val extra = LocalFlExtraColors.current
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier =
            modifier.background(
                Brush.horizontalGradient(listOf(extra.gradientStart, extra.gradientEnd)),
            ),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        contentPadding = contentPadding,
    ) {
        Text(text)
    }
}

/** Secondary outline button. */
@Composable
fun FlOutlinedButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier) {
        Text(text)
    }
}

/** Low-emphasis text button. */
@Composable
fun FlTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(onClick = onClick, modifier = modifier) {
        Text(text)
    }
}
