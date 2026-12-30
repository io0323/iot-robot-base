package com.io.iot.robot.base.data.local

import kotlinx.cinterop.ExperimentalForeignApi
import okio.IOException
import platform.posix.ENOENT
import platform.posix.F_OK
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.access
import platform.posix.close
import platform.posix.errno
import platform.posix.open

private const val OWNER_ONLY = 0x180 // 0600

/** 使い始めた印。アプリを消すと一緒に消えるので、入れ直したことが分かる。 */
interface FirstLaunchMark {
    /** 確かめられなければ null。「ない」と取り違えると、使っているトークンを消してしまう。 */
    fun exists(): Boolean?

    /** 作れなければ例外を投げる。 */
    fun create()
}

@OptIn(ExperimentalForeignApi::class)
class FirstLaunchMarkFile(
    private val folder: String,
) : FirstLaunchMark {
    private val path = "$folder/started"

    override fun exists(): Boolean? =
        when {
            access(path, F_OK) == 0 -> true
            errno == ENOENT -> false
            else -> null
        }

    override fun create() {
        prepareFolder(folder)
        val file = open(path, O_WRONLY or O_CREAT, OWNER_ONLY)
        if (file < 0) {
            throw IOException("cannot create the mark")
        }
        close(file)
    }
}
