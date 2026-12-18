package com.yugahashimoto.andcode.ui.lock

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Ties the app lock's prompt to a key wherever Android lets that cost nothing.
 *
 * A prompt can be started with a cipher from a key that only the user's authentication releases.
 * The system then reports success with that cipher released, and the lock opens only after the
 * cipher has done its work ([finished]): a report of success with no authentication behind it
 * carries no working cipher and gets nothing. Such a prompt asks for a Class 3 biometric, a
 * fingerprint or a secure face unlock, and Android 11 is the first version on which it still
 * offers the PIN, pattern or password beside it. So the prompt is bound only there, and only when
 * such a biometric is enrolled. On Android 9 and 10, and on a device with a weaker biometric only,
 * nothing changes.
 *
 * The key guards nothing but a marker, [MARKER], kept encrypted in the app's private storage. A
 * biometric enrolled anew or a new device credential invalidates the key; the prompt after that
 * makes a new marker, and the one after that opens with it.
 *
 * Nothing here can keep anyone out. When binding fails, [giveUp] is called and [DeviceUnlock]
 * uses the ordinary prompt from then on: for the rest of the app run in most cases, and for good,
 * recorded, only for a cause that will not mend itself: a bound prompt that will not start, one
 * that reports success without bringing the cipher, or a phone with no biometric reader. Turning
 * the lock off and on again ([startOver]) makes the app try once more.
 */
internal object AppLockKey {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "andcode.app_lock"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val PREFS_NAME = "app_lock"
    private const val KEY_MARKER = "marker"
    private const val KEY_IV = "iv"
    private const val KEY_GIVEN_UP = "given_up"

    /** What the key encrypts. It is no secret, only something no other key can produce. */
    private val MARKER = "AndCode app lock".toByteArray()

    /** The first Android version on which a bound prompt still offers the device credential. */
    private const val BOUND_FROM_SDK = Build.VERSION_CODES.R

    /** Set when binding has failed on this device; the lock then uses the ordinary prompt until the app restarts. */
    @Volatile
    private var broken = false

    /** A cipher a prompt is started with. [unlocking] is true when it is set up to open the marker, and false to make a new one. */
    data class Started internal constructor(
        val cipher: Cipher,
        val unlocking: Boolean,
    )

    /** Whether the prompt can be bound on a device on Android [sdk] with, or without, a Class 3 biometric enrolled. */
    internal fun canBind(
        sdk: Int,
        strongBiometricEnrolled: Boolean,
    ): Boolean = sdk >= BOUND_FROM_SDK && strongBiometricEnrolled

    /** The cipher to start the prompt with, or null when it is not to be bound now: the ordinary prompt is used then. */
    fun begin(context: Context): Started? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (!toBeBound(context)) return null
        return boundPromptFor(context)
    }

    /** Android 11 or later and not given up: the cipher the prompt is started with, or null when the device will not manage one. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun boundPromptFor(context: Context): Started? {
        val enrolled =
            BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        if (!canBind(Build.VERSION.SDK_INT, enrolled)) return null
        return runCatching { unlockCipher(context) ?: enrollCipher(context) }.onFailure { broken = true }.getOrNull()
    }

    /** How the cipher of a bound prompt that reported success fared. */
    enum class Work {
        /** It did its work, so the lock opens. */
        UNLOCKED,

        /** The result brought no cipher at all: this device's bound prompt does not deliver one. */
        NO_CIPHER,

        /** A cipher came, but it could not do its work. */
        FAILED,
    }

    /**
     * Does the work of the prompt that was started with [started] and reported success.
     * [cipherArrived] says whether its result carried a cipher. The work is done with the very
     * cipher the prompt was started with, so a report of success that carries no cipher, or
     * another one, gets nothing. When the cipher cannot do its work, the marker and the key are
     * dropped, so that the next bound prompt makes them anew; [giveUp] is then for [DeviceUnlock].
     */
    fun finished(
        context: Context,
        cipherArrived: Boolean,
        started: Started,
    ): Work {
        val done =
            if (!cipherArrived) {
                false
            } else {
                runCatching { if (started.unlocking) opens(started.cipher, context) else renews(started.cipher, context) }
                    .getOrDefault(false)
            }
        if (!done) reset(context)
        return outcome(cipherArrived, done)
    }

    /** A bound prompt's verdict from what its result brought and what the cipher then managed. */
    internal fun outcome(
        cipherArrived: Boolean,
        workDone: Boolean,
    ): Work =
        when {
            !cipherArrived -> Work.NO_CIPHER
            workDone -> Work.UNLOCKED
            else -> Work.FAILED
        }

    /**
     * Binding has failed on this device: forgets the key and its marker, and leaves the ordinary
     * prompt in charge until the app restarts, or for good when [forGood]: a cause that will not
     * mend itself (a bound prompt that will not start, one that brings no cipher, a phone with no
     * reader), recorded so that the next launch does not fail the same way again.
     */
    fun giveUp(
        context: Context,
        forGood: Boolean,
    ) {
        reset(context)
        broken = true
        if (forGood) preferences(context).edit().putBoolean(KEY_GIVEN_UP, true).commit()
    }

    /** The lock was turned off: whatever was given up is forgotten, so turning it on tries the bound prompt again. */
    fun startOver(context: Context) {
        // Most launches have nothing to forget, the lock being off: the key store is left alone then.
        val preferences = preferences(context)
        if (broken || preferences.contains(KEY_GIVEN_UP) || preferences.contains(KEY_MARKER)) {
            reset(context)
            preferences.edit().remove(KEY_GIVEN_UP).commit()
        }
        broken = false
    }

    /** A cipher set up to open the stored marker, or null when there is none to open or the key no longer does. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun unlockCipher(context: Context): Started? {
        val (_, iv) = readMarker(context) ?: return null
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        return try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            Started(cipher, unlocking = true)
        } catch (_: KeyPermanentlyInvalidatedException) {
            null
        }
    }

    /** A new key and a cipher to encrypt a new marker with. What was there is dropped first. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun enrollCipher(context: Context): Started {
        reset(context)
        val key =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply { init(spec()) }.generateKey()
        return Started(Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }, unlocking = false)
    }

    /** The key is released only by the user's authentication, each time, by a Class 3 biometric or the device credential. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun spec(): KeyGenParameterSpec =
        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            .build()

    /** True when [cipher], which the prompt released, decrypts the stored marker to what this app wrote. */
    private fun opens(
        cipher: Cipher,
        context: Context,
    ): Boolean {
        val (ciphertext, _) = readMarker(context) ?: return false
        return cipher.doFinal(ciphertext) contentEquals MARKER
    }

    /** Encrypts a new marker with [cipher], which the prompt released, and keeps it. */
    private fun renews(
        cipher: Cipher,
        context: Context,
    ): Boolean {
        val iv = cipher.iv ?: return false
        val ciphertext = cipher.doFinal(MARKER)
        return preferences(context).edit().putString(KEY_MARKER, encode(ciphertext)).putString(KEY_IV, encode(iv)).commit()
    }

    /** The stored marker: its ciphertext, and the IV it was encrypted with. */
    private fun readMarker(context: Context): Pair<ByteArray, ByteArray>? {
        val preferences = preferences(context)
        val ciphertext = preferences.getString(KEY_MARKER, null)?.let(::decode) ?: return null
        val iv = preferences.getString(KEY_IV, null)?.let(::decode) ?: return null
        return ciphertext to iv
    }

    /**
     * Whether binding has been given up on this device, in this or an earlier run. A recorded
     * giving-up is remembered in [broken], so the settings are read once per run and not at every
     * unlock. Android 9 and 10 never read them: [begin] answers null before asking.
     */
    private fun toBeBound(context: Context): Boolean {
        if (broken) return false
        if (preferences(context).getBoolean(KEY_GIVEN_UP, false)) {
            broken = true
            return false
        }
        return true
    }

    /** Forgets the marker and the key, so that the next bound prompt makes both anew. What was given up stays given up. */
    private fun reset(context: Context) {
        preferences(context).edit().remove(KEY_MARKER).remove(KEY_IV).apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { keyStore().deleteEntry(ALIAS) }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun preferences(context: Context): SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** The bytes [text] keeps, or null when it is not something [encode] wrote. */
    internal fun decode(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text) }.getOrNull()
}
