package com.io.iot.robot.base.data.local

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class FolderPhotoFiles(
    private val folder: File,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PhotoFiles {
    override suspend fun names(): Set<String> = withContext(dispatcher) { folder.list().orEmpty().toSet() }

    override suspend fun write(
        name: String,
        bytes: ByteArray,
    ) = withContext(dispatcher) {
        if (!folder.isDirectory && !folder.mkdirs()) {
            throw IOException("cannot create the folder")
        }
        val temporary = File(folder, "$name.tmp")
        try {
            FileOutputStream(temporary).use {
                it.write(bytes)
                // 名前を変えた後に電源が切れても、中身のないファイルを残さない
                it.fd.sync()
            }
            if (!temporary.renameTo(File(folder, name))) {
                throw IOException("cannot rename the file")
            }
        } catch (error: IOException) {
            temporary.delete()
            throw error
        }
    }

    override suspend fun read(name: String): ByteArray? =
        withContext(dispatcher) { File(folder, name).takeIf { it.isFile }?.readBytes() }

    override suspend fun delete(name: String) =
        withContext(dispatcher) {
            val file = File(folder, name)
            if (!file.delete() && file.exists()) {
                throw IOException("cannot delete the file")
            }
        }
}
