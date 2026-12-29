package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotException
import com.io.iot.robot.base.domain.robot.robotFailure

/** 接続先。address は、判定の済んだ IPv4 アドレス。 */
data class Endpoint(
    val address: String,
    val port: Int,
)

/** ホスト名を IPv4 アドレスに変える。見つからなければ空。 */
fun interface HostResolver {
    suspend fun resolve(host: String): List<String>
}

/**
 * 接続先を、家庭内のアドレスに限る。
 *
 * 判定した後にもう一度名前を引くと、別のアドレスへ変わりうるので、判定したアドレスそのものへ接続する。
 */
class Endpoints(
    private val resolver: HostResolver,
    private val homeAddress: HomeAddress,
) {
    suspend fun find(
        host: String,
        port: Int,
    ): Result<Endpoint> {
        val addresses =
            try {
                if (LITERAL.matches(host)) listOf(host) else resolver.resolve(host)
            } catch (error: RobotException) {
                return Result.failure(error)
            }
        return when {
            addresses.isEmpty() -> robotFailure(RobotError.NOT_CONNECTED)

            // 家の外のアドレスが混ざる名前は、どれも信用しない
            !addresses.all(homeAddress::isAllowed) -> robotFailure(RobotError.ADDRESS_NOT_ALLOWED)

            else -> Result.success(Endpoint(addresses.first(), port))
        }
    }

    private companion object {
        val LITERAL = Regex("[0-9.]+")
    }
}
