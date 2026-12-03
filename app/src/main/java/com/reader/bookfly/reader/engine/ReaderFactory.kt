package com.reader.bookfly.reader.engine

import com.reader.bookfly.data.model.BookFormat
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ReaderFactory @Inject constructor(
    private val pdfReader: PdfReader,
    private val epubReader: EpubReader,
    private val mobiReader: MobiReader,
    private val txtReader: TxtReader
) {
    fun getReader(format: BookFormat): BookReader {
        return when (format) {
            BookFormat.PDF -> pdfReader
            BookFormat.EPUB -> epubReader
            BookFormat.MOBI -> mobiReader
            BookFormat.AZW3 -> mobiReader // AZW3 uses same MOBI-based parser
            BookFormat.TXT -> txtReader
            BookFormat.UNKNOWN -> txtReader // Fallback to text reader
        }
    }
}
