package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.data.remote.toByteArray
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.IOException
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.dataWithContentsOfFile
import platform.posix.ENOENT
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.fsync
import platform.posix.open
import platform.posix.rename
import platform.posix.unlink
import platform.posix.write

private const val OWNER_ONLY = 0x180 // 0600

/** 写真のファイル。ロック中は読めず、バックアップの対象にもならない。 */
@OptIn(ExperimentalForeignApi::class)
class ProtectedPhotoFiles(
    private val folder: String,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PhotoFiles {
    override suspend fun names(): Set<String> =
        withContext(dispatcher) {
            NSFileManager.defaultManager
                .contentsOfDirectoryAtPath(folder, error = null)
                .orEmpty()
                .mapTo(mutableSetOf()) { it.toString() }
        }

    override suspend fun write(
        name: String,
        bytes: ByteArray,
    ) = withContext(dispatcher) {
        prepareFolder(folder)
        val temporary = "$folder/$name.tmp"
        try {
            writeAll(temporary, bytes)
            if (rename(temporary, "$folder/$name") != 0) {
                throw IOException("cannot rename the file")
            }
        } catch (error: IOException) {
            unlink(temporary)
            throw error
        }
    }

    private fun writeAll(
        path: String,
        bytes: ByteArray,
    ) {
        val file = open(path, O_WRONLY or O_CREAT or O_TRUNC, OWNER_ONLY)
        if (file < 0) {
            throw IOException("cannot create the file")
        }
        try {
            bytes.usePinned { pinned ->
                var written = 0
                while (written < bytes.size) {
                    val count = write(file, pinned.addressOf(written), (bytes.size - written).convert())
                    if (count <= 0) {
                        throw IOException("cannot write the file")
                    }
                    written += count.toInt()
                }
            }
            // 名前を変えた後に電源が切れても、中身のないファイルを残さない
            if (fsync(file) != 0) {
                throw IOException("cannot write the file")
            }
        } finally {
            close(file)
        }
    }

    override suspend fun read(name: String): ByteArray? =
        withContext(dispatcher) {
            val path = "$folder/$name"
            val data = NSData.dataWithContentsOfFile(path)
            // ロック中などで読めないだけのものを、「ない」と扱うと、記録が消える
            if (data == null && NSFileManager.defaultManager.fileExistsAtPath(path)) {
                throw IOException("cannot read the file")
            }
            data?.toByteArray()
        }

    override suspend fun delete(name: String) =
        withContext(dispatcher) {
            if (unlink("$folder/$name") != 0 && errno != ENOENT) {
                throw IOException("cannot delete the file")
            }
        }
}
