package com.reader.bookfly.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class BookFormat {
    PDF, EPUB, MOBI, AZW3, TXT, UNKNOWN;

    companion object {
        fun fromExtension(ext: String): BookFormat = when (ext.lowercase()) {
            "pdf" -> PDF
            "epub" -> EPUB
            "mobi" -> MOBI
            "azw3" -> AZW3
            "txt" -> TXT
            else -> UNKNOWN
        }

        fun fromMimeType(mime: String): BookFormat = when {
            mime.contains("pdf") -> PDF
            mime.contains("epub") -> EPUB
            mime.contains("mobi") || mime.contains("mobipocket") -> MOBI
            mime.contains("text/plain") -> TXT
            else -> UNKNOWN
        }
    }
}

@Entity(tableName = "books")
data class Book(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val author: String = "Unknown",
    val uri: String,
    val format: BookFormat,
    val coverPath: String? = null,
    val fileSize: Long = 0,
    val totalPages: Int = 0,
    val currentPage: Int = 0,
    val currentChapter: Int = 0,
    /** Fine-grained reading position: scroll ratio (0..1) within current page/chapter */
    val readingOffset: Float = 0f,
    val progress: Float = 0f,
    val lastReadTimestamp: Long = 0,
    val addedTimestamp: Long = System.currentTimeMillis(),
    val isFavorite: Boolean = false
)
