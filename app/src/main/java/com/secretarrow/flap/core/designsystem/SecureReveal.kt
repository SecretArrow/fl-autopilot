package com.secretarrow.flap.core.designsystem

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Biometric gating state of a [SecureReveal]. */
private enum class BiometricGate {
    /** No gate requested — hold-to-reveal only. */
    NotRequired,

    /** Requested and hardware is enrolled — the first reveal needs a biometric check. */
    Required,

    /** Requested but unavailable here — graceful fallback to hold-to-reveal. */
    HoldOnly,
}

/**
 * Secure reveal surface for secrets (recovery phrases, DID secrets).
 *
 * The secret [content] stays hidden behind a "Hold to reveal" card: pressing
 * and holding fills a progress ring over [holdMillis]; once the ring is full,
 * [onReveal] runs and the secret is shown for [revealMillis] before it hides
 * itself again (a "Hide now" button hides it early). Every exit from the revealed state also runs [onHidden],
 * so callers can drop the plaintext from memory. Feedback — including
 * biometric problems — is always rendered inline (never a toast).
 *
 * When [requireBiometric] is true and the device has usable biometrics, the
 * first reveal is additionally gated by a system [BiometricPrompt]. Devices
 * without biometric hardware (or hosts that are not a FragmentActivity, which
 * the prompt requires) fall back gracefully to the hold-only flow.
 *
 * Self-contained: no repository or data-layer dependencies — screens adopt it
 * with just the content they want to protect.
 */
@Composable
fun SecureReveal(
    revealLabel: String,
    onReveal: () -> Unit,
    modifier: Modifier = Modifier,
    requireBiometric: Boolean = false,
    holdMillis: Long = 700L,
    revealMillis: Long = 10_000L,
    onHidden: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gate = remember(requireBiometric) { biometricGateOf(context, requireBiometric) }
    var revealed by remember { mutableStateOf(false) }
    var biometricUnlocked by rememberSaveable { mutableStateOf(gate != BiometricGate.Required) }
    var feedback by rememberSaveable { mutableStateOf<String?>(null) }
    var holdProgress by remember { mutableStateOf(0f) }
    var holdJob by remember { mutableStateOf<Job?>(null) }

    fun startHold() {
        holdJob?.cancel()
        holdJob =
            scope.launch {
                try {
                    animate(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = tween(holdMillis.toInt(), easing = LinearEasing),
                    ) { value, _ ->
                        holdProgress = value
                    }
                    feedback = null
                    revealed = true
                    onReveal()
                } finally {
                    holdProgress = 0f
                }
            }
    }

    fun requestUnlock() {
        val activity = context as? FragmentActivity
        if (activity == null) {
            // The prompt needs a FragmentActivity host — fall back to hold-only.
            biometricUnlocked = true
            feedback = "Biometric unlock is unavailable here — hold to reveal instead."
            return
        }
        showBiometricPrompt(
            activity = activity,
            title = revealLabel,
            onUnlocked = {
                biometricUnlocked = true
                feedback = null
            },
            onError = { message -> feedback = message },
        )
    }

    // Revealed secrets auto-hide after the reveal window. Every exit from the
    // revealed state — the auto-hide below or the "Hide now" button — reports
    // back through [onHidden] exactly once.
    var wasRevealed by remember { mutableStateOf(false) }
    LaunchedEffect(revealed) {
        when {
            revealed -> {
                wasRevealed = true
                delay(revealMillis)
                revealed = false
            }
            wasRevealed -> {
                wasRevealed = false
                onHidden()
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (revealed) {
            RevealedSecret(
                autoHideSeconds = (revealMillis / 1_000).toInt(),
                onHide = { revealed = false },
                content = content,
            )
        } else {
            HoldToRevealCard(
                revealLabel = revealLabel,
                holdProgress = holdProgress,
                autoHideSeconds = (revealMillis / 1_000).toInt(),
                onPress = {
                    when {
                        revealed -> Unit
                        gate == BiometricGate.Required && !biometricUnlocked -> requestUnlock()
                        else -> startHold()
                    }
                },
                onRelease = { holdJob?.cancel() },
            )
        }
        feedback?.let { InlineBanner(text = it, severity = BannerSeverity.Warning) }
    }
}

/** The hidden state: lock icon inside a hold-progress ring plus instructions. */
@Composable
private fun HoldToRevealCard(
    revealLabel: String,
    holdProgress: Float,
    autoHideSeconds: Int,
    onPress: () -> Unit,
    onRelease: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            onPress()
                            try {
                                tryAwaitRelease()
                            } finally {
                                onRelease()
                            }
                        },
                    )
                }.padding(horizontal = 20.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            ProgressRing(
                fraction = holdProgress,
                modifier = Modifier.size(64.dp),
                strokeWidth = 6f,
            )
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = revealLabel,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "Hold to reveal — it hides again after $autoHideSeconds seconds.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** The revealed state: the secret plus the auto-hide countdown and hide button. */
@Composable
private fun RevealedSecret(
    autoHideSeconds: Int,
    onHide: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Auto-hidden in $autoHideSeconds seconds.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            FlTextButton(text = "Hide now", onClick = onHide)
        }
    }
}

/**
 * Whether the reveal flow must be gated by a biometric check on this device.
 * Anything other than a confirmed, enrolled authenticator degrades to the
 * hold-only flow.
 */
private fun biometricGateOf(
    context: Context,
    requireBiometric: Boolean,
): BiometricGate {
    if (!requireBiometric) return BiometricGate.NotRequired
    val canAuthenticate =
        BiometricManager
            .from(context)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
    return if (canAuthenticate == BiometricManager.BIOMETRIC_SUCCESS) BiometricGate.Required else BiometricGate.HoldOnly
}

/** Shows the system biometric prompt that gates the first reveal. */
private fun showBiometricPrompt(
    activity: FragmentActivity,
    title: String,
    onUnlocked: () -> Unit,
    onError: (String) -> Unit,
) {
    val prompt =
        BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onUnlocked()
                }

                override fun onAuthenticationError(
                    errorCode: Int,
                    errString: CharSequence,
                ) {
                    onError(errString.toString().ifBlank { "Biometric check was canceled" })
                }
            },
        )
    prompt.authenticate(
        BiometricPrompt.PromptInfo
            .Builder()
            .setTitle(title)
            .setSubtitle("Confirm it is you before revealing this secret")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .build(),
    )
}
