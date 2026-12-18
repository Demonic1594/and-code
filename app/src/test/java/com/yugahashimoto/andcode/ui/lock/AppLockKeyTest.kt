package com.yugahashimoto.andcode.ui.lock

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockKeyTest {
    @Test
    fun `the prompt is bound from Android 11 on, and only with a Class 3 biometric enrolled`() {
        assertTrue(AppLockKey.canBind(sdk = 30, strongBiometricEnrolled = true))
        assertTrue(AppLockKey.canBind(sdk = 36, strongBiometricEnrolled = true))
        assertFalse(AppLockKey.canBind(sdk = 29, strongBiometricEnrolled = true))
        assertFalse(AppLockKey.canBind(sdk = 30, strongBiometricEnrolled = false))
    }

    @Test
    fun `a bound prompt opens the lock only by a cipher that did its work`() {
        assertEquals(AppLockKey.Work.UNLOCKED, AppLockKey.outcome(cipherArrived = true, workDone = true))
        assertEquals(AppLockKey.Work.NO_CIPHER, AppLockKey.outcome(cipherArrived = false, workDone = false))
        assertEquals(AppLockKey.Work.NO_CIPHER, AppLockKey.outcome(cipherArrived = false, workDone = true))
        assertEquals(AppLockKey.Work.FAILED, AppLockKey.outcome(cipherArrived = true, workDone = false))
    }

    @Test
    fun `the marker survives its storage as text, and a damaged one reads as nothing`() {
        val bytes = ByteArray(48) { (it * 7).toByte() }
        assertArrayEquals(bytes, AppLockKey.decode(AppLockKey.encode(bytes)))
        assertEquals(null, AppLockKey.decode("not something encode wrote!"))
    }
}
