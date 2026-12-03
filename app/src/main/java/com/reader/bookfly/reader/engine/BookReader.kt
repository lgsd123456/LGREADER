package com.reader.bookfly.reader.engine

import com.reader.bookfly.data.model.TocEntry

/**
 * Common interface for all book format readers.
 */
interface BookReader {
    /** Open the book from the given URI string */
    suspend fun open(uri: String)

    /** Get total number of pages/sections */
    fun getPageCount(): Int

    /** Get text content for a specific page */
    suspend fun getPageContent(page: Int): String

    /** Get table of contents */
    fun getTableOfContents(): List<TocEntry>

    /** Get book title */
    fun getTitle(): String

    /** Get book author */
    fun getAuthor(): String

    /** Close and release resources */
    fun close()
}
