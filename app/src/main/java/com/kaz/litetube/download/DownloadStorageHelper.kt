package com.kaz.litetube.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

object DownloadStorageHelper {

    data class SavedDownload(
        val contentUri: Uri?,
        val displayName: String,
        val mimeType: String
    )

    private const val SUBFOLDER_NAME = "LiteTube"
    private const val IO_BUFFER_SIZE = 64 * 1024

    @Throws(IOException::class)
    fun saveToDownloads(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String
    ): SavedDownload {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context.applicationContext, sourceFile, displayName, mimeType)
        } else {
            saveViaLegacyExternalStorage(context.applicationContext, sourceFile, displayName, mimeType)
        }
    }

    @Throws(IOException::class)
    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String
    ): SavedDownload {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException("MediaStore.Downloads requires Android 10+")
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER_NAME")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Không thể tạo tệp trong thư mục Downloads/LiteTube")

        try {
            resolver.openOutputStream(itemUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            } ?: throw IOException("Không thể mở luồng ghi tệp tải xuống")

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)
            return SavedDownload(contentUri = itemUri, displayName = displayName, mimeType = mimeType)
        } catch (e: Exception) {
            try { resolver.delete(itemUri, null, null) } catch (_: Exception) {}
            if (e is IOException) throw e
            throw IOException("Lỗi khi lưu tệp tải xuống: ${e.message}", e)
        }
    }

    @Suppress("DEPRECATION")
    @Throws(IOException::class)
    private fun saveViaLegacyExternalStorage(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String
    ): SavedDownload {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(downloadsDir, SUBFOLDER_NAME)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Không thể tạo thư mục ${targetDir.absolutePath}")
        }

        val destFile = resolveUniqueFile(targetDir, displayName)
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(destFile).use { out ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                out.flush()
            }
        }

        MediaScannerConnection.scanFile(
            context,
            arrayOf(destFile.absolutePath),
            arrayOf(mimeType),
            null
        )
        return SavedDownload(contentUri = null, displayName = destFile.name, mimeType = mimeType)
    }

    private fun resolveUniqueFile(dir: File, displayName: String): File {
        var candidate = File(dir, displayName)
        if (!candidate.exists()) return candidate

        val dotIdx = displayName.lastIndexOf('.')
        val base = if (dotIdx > 0) displayName.substring(0, dotIdx) else displayName
        val ext = if (dotIdx > 0) displayName.substring(dotIdx) else ""
        var index = 1
        while (candidate.exists() && index < 1000) {
            candidate = File(dir, "$base ($index)$ext")
            index++
        }
        return candidate
    }
}
