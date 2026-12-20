package com.yugahashimoto.andcode.ui.lock

import androidx.biometric.BiometricPrompt
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundPromptFailuresTest {
    private val userSide =
        listOf(
            BiometricPrompt.ERROR_USER_CANCELED,
            BiometricPrompt.ERROR_NEGATIVE_BUTTON,
            BiometricPrompt.ERROR_TIMEOUT,
        )
    private val deviceSide =
        listOf(
            BiometricPrompt.ERROR_HW_UNAVAILABLE,
            BiometricPrompt.ERROR_NO_BIOMETRICS,
            BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
            BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED,
            BiometricPrompt.ERROR_NO_SPACE,
        )
    private val other = listOf(BiometricPrompt.ERROR_CANCELED, BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_VENDOR, 99)

    /** The failure message of an assertion about an error code. */
    private fun errorOf(code: Int): String = "error $code"

    /** Longer than anyone needs to see a prompt and end it. */
    private val inTheirOwnTime = 4_000L

    @Test
    fun `the ordinary prompt is never a failure of the binding, whatever error ends it`() {
        val failures = BoundPromptFailures()
        (userSide + deviceSide + listOf(BiometricPrompt.ERROR_HW_NOT_PRESENT) + other).forEach {
            assertEquals(errorOf(it), UnlockAttempt.NOT_UNLOCKED, failures.error(it, bound = false, afterMillis = 0))
        }
    }

    @Test
    fun `a bound prompt the user cancelled, refused or let time out leaves the binding standing`() {
        val failures = BoundPromptFailures()
        repeat(5) {
            userSide.forEach {
                assertEquals(errorOf(it), UnlockAttempt.NOT_UNLOCKED, failures.error(it, bound = true, afterMillis = inTheirOwnTime))
            }
        }
    }

    @Test
    fun `a phone with no biometric reader hands over for good at once`() {
        val attempt = BoundPromptFailures().error(BiometricPrompt.ERROR_HW_NOT_PRESENT, bound = true, afterMillis = inTheirOwnTime)
        assertEquals("no reader", UnlockAttempt.HAND_OVER_FOR_GOOD, attempt)
    }

    @Test
    fun `a device that cannot show a bound prompt just now hands over at once, and tries again next time`() {
        deviceSide.forEach {
            val attempt = BoundPromptFailures().error(it, bound = true, afterMillis = inTheirOwnTime)
            assertEquals(errorOf(it), UnlockAttempt.HAND_OVER, attempt)
        }
    }

    @Test
    fun `an error said to be the user's, come before anyone could have tapped, counts against the device`() {
        userSide.forEach { code ->
            val failures = BoundPromptFailures()
            assertEquals(errorOf(code), UnlockAttempt.NOT_UNLOCKED, failures.error(code, bound = true, afterMillis = 300))
            assertEquals(errorOf(code), UnlockAttempt.NOT_UNLOCKED, failures.error(code, bound = true, afterMillis = 600))
            assertEquals(errorOf(code), UnlockAttempt.HAND_OVER, failures.error(code, bound = true, afterMillis = 900))
        }
    }

    @Test
    fun `any other error hands over only when it keeps happening in a row`() {
        other.forEach { code ->
            val failures = BoundPromptFailures()
            assertEquals(errorOf(code), UnlockAttempt.NOT_UNLOCKED, failures.error(code, bound = true, afterMillis = inTheirOwnTime))
            assertEquals(errorOf(code), UnlockAttempt.NOT_UNLOCKED, failures.error(code, bound = true, afterMillis = inTheirOwnTime))
            assertEquals(errorOf(code), UnlockAttempt.HAND_OVER, failures.error(code, bound = true, afterMillis = inTheirOwnTime))
        }
    }

    @Test
    fun `an unlock, or an error of the user's own in their own time, starts that count again`() {
        val code = BiometricPrompt.ERROR_CANCELED
        val failures = BoundPromptFailures()
        failures.error(code, bound = true, afterMillis = inTheirOwnTime)
        failures.error(code, bound = true, afterMillis = inTheirOwnTime)
        failures.unlocked()
        assertEquals(
            "after an unlock",
            UnlockAttempt.NOT_UNLOCKED,
            failures.error(code, bound = true, afterMillis = inTheirOwnTime),
        )
        failures.error(code, bound = true, afterMillis = inTheirOwnTime)
        failures.error(BiometricPrompt.ERROR_USER_CANCELED, bound = true, afterMillis = inTheirOwnTime)
        assertEquals(
            "after the user's own error",
            UnlockAttempt.NOT_UNLOCKED,
            failures.error(code, bound = true, afterMillis = inTheirOwnTime),
        )
        assertEquals("second", UnlockAttempt.NOT_UNLOCKED, failures.error(code, bound = true, afterMillis = inTheirOwnTime))
        assertEquals("third", UnlockAttempt.HAND_OVER, failures.error(code, bound = true, afterMillis = inTheirOwnTime))
    }
}
