package com.kaz.litetube.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

object DownloadStorageHelper {

    data class SavedDownload(
        val contentUri: Uri?,
        val displayName: String,
        val mimeType: String
    )

    private const val SUBFOLDER_NAME = "LiteTube"
    private const val IO_BUFFER_SIZE = 256 * 1024

    fun getAvailableBytes(dir: File): Long {
        return try {
            val probeDir = if (dir.exists()) dir else (dir.parentFile ?: dir)
            StatFs(probeDir.absolutePath).availableBytes
        } catch (_: Exception) {
            -1L
        }
    }

    fun hasEnoughDiskSpace(dir: File, requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        val available = getAvailableBytes(dir)
        if (available < 0L) return true
        return available >= requiredBytes
    }

    @Throws(IOException::class)
    fun saveToDownloads(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        isCancelled: () -> Boolean = { false }
    ): SavedDownload {
        if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() <= 0L) {
            throw IOException("Tệp nguồn tải xuống không hợp lệ hoặc rỗng")
        }
        val safeName = ensureLeafDisplayName(displayName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context.applicationContext, sourceFile, safeName, mimeType, isCancelled)
        } else {
            saveViaLegacyExternalStorage(context.applicationContext, sourceFile, safeName, mimeType, isCancelled)
        }
    }

    @Throws(IOException::class)
    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        isCancelled: () -> Boolean
    ): SavedDownload {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException("MediaStore.Downloads requires Android 10+")
        }
        val expectedLength = sourceFile.length()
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
            var bytesCopied = 0L
            resolver.openOutputStream(itemUri, "w")?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        if (isCancelled()) {
                            throw IOException("Đã hủy lưu tệp tải xuống")
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        bytesCopied += read
                    }
                    out.flush()
                    if (out is FileOutputStream) {
                        try { out.fd.sync() } catch (_: Exception) {}
                    }
                }
            } ?: throw IOException("Không thể mở luồng ghi tệp tải xuống")

            if (bytesCopied != expectedLength) {
                throw IOException("Sao chép tệp tải xuống không đầy đủ ($bytesCopied/$expectedLength)")
            }

            if (isCancelled()) {
                throw IOException("Đã hủy lưu tệp tải xuống")
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)

            val resolvedName = queryActualDisplayName(resolver, itemUri) ?: displayName
            return SavedDownload(contentUri = itemUri, displayName = resolvedName, mimeType = mimeType)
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
        mimeType: String,
        isCancelled: () -> Boolean
    ): SavedDownload {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(downloadsDir, SUBFOLDER_NAME)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Không thể tạo thư mục ${targetDir.absolutePath}")
        }

        val canonicalTargetDir = targetDir.canonicalFile
        val canonicalPrefix = canonicalTargetDir.path + File.separator
        val expectedLength = sourceFile.length()

        val partFile = File(canonicalTargetDir, ".lt_${UUID.randomUUID()}.part")
        if (!partFile.canonicalPath.startsWith(canonicalPrefix)) {
            throw IOException("Đường dẫn tệp tạm không hợp lệ")
        }

        try {
            var bytesCopied = 0L
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(partFile).use { out ->
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        if (isCancelled()) {
                            throw IOException("Đã hủy lưu tệp tải xuống")
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        bytesCopied += read
                    }
                    out.flush()
                    try { out.fd.sync() } catch (_: Exception) {}
                }
            }

            if (bytesCopied != expectedLength) {
                throw IOException("Sao chép tệp tải xuống không đầy đủ ($bytesCopied/$expectedLength)")
            }
            if (isCancelled()) {
                throw IOException("Đã hủy lưu tệp tải xuống")
            }

            var destFile = resolveUniqueFile(canonicalTargetDir, displayName)
            if (!destFile.canonicalPath.startsWith(canonicalPrefix)) {
                throw IOException("Tên tệp đầu ra không hợp lệ")
            }

            if (!partFile.renameTo(destFile)) {
                // Retry once with a fresh unique name in case of concurrent file creation
                destFile = resolveUniqueFile(canonicalTargetDir, displayName)
                if (!destFile.canonicalPath.startsWith(canonicalPrefix) || !partFile.renameTo(destFile)) {
                    throw IOException("Không thể hoàn tất ghi tệp ${destFile.name}")
                }
            }

            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return SavedDownload(contentUri = null, displayName = destFile.name, mimeType = mimeType)
        } catch (e: Exception) {
            try { if (partFile.exists()) partFile.delete() } catch (_: Exception) {}
            if (e is IOException) throw e
            throw IOException("Lỗi khi lưu tệp tải xuống: ${e.message}", e)
        }
    }

    private fun queryActualDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? {
        return try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureLeafDisplayName(rawName: String): String {
        val leaf = rawName
            .replace('/', '_')
            .replace('\\', '_')
            .replace("..", "_")
            .trim()
        return leaf.ifEmpty { "LiteTube_Video.mp4" }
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
