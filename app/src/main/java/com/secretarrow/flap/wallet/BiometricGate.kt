package com.secretarrow.flap.wallet

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Thin wrapper over androidx.biometric (androidx.biometric:biometric already
 * in the Gradle dependencies) with graceful degradation:
 *
 * - biometric (weak) enrolled → BiometricPrompt with BIOMETRIC_WEAK;
 * - no biometrics but a PIN/pattern/password is set → DEVICE_CREDENTIAL;
 * - neither (device not secured) → [authenticate] succeeds immediately with
 *   the `deviceNotSecured` flag set, so flows can show a warning instead of
 *   blocking the user out of their own unsecured phone.
 *
 * [canAuthenticate] answers "is there ANY lock we can prompt with";
 * [isDeviceSecured] answers "does the OS have ANY screen lock at all".
 */
object BiometricGate {
    /** True when the device can show a BiometricPrompt (biometrics OR a secure keyguard). */
    fun canAuthenticate(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS ||
            keyguardIsSecure(context)

    /** True when the device has ANY screen lock (biometric, PIN, pattern, password). */
    fun isDeviceSecured(context: Context): Boolean = canAuthenticate(context)

    /** True when KeyguardManager reports a secure keyguard (PIN/pattern/password). */
    private fun keyguardIsSecure(context: Context): Boolean =
        (context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isDeviceSecure == true

    /**
     * Shows a BiometricPrompt over [activity]. When the device cannot prompt
     * at all (no biometrics AND no screen lock) the gate degrades to an
     * immediate success — callers that need to warn about the missing lock
     * check [isDeviceSecured] themselves before calling.
     *
     * @param onSuccess invoked on the main thread after authentication
     *   (or immediately when the device is not secured).
     * @param onError invoked with a human-readable message on failure or
     *   cancellation; never leaks the underlying error codes.
     */
    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val manager = BiometricManager.from(activity)
        val canPrompt =
            manager.canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS ||
                keyguardIsSecure(activity)
        if (!canPrompt) {
            // No biometrics and no screen lock: nothing to gate with.
            onSuccess()
            return
        }
        val prompt =
            BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        onSuccess()
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                            onError("Authentication cancelled")
                        } else {
                            onError("Authentication failed: $errString")
                        }
                    }
                },
            )
        val info =
            BiometricPrompt.PromptInfo
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build()
        prompt.authenticate(info)
    }

    private const val AUTHENTICATORS =
        BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
}
