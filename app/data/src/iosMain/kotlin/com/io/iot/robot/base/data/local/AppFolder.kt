package com.io.iot.robot.base.data.local

import kotlinx.cinterop.ExperimentalForeignApi
import okio.IOException
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

/** アプリだけが使う場所。アプリを消すと、一緒に消える。 */
fun appFolder(): String {
    val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
    return "${support.first()}/robot-base"
}

/**
 * フォルダーを作り、バックアップから外し、ロック中は読めなくする。
 *
 * 後から作るファイルにも、フォルダーの保護が付く。どれかができなければ、例外を投げる。
 */
@OptIn(ExperimentalForeignApi::class)
internal fun prepareFolder(path: String) {
    val manager = NSFileManager.defaultManager
    val protection = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionComplete)
    val ready =
        manager.createDirectoryAtPath(
            path,
            withIntermediateDirectories = true,
            attributes = protection,
            error = null,
        ) &&
            manager.setAttributes(protection, ofItemAtPath = path, error = null) &&
            NSURL
                .fileURLWithPath(path, isDirectory = true)
                .setResourceValue(NSNumber(bool = true), forKey = NSURLIsExcludedFromBackupKey, error = null)
    if (!ready) {
        throw IOException("cannot prepare the folder")
    }
}
