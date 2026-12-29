package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** トークンの暗号化。鍵は OS が持ち、取り出せないものを使う。 */
interface TokenCipher {
    suspend fun encrypt(plain: ByteArray): ByteArray

    /** 鍵が消えたか、値が壊れていれば例外を投げる。 */
    suspend fun decrypt(encrypted: ByteArray): ByteArray
}

class EncryptedTokenStore(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : TokenStore {
    override suspend fun load(robotId: String): Result<AccessToken> =
        guarded {
            val encrypted = store.data.first()[key(robotId)]
            if (encrypted == null) {
                robotFailure(RobotError.UNAUTHORIZED)
            } else {
                Result.success(AccessToken(cipher.decrypt(encrypted).decodeToString()))
            }
        }

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ): Result<Unit> =
        guarded { Result.success(cipher.encrypt(token.value.encodeToByteArray())) }
            .fold(
                onSuccess = { encrypted -> store.change { it[key(robotId)] = encrypted } },
                onFailure = { Result.failure(it) },
            )

    override suspend fun remove(robotId: String): Result<Unit> = store.change { it -= key(robotId) }

    private fun key(robotId: String) = byteArrayPreferencesKey("token.$robotId")

    /** 原因の例外は渡さない。文に中身が入りうる。 */
    private suspend fun <T> guarded(block: suspend () -> Result<T>): Result<T> =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            robotFailure(RobotError.SECRET_UNREADABLE)
        }
}
