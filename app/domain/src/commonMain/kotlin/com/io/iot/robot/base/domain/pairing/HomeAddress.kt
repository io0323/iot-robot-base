package com.io.iot.robot.base.domain.pairing

/**
 * 接続してよい、家庭内の IPv4 アドレスかを判定する。
 *
 * 通信は暗号化していないので、家の外へトークンを送らない。
 */
class HomeAddress(
    private val allowDevelopment: Boolean,
) {
    fun isAllowed(address: String): Boolean {
        val parts = address.split('.').map { part -> part.takeIf(DECIMAL::matches)?.toInt() ?: return false }
        if (parts.size != 4 || parts.any { it > 255 }) {
            return false
        }
        val (a, b) = parts
        return when {
            a == 127 || parts == EMULATOR_HOST -> allowDevelopment
            a == 10 -> true
            a == 172 -> b in 16..31
            a == 192 -> b == 168
            a == 169 -> b == 254
            else -> false
        }
    }

    private companion object {
        // 0 で始まる書き方は、8進数と読む実装があり、別のアドレスになりうる
        val DECIMAL = Regex("0|[1-9][0-9]{0,2}")

        /** Android のエミュレーターから見た開発機。10.0.0.0/8 の中だが、開発用にだけ許す。 */
        val EMULATOR_HOST = listOf(10, 0, 2, 2)
    }
}
