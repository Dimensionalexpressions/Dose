package com.local.dose

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Two keys, both generated inside the Android keystore, neither extractable in any state:
 *
 *  vaultKey   - wraps the key for vault.db: history, notes, reasons. The PHI worth protecting.
 *  activeKey  - wraps the key for active.db: today's reminder state. It has to open at 07:52 with
 *               the app never launched and no fingerprint given, because that is the whole point:
 *               a notification button records "taken" without unlocking anything. Notification
 *               buttons that needed a fingerprint would not get pressed.
 *
 * The trade-off, explicitly: vaultKey is NOT bound to your fingerprint *inside* the keystore. The
 * fingerprint/PIN gate is enforced by the app before it asks the keystore to unwrap. Keystore-level
 * binding is stronger against a rooted device sitting unlocked, but it also means a re-enrolled
 * finger, a wet thumb at 07:00, or a keystore quirk can make your own history permanently
 * unreadable. It is a ~20 line change if you want it; the failure mode is the argument against it.
 *
 * Both databases also sit under File-Based Encryption on GrapheneOS, where locking the phone
 * removes the file keys from memory - so nothing here is readable while the screen is locked,
 * whatever the app does. allowBackup=false and no INTERNET permission close the two exits.
 */
object Keys {
    private const val TAG = "dose.keys"
    private const val KS = "AndroidKeyStore"
    private const val VAULT_ALIAS = "dose.vault.v1"
    private const val ACTIVE_ALIAS = "dose.active.v1"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    fun vaultKey(c: Context): ByteArray = keyFor(c, VAULT_ALIAS, "vault.key")
    fun activeKey(c: Context): ByteArray = keyFor(c, ACTIVE_ALIAS, "active.key")

    /** AES-256-GCM, iv prefixed. The iv is not secret; GCM needs it to be unique, and the
     *  keystore generates it (randomized encryption is on by default for keystore keys). */
    private fun wrap(alias: String, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, obtain(alias))
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun unwrap(alias: String, blob: ByteArray): ByteArray {
        require(blob.size > IV_LEN) { "wrapped key truncated" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            obtain(alias),
            GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_LEN)),
        )
        return cipher.doFinal(blob.copyOfRange(IV_LEN, blob.size))
    }

    /**
     * The keystore entry for [alias], made on first use. Looking before making matters as much as the
     * making does: an entry that already exists is reused, which is the only reason an update to this app
     * can still open the database the previous version wrote.
     */
    private fun obtain(alias: String): SecretKey {
        val ks = KeyStore.getInstance(KS).apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return generate(alias)
    }

    /**
     * The decision from [generate], moved out so it can be tested: for each attempt, in order, whether it
     * asks the keystore for the StrongBox chip.
     *
     * This is the shape [KeyGenPlanTest] exists to hold. Measured 2026-11-28 on a device with no chip: the
     * app died at process start, twice, `StrongBoxUnavailableException` out of `DoseApp.onCreate`
     * (`.dose-evidence/2026-11-28-emulator/strongbox-crash.log`). The two attempts used to be the same
     * request twice, so the fallback the comment promised never ran and Dose could only ever start on
     * hardware with the chip. On a Pixel — the only hardware this app is aimed at — the first attempt
     * succeeds, so nothing about the key on his phone changes.
     */
    internal fun keyGenAttempts(strongBoxSdk: Boolean): List<Boolean> =
        if (strongBoxSdk) listOf(true, false) else listOf(false)

    /**
     * One key request, freshly built. A builder per attempt *is* the fix: setting the StrongBox flag marks
     * the builder, so a second request built from the first one silently asks for the chip as well.
     *
     * Null when this device refuses the chip request outright — a vendor keystore that throws while the
     * request is being assembled rather than while the key is being made. That attempt is then skipped
     * rather than being quietly passed off as the strong one.
     */
    private fun specFor(alias: String, strongBox: Boolean): KeyGenParameterSpec? {
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        val flagged = if (!strongBox) {
            builder
        } else if (Build.VERSION.SDK_INT >= 28) {
            // The version check sits here, round the call itself, not only in the plan above: this is a
            // method that did not exist before Android 9, and a caller that asks for the chip on Android 8
            // should get nothing rather than a NoSuchMethodError. Lint's NewApi check asks for exactly
            // that shape - it read the old code's `if (SDK_INT >= 28)` and let the call through, and went
            // red the moment the check moved into a function it could not see into.
            runCatching { builder.apply { setIsStrongBoxBacked(true) } }.getOrNull()
        } else {
            null
        }
        return flagged?.build()
    }

    private fun generate(alias: String): SecretKey {
        // StrongBox arrived in Android 9. Asking an Android 8 keystore for it is a NoSuchMethodError,
        // which runCatching would swallow - so the version is checked rather than guessed at from an
        // exception. The key this protects is not medical-grade secrecy, but a swallowed error here would
        // mean "your keys are in the secure chip" being silently untrue.
        //
        // No rollback-resistance flag: it is not public API, and it would not buy much anyway - the
        // wrapped key sits in the app's own storage, which is deleted on uninstall, and the ciphertext is
        // useless without this file.
        var last: Throwable? = null
        var chipWasRefused = false
        for (strongBox in keyGenAttempts(strongBoxSdk = Build.VERSION.SDK_INT >= 28)) {
            val spec = specFor(alias, strongBox)
            if (spec == null) {
                chipWasRefused = true
                continue
            }
            try {
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KS)
                kg.init(spec)
                if (!strongBox && chipWasRefused) {
                    Log.w(TAG, "$alias: StrongBox was asked for first and refused, so this key lives in " +
                        "the ordinary keystore rather than the chip. That is the only option on hardware " +
                        "without one; anywhere else it is a surprise worth reading about.")
                }
                return kg.generateKey()
            } catch (t: Throwable) {
                last = t
                if (strongBox) chipWasRefused = true
            }
        }
        throw IllegalStateException("could not create keystore key $alias", last)
    }

    /**
     * Forgets both wrapping keys, used only by [Wipe]. The databases they open are being deleted in
     * the same breath, and a keystore entry left behind after its database is gone is a name in the
     * keystore pointing at nothing - the next install would otherwise find it and try to unwrap a key
     * file that no longer exists.
     */
    fun forget() {
        val ks = KeyStore.getInstance(KS)
        ks.load(null)
        listOf(VAULT_ALIAS, ACTIVE_ALIAS).forEach { alias ->
            runCatching { ks.deleteEntry(alias) }
                .onFailure { Log.w(TAG, "keystore entry $alias survived: ${it.message}") }
        }
    }

    private fun keyFor(c: Context, alias: String, fileName: String): ByteArray {
        val file = File(c.noBackupFilesDir, fileName)
        if (file.exists()) {
            runCatching { return unwrap(alias, file.readBytes()) }
                .onFailure { Log.w(TAG, "${file.name}: unwrapping failed (${it.message})") }
            // Falling through regenerates a key, which cannot open the old database. That is
            // reported through App.dbError rather than silently starting a fresh empty history.
            App.dbError = "${file.name} could not be unlocked by the keystore. " +
                "A new key was created; the old database is still on disk but unreadable."
        }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        file.parentFile?.mkdirs()
        file.writeBytes(wrap(alias, fresh))
        return fresh
    }
}
