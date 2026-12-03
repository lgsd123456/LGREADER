package com.reader.bookfly.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.reader.bookfly.data.model.BookFormat
import java.io.File
import java.security.MessageDigest

object FileUtils {

    data class FileInfo(
        val name: String,
        val size: Long,
        val format: BookFormat,
        val lastModified: Long = 0L
    )

    fun getFileInfo(context: Context, uri: Uri): FileInfo {
        var name = "Unknown"
        var size = 0L
        var lastModified = 0L

        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: "Unknown"
                    if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
                    if (modifiedIndex >= 0) lastModified = cursor.getLong(modifiedIndex)
                }
            }
        } catch (_: SecurityException) {
            // Old ACTION_GET_CONTENT imports and some ACTION_VIEW URIs may not allow metadata queries.
        }

        if (name == "Unknown") {
            name = uri.lastPathSegment
                ?.substringAfterLast("/")
                ?.takeIf { it.isNotBlank() }
                ?: "Unknown"
        }

        if (size == 0L && uri.scheme == "file") {
            val file = File(uri.path.orEmpty())
            if (file.exists()) {
                size = file.length()
                lastModified = file.lastModified()
            }
        }

        val extension = name.substringAfterLast(".", "").lowercase()
        val format = BookFormat.fromExtension(extension).takeIf { it != BookFormat.UNKNOWN }
            ?: run {
                val mime = try { context.contentResolver.getType(uri) } catch (_: SecurityException) { null }
                mime?.let { BookFormat.fromMimeType(it) } ?: BookFormat.UNKNOWN
            }

        return FileInfo(name, size, format, lastModified)
    }

    fun getParsedBookCacheDir(context: Context, uri: Uri, prefix: String): File {
        val fileInfo = getFileInfo(context, uri)
        val keySource = listOf(uri.toString(), fileInfo.size, fileInfo.lastModified)
            .joinToString(separator = "|")
        val key = sha256(keySource).take(24)
        return File(File(context.cacheDir, "parsed_books"), "${prefix}_$key")
    }

    fun copyBookToLocalStorage(context: Context, uri: Uri, fileInfo: FileInfo): String {
        if (uri.scheme == "file") return uri.toString()

        val booksDir = File(context.filesDir, "books")
        booksDir.mkdirs()

        val extension = fileInfo.name.substringAfterLast(".", "").lowercase()
        val keySource = listOf(uri.toString(), fileInfo.size, fileInfo.lastModified)
            .joinToString(separator = "|")
        val fileName = buildString {
            append(sha256(keySource).take(24))
            if (extension.isNotBlank()) {
                append(".")
                append(extension)
            }
        }
        val target = File(booksDir, fileName)

        if (!target.exists() || (fileInfo.size > 0 && target.length() != fileInfo.size)) {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }

        return Uri.fromFile(target).toString()
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            else -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    val supportedExtensions = setOf("pdf", "epub", "mobi", "azw3", "txt")

    val supportedMimeTypes = arrayOf("*/*")
}
