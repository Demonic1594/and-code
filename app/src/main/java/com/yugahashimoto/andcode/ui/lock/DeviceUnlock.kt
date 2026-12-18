package com.yugahashimoto.andcode.ui.lock

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle

/** How a prompt ended. */
internal enum class UnlockAttempt {
    /** The user is unlocked. */
    UNLOCKED,

    /** The prompt ended without an unlock. */
    NOT_UNLOCKED,

    /** A bound prompt cannot work on this device just now; the ordinary one takes over for the rest of the app run. */
    HAND_OVER,

    /** The same, for a cause that will not mend itself; the ordinary prompt takes over for good. */
    HAND_OVER_FOR_GOOD,
}

/**
 * Whether a bound prompt that ended with an error leaves the binding standing.
 *
 * An error the user brings about themselves only ends the prompt, and the next unlock is bound
 * again: failing on purpose must not trade the bound prompt for the ordinary one. A device without
 * a biometric reader hands over for good at once. Any other error may be the device's doing: one
 * that says the device cannot show a bound prompt right now hands over at once, and a few others in
 * a row hand over too, since no device may keep a user out for as long as the app runs. An error
 * said to be the user's that arrived before anyone could have tapped anything counts among the
 * others.
 */
internal class BoundPromptFailures(
    private val limit: Int = UNEXPLAINED_LIMIT,
    /** Errors that arrive this soon after the prompt was started were not a tap on it. */
    private val tooQuickMillis: Long = TOO_QUICK_MILLIS,
) {
    private var unexplained = 0

    /** A prompt unlocked, so the count of unexplained errors starts again. */
    fun unlocked() {
        unexplained = 0
    }

    /**
     * What a prompt means. It ended with [errorCode], [afterMillis] after it was started, and was
     * bound or not.
     */
    fun error(
        errorCode: Int,
        bound: Boolean,
        afterMillis: Long,
    ): UnlockAttempt {
        if (!bound) return UnlockAttempt.NOT_UNLOCKED
        return when {
            errorCode in NO_READER -> UnlockAttempt.HAND_OVER_FOR_GOOD
            errorCode in DEVICE_SIDE -> UnlockAttempt.HAND_OVER
            errorCode in USER_SIDE && afterMillis >= tooQuickMillis -> {
                unexplained = 0
                UnlockAttempt.NOT_UNLOCKED
            }
            else -> {
                unexplained++
                if (unexplained >= limit) UnlockAttempt.HAND_OVER else UnlockAttempt.NOT_UNLOCKED
            }
        }
    }

    private companion object {
        /** Cancelling, the negative button, or letting the prompt time out: the user's own doing. */
        val USER_SIDE =
            setOf(
                BiometricPrompt.ERROR_USER_CANCELED,
                BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                BiometricPrompt.ERROR_TIMEOUT,
            )

        /** No reader to show a bound prompt on: nothing will change that while the app is installed. */
        val NO_READER = setOf(BiometricPrompt.ERROR_HW_NOT_PRESENT)

        /** Nothing enrolled, the hardware or its space unavailable for now, no credential, or a security update due. */
        val DEVICE_SIDE =
            setOf(
                BiometricPrompt.ERROR_HW_UNAVAILABLE,
                BiometricPrompt.ERROR_NO_BIOMETRICS,
                BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
                BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED,
                BiometricPrompt.ERROR_NO_SPACE,
            )

        /** How many unexplained errors may end bound prompts in a row before binding is given up. */
        const val UNEXPLAINED_LIMIT = 3

        /**
         * The prompt is not on screen this soon after it is started, and a report can also wait for
         * a busy main thread; what arrives within this time was not a tap.
         */
        const val TOO_QUICK_MILLIS = 1_500L
    }
}

/** The device's own unlock: a fingerprint or face, falling back to its PIN, pattern or password. */
object DeviceUnlock {
    private const val AUTHENTICATORS = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    /** What a bound prompt may ask for: Android releases a key only to a Class 3 biometric or the device credential. */
    private const val BOUND_AUTHENTICATORS = BIOMETRIC_STRONG or DEVICE_CREDENTIAL

    private val failures = BoundPromptFailures()

    /** Whether the device has any lock to ask for. Without one, the setting cannot be turned on. */
    fun isAvailable(context: Context): Boolean =
        isSupported() && BiometricManager.from(context).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS

    /**
     * Android 9 and later. Before it, androidx.biometric shows its own fingerprint dialog, built
     * with AppCompat, which crashes under this app's theme; a lock that crashes on opening would
     * shut the user out of the app.
     */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    /** Shows the system prompt; [onResult] gets whether the user unlocked. */
    fun ask(
        activity: FragmentActivity,
        title: String,
        subtitle: String?,
        onResult: (Boolean) -> Unit,
    ) {
        // The prompt is bound to a key wherever Android lets that cost nothing; see [AppLockKey].
        // When the device turns out not to manage the bound prompt, this unlock and every later one
        // use the ordinary prompt, so that nothing of it can keep anyone out.
        show(activity, title, subtitle, AppLockKey.begin(activity)) { attempt ->
            when (attempt) {
                UnlockAttempt.UNLOCKED -> onResult(true)
                UnlockAttempt.NOT_UNLOCKED -> onResult(false)
                UnlockAttempt.HAND_OVER, UnlockAttempt.HAND_OVER_FOR_GOOD -> {
                    AppLockKey.giveUp(activity, attempt == UnlockAttempt.HAND_OVER_FOR_GOOD)
                    // A prompt shown while the app is away would be left on the launcher. The next
                    // time the app is opened, the lock asks again, with the ordinary prompt.
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        show(activity, title, subtitle, null) { onResult(it == UnlockAttempt.UNLOCKED) }
                    } else {
                        onResult(false)
                    }
                }
            }
        }
    }

    private fun show(
        activity: FragmentActivity,
        title: String,
        subtitle: String?,
        started: AppLockKey.Started?,
        onDone: (UnlockAttempt) -> Unit,
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val prompt =
            BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    // An ordinary prompt is trusted as before. A bound one opens the lock only when
                    // the cipher it was started with has done its work.
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                        onDone(
                            when (started) {
                                null -> UnlockAttempt.UNLOCKED
                                else ->
                                    when (AppLockKey.finished(activity, result.cryptoObject != null, started)) {
                                        AppLockKey.Work.UNLOCKED -> {
                                            failures.unlocked()
                                            UnlockAttempt.UNLOCKED
                                        }
                                        AppLockKey.Work.NO_CIPHER -> UnlockAttempt.HAND_OVER_FOR_GOOD
                                        AppLockKey.Work.FAILED -> UnlockAttempt.HAND_OVER
                                    }
                            },
                        )

                    // A single failed fingerprint keeps the prompt open; only an error ends it.
                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) = onDone(failures.error(errorCode, started != null, SystemClock.elapsedRealtime() - startedAt))
                },
            )
        val info =
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .apply { subtitle?.let(::setSubtitle) }
                .setAllowedAuthenticators(if (started == null) AUTHENTICATORS else BOUND_AUTHENTICATORS)
                .build()
        if (started == null) {
            prompt.authenticate(info)
        } else {
            // A device may refuse to start a bound prompt at all. That is the binding failing, not a
            // reason to crash the lock.
            runCatching { prompt.authenticate(info, BiometricPrompt.CryptoObject(started.cipher)) }
                .onFailure { onDone(UnlockAttempt.HAND_OVER_FOR_GOOD) }
        }
    }
}
