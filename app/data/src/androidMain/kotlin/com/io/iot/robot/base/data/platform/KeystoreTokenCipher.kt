package com.io.iot.robot.base.data.platform

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.io.iot.robot.base.data.local.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 鍵を Android Keystore に置く。先頭の12バイトは、暗号化のたびに変わる初期値。 */
class KeystoreTokenCipher : TokenCipher {
    override suspend fun encrypt(plain: ByteArray): ByteArray =
        withContext(Dispatchers.IO) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, savedKey() ?: createKey())
            cipher.iv + cipher.doFinal(plain)
        }

    override suspend fun decrypt(encrypted: ByteArray): ByteArray =
        withContext(Dispatchers.IO) {
            val key = checkNotNull(savedKey()) { "no key" }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, encrypted, 0, IV_BYTES))
            cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
        }

    private fun savedKey(): SecretKey? =
        KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    private fun createKey(): SecretKey =
        KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(KEY_BITS)
                        .build(),
                )
            }.generateKey()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "robot-base-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
        const val IV_BYTES = 12
    }
}
