package com.shushino.voicediary.data.manager

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer

fun mediaUri(context: Context, path: String): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.provider", File(path))

/** Read-only, seekable plaintext views for the player, image loader and explicit shares. */
class MediaProvider : FileProvider() {
    private val files by lazy { PrivateFiles(requireNotNull(context).applicationContext) }
    private val io by lazy { Handler(HandlerThread("Diary media").apply { start() }.looper) }

    private fun resolve(uri: Uri): File {
        val parts = uri.pathSegments
        require(parts.size == 2 && parts.first() in setOf("photos", "voicenotes"))
        val root = File(requireNotNull(context).filesDir, parts.first()).canonicalFile
        val file = File(root, parts.last()).canonicalFile
        require(file.parentFile == root && !file.name.startsWith(".") && file.isFile)
        return file
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = resolve(uri)
        val supported = listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cols = projection?.filter { it in supported } ?: supported
        return MatrixCursor(cols.toTypedArray()).apply {
            addRow(cols.map { if (it == OpenableColumns.SIZE) files.seekable(file).use { c -> c.size() } else file.name })
        }
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        val channel = files.seekable(resolve(uri))
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = channel.size()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                channel.position(offset)
                val buffer = ByteBuffer.wrap(data, 0, size)
                while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
                buffer.position()
            } catch (e: Exception) {
                throw ErrnoException("read", OsConstants.EIO, e)
            }
            override fun onRelease() = channel.close()
        }
        return try {
            requireNotNull(context).getSystemService(StorageManager::class.java)!!
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, io)
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }
}
