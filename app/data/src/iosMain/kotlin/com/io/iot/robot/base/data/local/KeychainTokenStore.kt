package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * トークンを Keychain に置く。
 *
 * Keychain の値は、アプリを消しても残りうる。印がなければ、残っている値を消してから使い始める。
 */
class KeychainTokenStore(
    private val keychain: Keychain,
    private val mark: FirstLaunchMark,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TokenStore {
    private val lock = Mutex()
    private var started = false

    /** 起動したら呼ぶ。前に入れていたときの値を、登録するまで残しておかない。消せなければ、使う前にもう一度消す。 */
    suspend fun removeLeftovers(): Result<Unit> = guarded(RobotError.STORAGE_FAILED) { Result.success(Unit) }

    override suspend fun load(robotId: String): Result<AccessToken> =
        guarded(RobotError.SECRET_UNREADABLE) {
            keychain.read(robotId)?.let { Result.success(AccessToken(it)) } ?: robotFailure(RobotError.UNAUTHORIZED)
        }

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ): Result<Unit> = guarded(RobotError.STORAGE_FAILED) { Result.success(keychain.write(robotId, token.value)) }

    override suspend fun remove(robotId: String): Result<Unit> =
        guarded(RobotError.STORAGE_FAILED) { Result.success(keychain.delete(robotId)) }

    /** 印を確かめられないときは消さず、次に確かめる。残っている値を消せるまで、読み書きしない。印を先に作ると、消せなかった値を使ってしまう。 */
    private fun start() {
        if (started) {
            return
        }
        val marked = mark.exists() ?: return
        if (!marked) {
            keychain.deleteAll()
            mark.create()
        }
        started = true
    }

    /** 原因の例外は渡さない。文に中身が入りうる。 */
    private suspend fun <T> guarded(
        error: RobotError,
        block: () -> Result<T>,
    ): Result<T> =
        withContext(dispatcher) {
            lock.withLock {
                try {
                    start()
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    robotFailure(error)
                }
            }
        }
}
