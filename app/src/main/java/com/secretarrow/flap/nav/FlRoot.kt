package com.secretarrow.flap.nav

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * Root composable mounted by [com.secretarrow.flap.MainActivity].
 *
 * PLACEHOLDER: the navigation wave (screens + NavHost + deep links) lands in
 * Wave 3 and replaces this body wholesale — the signature is final. It exists
 * so the app module (and its unit-test variant) compiles while the UI wave is
 * in flight; it is a real, honest loading placeholder, not a fake success.
 */
@Composable
fun FlRoot(
    deepLinkRoute: String?,
    onDeepLinkConsumed: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text = "FLOP AutoPilot")
    }
}
