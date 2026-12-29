package com.io.iot.robot.base.domain.pairing

/** QR コードの中身。秘密の値を、文字列に変えたときに出さない。 */
class PairingCode(
    val robotId: String,
    val host: String,
    val port: Int,
    val secret: String,
) {
    override fun toString() = "PairingCode(robotId=$robotId, host=$host, port=$port)"

    companion object {
        private const val PREFIX = "robot-base://pair?"
        private const val MAX_PORT = 65535
        private val HOST = Regex("[A-Za-z0-9.-]{1,253}")

        /** `robot-base://pair?id=…&host=…&port=…&s=…` を読む。形が違えば null。 */
        fun parse(text: String): PairingCode? {
            val query = text.trim().takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX) ?: return null
            val pairs = query.split('&').map { it.substringBefore('=') to decode(it.substringAfter('=', "")) }
            val values = pairs.toMap()
            // 同じ名前が2回あれば、どちらを使うか分からないので読まない
            if (values.size != pairs.size) {
                return null
            }
            val port = values["port"]?.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: return null
            return PairingCode(
                robotId = values["id"]?.takeIf(String::isNotBlank) ?: return null,
                host = values["host"]?.takeIf(HOST::matches) ?: return null,
                port = port,
                secret = values["s"]?.takeIf(String::isNotBlank) ?: return null,
            )
        }

        private fun decode(value: String): String? {
            val bytes = mutableListOf<Byte>()
            var index = 0
            while (index < value.length) {
                when (val char = value[index]) {
                    '%' -> {
                        val code = value.drop(index + 1).take(2)
                        bytes += code.takeIf { it.length == 2 }?.toIntOrNull(radix = 16)?.toByte() ?: return null
                        index += 2
                    }

                    '+' -> {
                        bytes += ' '.code.toByte()
                    }

                    else -> {
                        bytes += char.toString().encodeToByteArray().toList()
                    }
                }
                index++
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
