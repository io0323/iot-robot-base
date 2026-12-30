package com.io.iot.robot.base.data.local

/**
 * 写真のファイル。
 *
 * ほかのアプリから見えず、バックアップの対象にもならない場所に置く。どれも、失敗したら例外を投げる。
 */
interface PhotoFiles {
    suspend fun names(): Set<String>

    /** 書き終えるまで、この名前では見えないようにする。 */
    suspend fun write(
        name: String,
        bytes: ByteArray,
    )

    /** なければ null。 */
    suspend fun read(name: String): ByteArray?

    /** なくてもよい。 */
    suspend fun delete(name: String)
}
