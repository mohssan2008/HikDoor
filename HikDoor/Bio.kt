package com.hikdoor.app

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/** Fingerprint / face (or the phone's PIN) before opening a door. */
object Bio {
    private const val AUTH = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    fun available(a: FragmentActivity) =
        BiometricManager.from(a).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

    /** Runs [ok] straight away if the option is off; otherwise asks first. */
    fun guard(a: FragmentActivity, doorTitle: String, ok: () -> Unit, cancelled: () -> Unit = {}) {
        if (!Prefs.requireBio(a) || !available(a)) { ok(); return }
        val prompt = BiometricPrompt(a, ContextCompat.getMainExecutor(a),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = ok()
                override fun onAuthenticationError(code: Int, msg: CharSequence) = cancelled()
            })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("فتح $doorTitle")
                .setSubtitle("أكّد إنك أنت")
                .setAllowedAuthenticators(AUTH)
                .build()
        )
    }
}
