package com.io.iot.robot.base.domain.robot

/** 要求が通らなかった理由。本体のエラーコードと、アプリ側で起きるもの。 */
enum class RobotError {
    INVALID_REQUEST,
    UNAUTHORIZED,
    PAIRING_CLOSED,
    PAIRING_FAILED,
    NOT_CONTROLLER,
    CONTROL_BUSY,
    INVALID_STATE,
    REVISION_CONFLICT,
    SAFETY_NOT_OK,
    REASON_REMAINS,
    ROUTE_INCOMPLETE,
    BATTERY_LOW,
    ACTION_INVALID,
    BUILTIN_READONLY,
    ACTION_LIMIT,
    ACTIONS_TOO_LARGE,
    ACTION_IN_USE,
    NOT_FOUND,
    BACKEND_UNAVAILABLE,

    // ここから下は、本体から届かない
    NOT_CONNECTED,
    NO_RESPONSE,
    ADDRESS_NOT_ALLOWED,
    PROTOCOL_MISMATCH,
    INVALID_QR,
    ROBOT_MISMATCH,
    SECRET_UNREADABLE,
    NOT_SUPPORTED,

    /** OS が、ローカルネットワークの許可がないことを示した。推測では使わない。 */
    NETWORK_DENIED,

    /** この端末の保存に失敗した。 */
    STORAGE_FAILED,
    UNKNOWN,
}

/** 文には理由の名前だけを入れる。通信の内容を入れると、秘密の値がログに出うる。 */
class RobotException(
    val error: RobotError,
) : Exception(error.name)

fun <T> robotFailure(error: RobotError): Result<T> = Result.failure(RobotException(error))

val Result<*>.robotError: RobotError?
    get() = exceptionOrNull()?.let { (it as? RobotException)?.error ?: RobotError.UNKNOWN }
