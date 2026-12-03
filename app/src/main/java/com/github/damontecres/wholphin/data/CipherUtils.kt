package com.github.damontecres.wholphin.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64

private const val KEY_ALIAS = "ServerRepository"
private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val TRANSFORMATION =
    "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

const val ENC_TOKEN_PREFIX = "enc$"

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

fun encrypt(text: String): String {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
    val iv = cipher.iv
    val cipherText = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    return ENC_TOKEN_PREFIX + Base64.encode(iv) + "$" + Base64.encode(cipherText)
}

fun decrypt(encText: String): String? =
    try {
        val (iv, cipherText) =
            encText
                .removePrefix(ENC_TOKEN_PREFIX)
                .split("$")
                .map { Base64.decode(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val params = GCMParameterSpec(iv.size * 8, iv)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), params)

        cipher.doFinal(cipherText).toString(Charsets.UTF_8)
    } catch (ex: Exception) {
        Timber.e(ex, "Error decrypting")
        null
    }
