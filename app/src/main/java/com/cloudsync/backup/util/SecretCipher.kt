package com.cloudsync.backup.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive remote credentials (passwords, SSH private keys, S3 secret keys) at rest
 * using an Android Keystore hardware/OS-backed AES-256-GCM key.
 *
 * Ciphertexts carry the [PREFIX] header (`enc:v1:`). Any legacy plaintext value from an older
 * database version (without the prefix) is returned as-is by [decrypt] and transparently
 * upgraded to ciphertext on the next write or startup migration.
 */
object SecretCipher {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "cloudsync_credentials_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    const val PREFIX = "enc:v1:"

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    fun isEncrypted(value: String): Boolean = value.isEmpty() || value.startsWith(PREFIX)

    fun encrypt(plain: String): String {
        if (plain.isEmpty() || plain.startsWith(PREFIX)) return plain
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            // Fallback only on broken OEM Keystore implementations so user input isn't lost.
            plain
        }
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty() || !stored.startsWith(PREFIX)) return stored
        return try {
            val combined = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return ""
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherBytes = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}

fun RemoteConnectionEntity.encryptedForDb(): RemoteConnectionEntity = copy(
    password = SecretCipher.encrypt(password),
    privateKey = SecretCipher.encrypt(privateKey),
    privateKeyPassphrase = SecretCipher.encrypt(privateKeyPassphrase),
    webdavPassword = SecretCipher.encrypt(webdavPassword),
    s3SecretKey = SecretCipher.encrypt(s3SecretKey)
)

fun RemoteConnectionEntity.decryptedFromDb(): RemoteConnectionEntity = copy(
    password = SecretCipher.decrypt(password),
    privateKey = SecretCipher.decrypt(privateKey),
    privateKeyPassphrase = SecretCipher.decrypt(privateKeyPassphrase),
    webdavPassword = SecretCipher.decrypt(webdavPassword),
    s3SecretKey = SecretCipher.decrypt(s3SecretKey)
)

fun RemoteConnectionEntity.hasUnencryptedSecrets(): Boolean =
    !SecretCipher.isEncrypted(password) ||
        !SecretCipher.isEncrypted(privateKey) ||
        !SecretCipher.isEncrypted(privateKeyPassphrase) ||
        !SecretCipher.isEncrypted(webdavPassword) ||
        !SecretCipher.isEncrypted(s3SecretKey)
