package app.pubky.session

import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * AES-256-GCM keys generated in the Android Keystore, which never hands out their bytes. No user authentication, no
 * unlocked-device requirement and no StrongBox: `android/README.md` ("Session storage") says why.
 */
internal class AndroidKeystoreKeys : KeySource {
    override fun load(name: String): SecretKey? {
        val keystore = open()
        keystore.secretKey(name)?.let { return it }
        // From Android 12 on, null means the Keystore answered "no such key". Before that, a lookup the service did not
        // answer is null too. Deleting a name that never exists changes nothing, but throws when there is no answer.
        //
        // All three calls use this one KeyStore instance on purpose. In Android 9, 10 and 11 an instance keeps the one
        // connection (binder) it got from load(), and a connection whose service died never works again. So a probe that
        // succeeds proves the service had not died at the first lookup either, and that first null was its answer: a
        // crash or restart of the service, at any point here, cannot make an existing key look lost. A new instance per
        // call would lose that proof.
        //
        // What remains: a failure that leaves the connection working, hitting both lookups but not the probe between
        // them. Even then nothing is deleted, so a later read can still find the key.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return null
        keystore.deleteEntry(PROBE)
        return keystore.secretKey(name)
    }

    override fun create(name: String): SecretKey {
        val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    override fun delete(name: String) = open().deleteEntry(name)

    override fun deleteAll(prefix: String) {
        val keystore = open()
        keystore.aliases().toList().filter { it.startsWith(prefix) }.forEach(keystore::deleteEntry)
    }

    override fun describe(error: Throwable): KeyError = KeyError(
        // From Android 12 on, Cipher.init also throws this for a key that no longer exists.
        invalidated = error is KeyPermanentlyInvalidatedException,
        code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && error is KeyStoreException) {
            error.numericErrorCode
        } else {
            null
        },
    )

    private fun open(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun KeyStore.secretKey(name: String): SecretKey? = getKey(name, null) as SecretKey?

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val PROBE = "app.pubky.no-such-key"
    }
}
