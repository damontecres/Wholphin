package com.github.damontecres.wholphin.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64

private const val KEY_ALIAS = "Wholphin-Default"
private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val TRANSFORMATION =
    "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

const val ENCRYPTED_PREFIX = "enc$"

/**
 * Gets or creates the [SecretKey] used in [encrypt] and [decrypt]. This key is created via Android's [KeyStore] and is device-specific.
 */
private fun getOrCreateSecretKey(): SecretKey {
    val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
    keyStore.load(null)

    val existingKey = keyStore.getKey(KEY_ALIAS, null)
    if (existingKey != null && existingKey is SecretKey) {
        return existingKey
    }

    val keyGenParameterSpec =
        KeyGenParameterSpec
            .Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

    val keyGenerator =
        KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER,
        )
    keyGenerator.init(keyGenParameterSpec)
    return keyGenerator.generateKey()
}

/**
 * Encrypt a string. Decrypt with [decrypt]
 *
 * The IV is embedded in the string too and it is prefixed with [ENCRYPTED_PREFIX]
 */
fun encrypt(text: String): String {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
    val iv = cipher.iv
    val cipherText = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    return ENCRYPTED_PREFIX + Base64.UrlSafe.encode(iv) + "$" + Base64.UrlSafe.encode(cipherText)
}

/**
 * Decrypt a string. Encrypt with [encrypt]
 *
 * @return the decrypted string or null if it could not be decrypted
 */
fun decrypt(encText: String): String? =
    try {
        val (iv, cipherText) =
            encText
                .removePrefix(ENCRYPTED_PREFIX)
                .split("$")
                .map { Base64.UrlSafe.decode(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val params = GCMParameterSpec(128, iv)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), params)
        cipher.doFinal(cipherText).toString(Charsets.UTF_8)
    } catch (ex: Exception) {
        Timber.e(ex, "Error decrypting")
        null
    }

/**
 * Decrypt the string using [decrypt] only if it starts with the [ENCRYPTED_PREFIX] prefix marking it as an encrypted string.
 */
fun decryptIfNeeded(encText: String): String? = if (encText.startsWith(ENCRYPTED_PREFIX)) decrypt(encText) else encText

/**
 * Encrypt the string using [encrypt] only if it does not start with the [ENCRYPTED_PREFIX] prefix marking it as an encrypted string already.
 */
fun encryptIfNeeded(text: String): String = if (!text.startsWith(ENCRYPTED_PREFIX)) encrypt(text) else text

@Serializable
class EncryptedString private constructor(
    val encrypted: String,
) {
    val decrypted: String? by lazy { decrypt(encrypted) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedString) return false
        if (encrypted != other.encrypted) return false
        return true
    }

    override fun hashCode(): Int = encrypted.hashCode()

    companion object {
        fun of(text: String): EncryptedString = EncryptedString(encryptIfNeeded(text))
    }
}
