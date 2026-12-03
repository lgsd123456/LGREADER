package com.reader.bookfly.reader.engine

import android.content.Context
import android.net.Uri
import com.reader.bookfly.data.model.TocEntry
import dagger.hilt.android.qualifiers.ApplicationContext
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import javax.inject.Inject

class TxtReader @Inject constructor(
    @ApplicationContext private val context: Context
) : BookReader {

    private var pages: List<String> = emptyList()
    private var fullText: String = ""
    private var title: String = "Unknown"
    private var tocEntries: List<TocEntry> = emptyList()
    /** Character offsets in fullText where each detected chapter starts. */
    private var chapterOffsets: List<Int> = emptyList()
    private val charsPerPage = 2000

    override suspend fun open(uri: String) {
        val bytes = context.contentResolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() } ?: ByteArray(0)
        fullText = decodeText(bytes)

        // Extract title from URI
        title = try {
            val cursor = context.contentResolver.query(Uri.parse(uri), null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex("_display_name")
                    if (nameIndex >= 0) it.getString(nameIndex)?.removeSuffix(".txt") ?: "Unknown"
                    else "Unknown"
                } else "Unknown"
            } ?: "Unknown"
        } catch (_: Exception) {
            "Unknown"
        }

        // Split into pages
        pages = splitIntoPages(fullText)

        // Detect chapters
        detectChapters()
    }

    /**
     * Detect chapter boundaries in the text using common Chinese/English patterns.
     */
    private fun detectChapters() {
        if (fullText.length < 500) {
            tocEntries = emptyList()
            chapterOffsets = emptyList()
            return
        }

        val patterns = listOf(
            // Chinese chapter patterns
            Regex("^\\s*第[零一二三四五六七八九十百千万\\d]+[章节回卷集部篇].*", RegexOption.MULTILINE),
            // "Chapter N" or "CHAPTER N"
            Regex("^\\s*[Cc]hapter\\s+\\d+.*", RegexOption.MULTILINE),
            // "卷X" standalone
            Regex("^\\s*[卷篇部]\\s*[零一二三四五六七八九十百千万\\d]+.*", RegexOption.MULTILINE),
            // Numeric chapter: "1.", "01.", "001."
            Regex("^\\s*\\d{1,4}[.、]\\s*.{1,40}$", RegexOption.MULTILINE),
            // "序章", "楔子", "尾声", "后记", "前言" etc.
            Regex("^\\s*(序[章言]?|楔子|引[子言]|尾声|后记|前言|番外|终章|附录).*", RegexOption.MULTILINE)
        )

        val entries = mutableListOf<Pair<Int, String>>()

        for (pattern in patterns) {
            val matches = pattern.findAll(fullText)
            for (match in matches) {
                val offset = match.range.first
                val titleText = match.value.trim().take(50)
                // Avoid duplicates at the same position
                if (entries.none { kotlin.math.abs(it.first - offset) < 20 }) {
                    entries.add(offset to titleText)
                }
            }
        }

        // Sort by position
        entries.sortBy { it.first }

        // If we found very few chapters but the text is long, try a simpler blank-line heuristic
        if (entries.size < 3 && fullText.length > 20000) {
            // Skip — no reliable chapter detection available
            tocEntries = emptyList()
            chapterOffsets = emptyList()
            return
        }

        // Filter out false positives: chapters should be reasonably spaced
        val filtered = if (entries.size > 3) {
            val avgSpacing = fullText.length.toFloat() / entries.size
            // Remove entries that are too close together (< 1/5 of average)
            val minSpacing = (avgSpacing / 5).toInt().coerceAtLeast(200)
            val result = mutableListOf<Pair<Int, String>>()
            var lastOffset = -minSpacing
            for (entry in entries) {
                if (entry.first - lastOffset >= minSpacing) {
                    result.add(entry)
                    lastOffset = entry.first
                }
            }
            result
        } else {
            entries
        }

        if (filtered.isEmpty()) {
            tocEntries = emptyList()
            chapterOffsets = emptyList()
            return
        }

        // Convert offsets to virtual page indices
        chapterOffsets = filtered.map { it.first }
        tocEntries = filtered.mapIndexed { idx, (offset, titleText) ->
            // Compute a virtual page index from the character offset
            val pageIndex = offset / charsPerPage.coerceAtLeast(1)
            TocEntry(title = titleText, pageIndex = pageIndex, level = 0)
        }
    }

    /** Get the character offset for a detected chapter by its TOC index. */
    fun getChapterCharOffset(tocIndex: Int): Int {
        return chapterOffsets.getOrElse(tocIndex) { 0 }
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""

        return when {
            bytes.startsWith(0xEF, 0xBB, 0xBF) -> bytes.decodeRange(3, Charsets.UTF_8)
            bytes.startsWith(0xFF, 0xFE) -> bytes.decodeRange(2, Charsets.UTF_16LE)
            bytes.startsWith(0xFE, 0xFF) -> bytes.decodeRange(2, Charsets.UTF_16BE)
            isValidUtf8(bytes) -> bytes.toString(Charsets.UTF_8)
            else -> bytes.toString(Charset.forName("GBK"))
        }.normalizeLineEndings()
    }

    private fun ByteArray.startsWith(vararg prefix: Int): Boolean {
        if (size < prefix.size) return false
        return prefix.indices.all { (this[it].toInt() and 0xFF) == prefix[it] }
    }

    private fun ByteArray.decodeRange(offset: Int, charset: Charset): String {
        return copyOfRange(offset, size).toString(charset)
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: CharacterCodingException) {
            false
        }
    }

    private fun String.normalizeLineEndings(): String {
        return replace("\r\n", "\n").replace('\r', '\n')
    }

    private fun splitIntoPages(text: String): List<String> {
        if (text.isEmpty()) return listOf("")
        val result = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = (start + charsPerPage).coerceAtMost(text.length)
            // Try to break at a paragraph or sentence boundary
            if (end < text.length) {
                end = findPageBreak(text, start, end)
            }
            end = avoidSurrogateSplit(text, start, end)
            result.add(text.substring(start, end).trim())
            start = end
        }
        return result.ifEmpty { listOf("") }
    }

    private fun findPageBreak(text: String, start: Int, proposedEnd: Int): Int {
        val minBreak = start + charsPerPage / 2
        val paragraphBreak = text.lastIndexOf("\n\n", proposedEnd)
        if (paragraphBreak > minBreak) return paragraphBreak + 2

        val sentenceBreak = listOf("。", "！", "？", ".", "!", "?")
            .map { text.lastIndexOf(it, proposedEnd) }
            .maxOrNull() ?: -1
        if (sentenceBreak > minBreak) return sentenceBreak + 1

        val lineBreak = text.lastIndexOf("\n", proposedEnd)
        if (lineBreak > minBreak) return lineBreak + 1

        return proposedEnd
    }

    private fun avoidSurrogateSplit(text: String, start: Int, end: Int): Int {
        if (end <= start || end >= text.length) return end
        return when {
            Character.isLowSurrogate(text[end]) -> (end - 1).coerceAtLeast(start + 1)
            Character.isHighSurrogate(text[end - 1]) -> (end - 1).coerceAtLeast(start + 1)
            else -> end
        }
    }

    override fun getPageCount(): Int = pages.size

    override suspend fun getPageContent(page: Int): String {
        return fullText
    }

    override fun getTableOfContents(): List<TocEntry> = tocEntries

    override fun getTitle(): String = title

    override fun getAuthor(): String = "Unknown"

    override fun close() {
        pages = emptyList()
        fullText = ""
        tocEntries = emptyList()
        chapterOffsets = emptyList()
    }
}
