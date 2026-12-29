package com.io.iot.robot.base.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.websocket.WebSockets

/** OS ごとの通信の部品で作る。通信の内容を書き出すログの部品は入れない。 */
expect fun createRobotHttpClient(): HttpClient

internal fun HttpClientConfig<*>.configureForRobot() {
    // 転送先へトークンを送らない
    followRedirects = false
    expectSuccess = false
    install(WebSockets)
}
