package com.reader.bookfly.reader.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.reader.bookfly.data.model.TocEntry
import com.reader.bookfly.util.FileUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import javax.inject.Inject

/**
 * Reader for MOBI and AZW3 (KF8) formats.
 * Uses libmobi (C library via JNI) to extract HTML content,
 * then renders via WebView like EPUB.
 */
class MobiReader @Inject constructor(
    @ApplicationContext private val context: Context
) : BookReader {

    private val TAG = "MobiReader"

    private var chapterFiles: List<File> = emptyList()
    private var chapterTexts: List<String> = emptyList()
    private var mergedHtmlFile: File? = null
    private var tocEntries: List<TocEntry> = emptyList()
    private var title: String = "Unknown"
    private var author: String = "Unknown"
    private var tempFile: File? = null
    private var workDir: File? = null
    private val cacheReadyMarker = ".bookfly_ready"

    companion object {
        private const val META_CACHE = ".bookfly_meta"
        private const val MERGED_HTML = "bookfly_merged.html"
        private const val MERGE_COUNT = ".bookfly_merge_count"
        private const val CHAPTERS_CACHE = ".bookfly_chapters"
        private const val TOC_CACHE = "toc.cache"
        /** Merged HTML above this size is loaded per-chapter to avoid WebView OOM. */
        private const val MAX_CONTINUOUS_MERGE_BYTES = 12L * 1024L * 1024L
    }

    private var useContinuousScroll: Boolean = true

    /** False when merged HTML is too large for WebView continuous scroll. */
    fun supportsContinuousScroll(): Boolean = useContinuousScroll

    fun getChapterFileUrl(chapter: Int): String {
        val f = chapterFiles.getOrNull(chapter) ?: return ""
        return "file://${f.absolutePath}"
    }

    /** Single merged HTML for continuous vertical scrolling through the whole book. */
    fun getScrollUrl(): String {
        if (useContinuousScroll) {
            mergedHtmlFile?.let { return "file://${it.absolutePath}" }
        }
        val f = chapterFiles.firstOrNull() ?: return ""
        return "file://${f.absolutePath}"
    }

    override suspend fun open(uri: String) {
        try {
            openInternal(uri)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Out of memory opening MOBI/AZW3", e)
            close()
            throw RuntimeException("书籍过大，内存不足。请清除该书缓存后重试。")
        }
    }

    private fun openInternal(uri: String) {
        val parsed = Uri.parse(uri)
        title = filenameTitle(parsed)
        author = "Unknown"

        val dir = FileUtils.getParsedBookCacheDir(context, parsed, "mobi")
        workDir = dir

        // Fast path: extraction cache is ready. Skip the file copy and the
        // native libmobi calls entirely; just re-parse the extracted HTML.
        if (isCacheReady(dir)) {
            loadMetaCache(dir)?.let { (t, a) ->
                if (t.isNotBlank()) title = t
                if (a.isNotBlank()) author = a
            }
            if (loadFromCache(dir)) {
                Log.i(TAG, "Using cached MOBI extraction: ${dir.absolutePath}")
                return
            }
            Log.w(TAG, "Cached MOBI extraction invalid, re-extracting")
        }

        // Slow path: copy source, run native extraction.
        val temp = copyToTemp(parsed)
        tempFile = temp

        try {
            val meta = MobiNative.getMetadata(temp.absolutePath)
            if (meta.size >= 2) {
                meta[0].takeIf { it != "Unknown" && it.isNotBlank() }?.let { title = it }
                meta[1].takeIf { it != "Unknown" && it.isNotBlank() }?.let { author = it }
            }

            dir.deleteRecursively()
            dir.mkdirs()

            val htmlCount = MobiNative.extractToDir(temp.absolutePath, dir.absolutePath)
            Log.i(TAG, "extractToDir returned: $htmlCount, dir: ${dir.absolutePath}")
            if (htmlCount <= 0) {
                throw RuntimeException("libmobi extraction failed (code: $htmlCount)")
            }

            val allFiles = dir.listFiles() ?: emptyArray()
            val resourceFiles = allFiles
                .filter { it.nameWithoutExtension.toIntOrNull() != null }
                .sortedBy { it.nameWithoutExtension.toInt() }
            val htmlFiles = allFiles
                .filter { f ->
                    val ext = f.extension.lowercase()
                    ext == "html" || ext == "xhtml" || ext == "htm"
                }
                .sortedBy { it.name }
            if (htmlFiles.isEmpty()) {
                throw RuntimeException("No HTML files found. Files present: ${allFiles.joinToString(", ") { it.name }}")
            }

            // Rewrite image references to the extracted resource files once.
            for (htmlFile in htmlFiles) {
                fixRemainingImagePaths(htmlFile, resourceFiles)
            }

            buildChapters(dir)
            if (chapterFiles.isEmpty()) {
                throw RuntimeException("All extracted chapters are empty")
            }

            mergedHtmlFile = ensureMergedHtml(dir, chapterFiles, true)
            saveMetaCache(dir, title, author)
            File(dir, cacheReadyMarker).writeText("ok")
            updateContinuousScrollMode()

        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Native library not available: ${e.message}")
            throw RuntimeException("MOBI support requires native library. ${e.message}")
        }
    }

    private fun isCacheReady(dir: File): Boolean {
        return dir.isDirectory &&
            File(dir, cacheReadyMarker).isFile &&
            File(dir, MERGED_HTML).isFile &&
            File(dir, CHAPTERS_CACHE).isFile
    }

    private fun loadFromCache(dir: File): Boolean {
        return try {
            val chapters = File(dir, CHAPTERS_CACHE).readLines()
                .map { line -> File(dir, line.trim()) }
                .filter { it.isFile }
            if (chapters.isEmpty()) return false
            chapterFiles = chapters
            chapterTexts = emptyList()

            val merged = File(dir, MERGED_HTML)
            val countFile = File(dir, MERGE_COUNT)
            val cachedCount = countFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            mergedHtmlFile = when {
                merged.isFile && merged.length() > 0L &&
                    (cachedCount == null || cachedCount == chapters.size) -> merged
                else -> ensureMergedHtml(dir, chapters, cacheMiss = true)
            } ?: return false

            if (!countFile.isFile) {
                countFile.writeText(chapters.size.toString())
            }

            val ncxToc = parseNcxToc(dir, chapters)
            tocEntries = when {
                ncxToc.isNotEmpty() -> {
                    saveTocCache(dir, ncxToc)
                    ncxToc
                }
                else -> loadTocCache(dir).ifEmpty {
                    chapters.mapIndexed { idx, _ -> TocEntry("Chapter ${idx + 1}", idx) }
                }
            }
            updateContinuousScrollMode()
            true
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Out of memory loading MOBI cache", e)
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun updateContinuousScrollMode() {
        val size = mergedHtmlFile?.length() ?: 0L
        useContinuousScroll = size in 1..MAX_CONTINUOUS_MERGE_BYTES
        if (!useContinuousScroll && size > MAX_CONTINUOUS_MERGE_BYTES) {
            Log.w(TAG, "Merged HTML is ${size / (1024 * 1024)}MB — using per-chapter mode")
        }
    }

    private fun saveChapterCache(dir: File, files: List<File>) {
        try {
            File(dir, CHAPTERS_CACHE).writeText(
                files.joinToString("\n") { it.relativeTo(dir).path.replace('\\', '/') }
            )
        } catch (_: Exception) {}
    }

    private fun saveTocCache(dir: File, entries: List<TocEntry>) {
        if (entries.isEmpty()) return
        try {
            File(dir, TOC_CACHE).writeText(
                entries.joinToString("\n") { e ->
                    "${e.level}\t${e.pageIndex}\t${e.title.replace('\n', ' ').replace('\t', ' ')}"
                }
            )
        } catch (_: Exception) {}
    }

    private fun loadTocCache(dir: File): List<TocEntry> {
        val file = File(dir, TOC_CACHE)
        if (!file.isFile) return emptyList()
        return try {
            file.readLines().mapNotNull { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3) return@mapNotNull null
                val level = parts[0].toIntOrNull() ?: return@mapNotNull null
                val pageIndex = parts[1].toIntOrNull() ?: return@mapNotNull null
                TocEntry(title = parts[2], pageIndex = pageIndex, level = level)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun copyToTemp(parsed: Uri): File {
        val temp = File(context.cacheDir, "mobi_${System.currentTimeMillis()}.mobi")
        context.contentResolver.openInputStream(parsed)?.use { i ->
            FileOutputStream(temp).use { o -> i.copyTo(o) }
        } ?: throw RuntimeException("Cannot open MOBI stream")
        return temp
    }

    private fun filenameTitle(parsed: Uri): String {
        return try {
            context.contentResolver.query(parsed, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex("_display_name")
                    if (i >= 0) c.getString(i)?.substringBeforeLast(".") ?: "Unknown" else "Unknown"
                } else "Unknown"
            } ?: "Unknown"
        } catch (_: Exception) { "Unknown" }
    }

    private fun saveMetaCache(dir: File, title: String, author: String) {
        try { File(dir, META_CACHE).writeText("$title\n$author") } catch (_: Exception) {}
    }

    private fun loadMetaCache(dir: File): Pair<String, String>? {
        val f = File(dir, META_CACHE)
        if (!f.isFile) return null
        return try {
            val lines = f.readLines()
            (lines.getOrNull(0)?.trim() ?: "") to (lines.getOrNull(1)?.trim() ?: "")
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Build the chapter list and table of contents from already-extracted HTML.
     * Each chapter file is parsed exactly once.
     */
    private fun buildChapters(dir: File) {
        val allFiles = dir.listFiles() ?: emptyArray()
        val htmlFiles = allFiles
            .filter { f ->
                val ext = f.extension.lowercase()
                ext == "html" || ext == "xhtml" || ext == "htm"
            }
            .sortedBy { it.name }
        if (htmlFiles.isEmpty()) {
            throw RuntimeException("No HTML files found. Files present: ${allFiles.joinToString(", ") { it.name }}")
        }

        val files = mutableListOf<File>()
        val smartTitles = mutableListOf<String>()
        val previews = mutableListOf<String>()

        for (file in htmlFiles) {
            val doc = Jsoup.parse(file.readText())
            val body = doc.body() ?: continue
            val bodyText = body.text().trim()

            // Skip very short pages with no images (blank separators)
            if (bodyText.length < 5 && body.select("img, image, svg").isEmpty()) continue

            files.add(file)
            smartTitles.add(computeChapterTitle(doc, body, bodyText))
            previews.add(getTextPreview(bodyText))
        }

        if (files.isEmpty()) {
            chapterFiles = emptyList()
            chapterTexts = emptyList()
            tocEntries = emptyList()
            return
        }

        var toc = parseNcxToc(dir, files)
        if (toc.isEmpty()) {
            toc = smartTitles.mapIndexedNotNull { idx, t ->
                if (t.isNotBlank()) TocEntry(t, idx) else null
            }
            // Few headings in a long book: fall back to text previews.
            if (toc.size < 3 && files.size > 5) {
                toc = previews.mapIndexedNotNull { idx, p ->
                    if (p.isNotBlank()) TocEntry(p, idx) else null
                }
            }
        }

        chapterFiles = files
        chapterTexts = emptyList()
        tocEntries = toc
        saveChapterCache(dir, files)
        saveTocCache(dir, toc)
    }

    private fun ensureMergedHtml(workDir: File, files: List<File>, cacheMiss: Boolean): File? {
        if (files.isEmpty()) return null
        val out = File(workDir, MERGED_HTML)
        val countFile = File(workDir, MERGE_COUNT)
        val cachedCount = countFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
        if (!cacheMiss && out.isFile && out.length() > 0L && cachedCount == files.size) {
            return out
        }

        val header = """
            <!DOCTYPE html>
            <html><head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            </head><body>
        """.trimIndent()
        val footer = "</body></html>"

        out.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write(header)
            files.forEachIndexed { idx, chapterFile ->
                val doc = Jsoup.parse(chapterFile.readText())
                val body = doc.body() ?: return@forEachIndexed
                rewriteAssetUrls(body, chapterFile.parentFile ?: workDir)
                writer.write("""<div id="bookfly-chapter-$idx" class="bookfly-chapter" data-chapter="$idx">""")
                writer.write(body.html())
                writer.write("</div>")
            }
            writer.write(footer)
        }
        countFile.writeText(files.size.toString())
        return out
    }

    /** Parse NCX navigation from libmobi-extracted resources for accurate AZW3/MOBI TOC. */
    private fun parseNcxToc(dir: File, chapterFiles: List<File>): List<TocEntry> {
        val ncxFile = dir.listFiles()?.firstOrNull {
            it.isFile && it.extension.equals("ncx", ignoreCase = true)
        } ?: return emptyList()

        val doc = try {
            Jsoup.parse(ncxFile.readText(), "", Parser.xmlParser())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse NCX: ${e.message}")
            return emptyList()
        }

        val entries = mutableListOf<TocEntry>()

        fun resolveChapterIndex(src: String): Int {
            val base = src.substringBefore("#").substringAfterLast("/")
            if (base.isBlank()) return -1

            chapterFiles.indexOfFirst { it.name.equals(base, ignoreCase = true) }
                .let { if (it >= 0) return it }

            val srcDigits = Regex("\\d+").findAll(base).lastOrNull()?.value?.trimStart('0').orEmpty()
            if (srcDigits.isNotEmpty()) {
                chapterFiles.indexOfFirst { file ->
                    val fileDigits = Regex("\\d+").findAll(file.name).lastOrNull()?.value?.trimStart('0').orEmpty()
                    fileDigits == srcDigits
                }.let { if (it >= 0) return it }
            }
            return -1
        }

        fun walk(navPoint: Element, level: Int) {
            val title = navPoint.select("> navLabel > text").first()?.text()?.trim()
            val src = navPoint.select("> content").first()?.attr("src") ?: ""
            if (!title.isNullOrBlank()) {
                val idx = resolveChapterIndex(src)
                if (idx >= 0) entries.add(TocEntry(title, idx, level))
            }
            navPoint.select("> navPoint").forEach { walk(it, level + 1) }
        }

        val navMap = doc.selectFirst("navMap")
        if (navMap != null) {
            navMap.select("> navPoint").forEach { walk(it, 0) }
        }

        return entries.distinctBy { "${it.pageIndex}:${it.title}" }
    }

    private fun rewriteAssetUrls(body: Element, baseDir: File) {
        val attrs = listOf("src", "href", "xlink:href", "poster")
        body.select("img, image, video, audio, source, object, link, a").forEach { el ->
            for (attr in attrs) {
                val raw = el.attr(attr)
                if (raw.isBlank() || raw.startsWith("http") || raw.startsWith("https") ||
                    raw.startsWith("file:") || raw.startsWith("data:") || raw.startsWith("#")
                ) {
                    continue
                }
                val decoded = try {
                    URLDecoder.decode(raw.substringBefore("#"), "UTF-8")
                } catch (_: Exception) {
                    raw.substringBefore("#")
                }
                val anchor = raw.substringAfter("#", "")
                val local = File(baseDir, decoded.removePrefix("/"))
                if (local.isFile) {
                    val fileUrl = "file://${local.absolutePath.replace('\\', '/')}"
                    el.attr(attr, if (anchor.isNotBlank()) "$fileUrl#$anchor" else fileUrl)
                }
            }
        }
    }

    /**
     * Fix image paths in HTML to point to extracted resource files.
     * Resources are named by their UID: 00001.jpg, 00002.png, etc.
     * MOBI HTML references them as recindex:N (1-based) or kindle:embed:XXXX (hex).
     *
     * The UID in the resource filename corresponds directly to the reference number.
     */
    private fun fixRemainingImagePaths(htmlFile: File, resourceFiles: List<File>) {
        val html = htmlFile.readText()
        val doc = Jsoup.parse(html)
        val dir = htmlFile.parentFile ?: return
        var modified = false

        // Build a map: UID number -> filename
        val uidToFile = mutableMapOf<Int, String>()
        for (f in resourceFiles) {
            val numStr = f.nameWithoutExtension
            val uid = numStr.toIntOrNull()
            if (uid != null) {
                uidToFile[uid] = f.name
            }
        }

        doc.select("img, image").forEach { img ->
            val src = img.attr("src").ifBlank { img.attr("xlink:href").ifBlank { img.attr("href") } }
            if (src.isBlank()) return@forEach

            // Already a valid local file?
            if (File(dir, src).exists()) return@forEach

            // Resolve the UID from the reference
            val uid = resolveUid(src)
            if (uid >= 0 && uidToFile.containsKey(uid)) {
                img.attr("src", uidToFile[uid]!!)
                modified = true
            } else {
                // Try: the reference might just be a number
                val numMatch = Regex("\\d+").findAll(src).lastOrNull()
                val num = numMatch?.value?.toIntOrNull()
                if (num != null && uidToFile.containsKey(num)) {
                    img.attr("src", uidToFile[num]!!)
                    modified = true
                }
            }
        }

        if (modified) {
            htmlFile.writeText(doc.outerHtml())
        }
    }

    /**
     * Resolve a MOBI resource reference to a UID number.
     * recindex:N -> N (already matches UID since libmobi uses same numbering)
     * kindle:embed:XXXX -> parse as hex
     */
    private fun resolveUid(src: String): Int {
        return when {
            src.startsWith("recindex:") -> {
                src.removePrefix("recindex:").trim().toIntOrNull() ?: -1
            }
            src.startsWith("kindle:embed:") -> {
                val hex = src.removePrefix("kindle:embed:")
                    .substringBefore("?") // remove ?mime=... suffix
                    .trim()
                try { hex.toLong(16).toInt() } catch (_: Exception) { -1 }
            }
            else -> -1
        }
    }

    /**
     * Decide the TOC label for one already-parsed chapter. Detects book title
     * pages in multi-book collections, otherwise picks the best heading/title.
     */
    private fun computeChapterTitle(
        doc: org.jsoup.nodes.Document,
        body: org.jsoup.nodes.Element,
        bodyText: String
    ): String {
        val h1Text = doc.select("h1").firstOrNull()?.text()?.trim() ?: ""
        val h2Text = doc.select("h2").firstOrNull()?.text()?.trim() ?: ""
        val allText = body.text().trim()
        val paragraphs = body.select("p").filter { it.text().isNotBlank() }.size

        val isBookTitlePage = allText.length < 400 && paragraphs <= 5 &&
                (h1Text.isNotBlank() || (h2Text.isNotBlank() && allText.length < 150))

        if (isBookTitlePage && (h1Text.isNotBlank() || h2Text.isNotBlank())) {
            return "━━ ${h1Text.ifBlank { h2Text }} ━━"
        }
        return extractBestTitle(doc, body, bodyText)
    }

    /**
     * Extract the best possible title from a chapter's HTML.
     */
    private fun extractBestTitle(doc: org.jsoup.nodes.Document, body: org.jsoup.nodes.Element, bodyText: String): String {
        // 1. Try h1
        val h1 = doc.select("h1").firstOrNull()?.text()?.trim()
        if (!h1.isNullOrBlank() && h1.length in 1..120) return h1

        // 2. Try h2
        val h2 = doc.select("h2").firstOrNull()?.text()?.trim()
        if (!h2.isNullOrBlank() && h2.length in 1..120) return h2

        // 3. Try h3
        val h3 = doc.select("h3").firstOrNull()?.text()?.trim()
        if (!h3.isNullOrBlank() && h3.length in 1..100) return h3

        // 4. Try elements with title/chapter/heading class
        val classed = doc.select("[class*=title], [class*=chapter], [class*=heading], [class*=section]")
            .firstOrNull()?.text()?.trim()
        if (!classed.isNullOrBlank() && classed.length in 1..100) return classed

        // 5. Try first bold/strong text (common in MOBI for chapter titles)
        val bold = body.select("b, strong, em").firstOrNull()?.text()?.trim()
        if (!bold.isNullOrBlank() && bold.length in 2..80) return bold

        // 6. Try first paragraph if it's short (likely a title)
        val firstP = body.select("p").firstOrNull()?.text()?.trim()
        if (!firstP.isNullOrBlank() && firstP.length in 2..60) return firstP

        // 7. Use text preview as last resort
        return getTextPreview(bodyText)
    }

    /**
     * Get a short preview of the text content for use as a TOC entry.
     */
    private fun getTextPreview(text: String): String {
        if (text.isBlank()) return ""
        val firstLine = text.lines().firstOrNull { it.isNotBlank() }?.trim() ?: return ""
        return if (firstLine.length <= 40) {
            firstLine
        } else {
            firstLine.take(37) + "..."
        }
    }

    override fun getPageCount(): Int = chapterFiles.size

    override suspend fun getPageContent(page: Int): String {
        return chapterTexts.getOrElse(page) { "" }
    }

    override fun getTableOfContents(): List<TocEntry> = tocEntries
    override fun getTitle(): String = title
    override fun getAuthor(): String = author

    override fun close() {
        chapterFiles = emptyList()
        chapterTexts = emptyList()
        mergedHtmlFile = null
        tocEntries = emptyList()
        useContinuousScroll = true
        tempFile?.delete()
        tempFile = null
        workDir = null
    }
}
