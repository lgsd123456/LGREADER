package com.reader.bookfly.reader.engine

import android.content.Context
import android.net.Uri
import com.reader.bookfly.data.model.TocEntry
import com.reader.bookfly.util.FileUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.zip.ZipFile
import javax.inject.Inject

/**
 * EPUB reader that extracts the book to disk and provides chapter file paths
 * for WebView to load directly. This preserves all original HTML/CSS/images.
 */
class EpubReader @Inject constructor(
    @ApplicationContext private val context: Context
) : BookReader {

    /** Absolute file paths for each chapter HTML */
    private var chapterFiles: List<File> = emptyList()
    private var mergedHtmlFile: File? = null
    private var tocEntries: List<TocEntry> = emptyList()
    private var bookTitle: String = "Unknown"
    private var bookAuthor: String = "Unknown"
    private var tempFile: File? = null
    private var extractDir: File? = null
    private val cacheReadyMarker = ".bookfly_ready"

    /** Get the file:// URL for a chapter, for WebView to load */
    fun getChapterFileUrl(chapter: Int): String {
        val f = chapterFiles.getOrNull(chapter) ?: return ""
        return "file://${f.absolutePath}"
    }

    /** Single merged HTML for continuous vertical scrolling through the whole book. */
    fun getScrollUrl(): String {
        val f = mergedHtmlFile ?: chapterFiles.firstOrNull() ?: return ""
        return "file://${f.absolutePath}"
    }

    override suspend fun open(uri: String) {
        val parsed = Uri.parse(uri)
        val extractTo = FileUtils.getParsedBookCacheDir(context, parsed, "epub")
        extractDir = extractTo

        // Fast path: use cached extraction + merged HTML (no file copy, no zip parse).
        if (isCacheReady(extractTo) && loadFromCache(extractTo)) {
            return
        }

        val inputStream = context.contentResolver.openInputStream(parsed)
        val temp = File(context.cacheDir, "temp_epub_${System.currentTimeMillis()}.epub")
        inputStream?.use { input ->
            FileOutputStream(temp).use { output -> input.copyTo(output) }
        }
        tempFile = temp

        extractTo.deleteRecursively()
        extractTo.mkdirs()
        extractZip(temp, extractTo)
        parseEpub(temp, extractTo, cacheMiss = true)
        if (chapterFiles.isNotEmpty()) {
            File(extractTo, cacheReadyMarker).writeText("ok")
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
            loadMetaCache(dir)?.let { (t, a) ->
                if (t.isNotBlank()) bookTitle = t
                if (a.isNotBlank()) bookAuthor = a
            }
            val chapters = File(dir, CHAPTERS_CACHE).readLines()
                .map { line -> File(dir, line.trim()) }
                .filter { it.isFile }
            if (chapters.isEmpty()) return false
            chapterFiles = chapters
            mergedHtmlFile = File(dir, MERGED_HTML).takeIf { it.isFile && it.length() > 0L }
            tocEntries = loadTocCache(dir).ifEmpty {
                chapters.mapIndexed { idx, _ -> TocEntry("Chapter ${idx + 1}", idx) }
            }
            mergedHtmlFile != null
        } catch (_: Exception) {
            false
        }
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

    private fun extractZip(zipSrc: File, destDir: File) {
        ZipFile(zipSrc).use { zf ->
            zf.entries().asSequence().forEach { entry ->
                val outFile = File(destDir, entry.name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { i -> outFile.outputStream().use { o -> i.copyTo(o) } }
                }
            }
        }
    }

    private fun parseEpub(file: File, extractTo: File, cacheMiss: Boolean) {
        try {
            ZipFile(file).use { zipFile ->
                // ── container.xml ──
                val containerXml = zipFile.getEntry("META-INF/container.xml")?.let {
                    zipFile.getInputStream(it).bufferedReader().readText()
                } ?: ""
                val rootFilePath = Regex("full-path=\"([^\"]+)\"").find(containerXml)?.groupValues?.get(1) ?: ""
                val rootDir = rootFilePath.substringBeforeLast("/", "")

                // ── OPF ──
                val opfContent = zipFile.getEntry(rootFilePath)?.let {
                    zipFile.getInputStream(it).bufferedReader().readText()
                } ?: ""
                val opfDoc = Jsoup.parse(opfContent)
                bookTitle = opfDoc.select("dc\\:title, title").firstOrNull()?.text()?.takeIf { it.isNotBlank() } ?: "Unknown"
                bookAuthor = opfDoc.select("dc\\:creator, creator").firstOrNull()?.text()?.takeIf { it.isNotBlank() } ?: "Unknown"

                // ── Manifest ──
                val allManifest = mutableMapOf<String, Pair<String, String>>() // id -> (href, media-type)
                opfDoc.select("item").forEach { item ->
                    allManifest[item.attr("id")] = Pair(item.attr("href"), item.attr("media-type"))
                }
                val htmlManifest = mutableMapOf<String, String>()
                allManifest.forEach { (id, pair) ->
                    if (pair.second.contains("html") || pair.second.contains("xml")) {
                        htmlManifest[id] = pair.first
                    }
                }

                // ── Spine ──
                val spineOrder = opfDoc.select("itemref").mapNotNull { it.attr("idref") }
                val files = mutableListOf<File>()
                val chapterHrefs = mutableListOf<String>()

                for (idref in spineOrder) {
                    val href = htmlManifest[idref] ?: continue
                    val fullPath = if (rootDir.isNotEmpty()) "$rootDir/$href" else href
                    val chapterFile = File(extractTo, fullPath)
                    if (chapterFile.exists()) {
                        // Verify it has actual content
                        val html = chapterFile.readText()
                        val doc = Jsoup.parse(html)
                        val bodyText = doc.body()?.text()?.trim() ?: ""
                        val hasImages = doc.body()?.select("img, image, svg")?.isNotEmpty() == true
                        if (bodyText.isNotBlank() || hasImages) {
                            files.add(chapterFile)
                            chapterHrefs.add(href)
                        }
                    }
                }

                // ── Fallback ──
                if (files.isEmpty()) {
                    extractTo.walkTopDown()
                        .filter { it.isFile && (it.extension in listOf("html", "xhtml", "htm")) }
                        .sortedBy { it.name }
                        .forEach { f ->
                            val doc = Jsoup.parse(f.readText())
                            if (doc.body()?.text()?.isNotBlank() == true) {
                                files.add(f)
                                chapterHrefs.add(f.relativeTo(extractTo).path)
                            }
                        }
                }

                chapterFiles = files
                mergedHtmlFile = ensureMergedHtml(extractTo, files, cacheMiss)

                // ── TOC ──
                val tocFromEpub = parseToc(zipFile, rootDir, allManifest)
                tocEntries = if (tocFromEpub.isNotEmpty()) {
                    tocFromEpub.mapNotNull { (title, tocHref) ->
                        val baseHref = try { URLDecoder.decode(tocHref.substringBefore("#"), "UTF-8") } catch (_: Exception) { tocHref.substringBefore("#") }
                        val idx = chapterHrefs.indexOfFirst { href ->
                            href == baseHref || href.endsWith("/$baseHref") || baseHref.endsWith("/$href") || href.endsWith(baseHref)
                        }
                        if (idx >= 0) TocEntry(title, idx) else null
                    }.distinctBy { it.pageIndex }.ifEmpty { generateFallbackToc(files) }
                } else {
                    generateFallbackToc(files)
                }
                saveMetaCache(extractTo, bookTitle, bookAuthor)
                saveChapterCache(extractTo, files)
                saveTocCache(extractTo, tocEntries)
            }
        } catch (e: Exception) {
            chapterFiles = emptyList()
            mergedHtmlFile = null
            tocEntries = emptyList()
        }
    }

    private fun ensureMergedHtml(extractTo: File, files: List<File>, cacheMiss: Boolean): File? {
        if (files.isEmpty()) return null
        val out = File(extractTo, MERGED_HTML)
        if (!cacheMiss && out.isFile && out.length() > 0L) {
            return out
        }
        val sb = StringBuilder()
        sb.append(
            """
            <!DOCTYPE html>
            <html><head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            </head><body>
            """.trimIndent()
        )
        files.forEachIndexed { idx, chapterFile ->
            val doc = Jsoup.parse(chapterFile.readText())
            val body = doc.body() ?: return@forEachIndexed
            rewriteAssetUrls(body, chapterFile.parentFile ?: extractTo)
            sb.append("""<div id="bookfly-chapter-$idx" class="bookfly-chapter" data-chapter="$idx">""")
            sb.append(body.html())
            sb.append("</div>")
        }
        sb.append("</body></html>")
        out.writeText(sb.toString())
        return out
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

    private fun generateFallbackToc(files: List<File>): List<TocEntry> {
        return files.mapIndexed { idx, f ->
            val doc = Jsoup.parse(f.readText())
            val heading = doc.select("h1, h2, h3, title").firstOrNull()?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: "Chapter ${idx + 1}"
            TocEntry(heading, idx)
        }
    }

    private fun parseToc(
        zipFile: ZipFile,
        rootDir: String,
        allManifest: Map<String, Pair<String, String>>
    ): List<Pair<String, String>> {
        // Try toc.ncx first (EPUB2)
        val ncxItem = allManifest.entries.firstOrNull { it.value.second.contains("ncx") }
        if (ncxItem != null) {
            val ncxHref = ncxItem.value.first
            val ncxPath = if (rootDir.isNotEmpty()) "$rootDir/$ncxHref" else ncxHref
            val ncxZipEntry = zipFile.getEntry(ncxPath)
            if (ncxZipEntry != null) {
                val ncxContent = zipFile.getInputStream(ncxZipEntry).bufferedReader().readText()
                val ncxDoc = Jsoup.parse(ncxContent)
                val result = ncxDoc.select("navPoint").mapNotNull { navPoint ->
                    val label = navPoint.select("> navLabel > text").firstOrNull()?.text()?.trim()
                    val src = navPoint.select("> content").firstOrNull()?.attr("src")
                    if (!label.isNullOrBlank() && !src.isNullOrBlank()) Pair(label, src) else null
                }
                if (result.isNotEmpty()) return result
            }
        }

        // Try nav.xhtml (EPUB3)
        val navItem = allManifest.entries.firstOrNull { entry ->
            val (href, mt) = entry.value
            mt.contains("html") && (entry.key.contains("nav", true) || href.contains("nav", true))
        }
        if (navItem != null) {
            val navHref = navItem.value.first
            val navPath = if (rootDir.isNotEmpty()) "$rootDir/$navHref" else navHref
            val navZipEntry = zipFile.getEntry(navPath)
            if (navZipEntry != null) {
                val navContent = zipFile.getInputStream(navZipEntry).bufferedReader().readText()
                val navDoc = Jsoup.parse(navContent)
                // Try multiple selectors for EPUB3 nav
                val links = navDoc.select("nav[*|type=toc] a").ifEmpty {
                    navDoc.select("nav#toc a").ifEmpty {
                        navDoc.select("nav a")
                    }
                }
                val result = links.mapNotNull { a ->
                    val label = a.text().trim()
                    val href = a.attr("href")
                    if (label.isNotBlank() && href.isNotBlank()) Pair(label, href) else null
                }
                if (result.isNotEmpty()) return result
            }
        }

        return emptyList()
    }

    override fun getPageCount(): Int = chapterFiles.size

    override suspend fun getPageContent(page: Int): String {
        // Return plain text fallback
        val f = chapterFiles.getOrNull(page) ?: return ""
        return try {
            val doc = Jsoup.parse(f.readText())
            doc.body()?.text() ?: ""
        } catch (_: Exception) { "" }
    }

    override fun getTableOfContents(): List<TocEntry> = tocEntries
    override fun getTitle(): String = bookTitle
    override fun getAuthor(): String = bookAuthor

    override fun close() {
        chapterFiles = emptyList()
        mergedHtmlFile = null
        tocEntries = emptyList()
        tempFile?.delete()
        tempFile = null
        extractDir = null
    }

    companion object {
        private const val MERGED_HTML = "bookfly_merged.html"
        private const val META_CACHE = ".bookfly_meta"
        private const val CHAPTERS_CACHE = ".bookfly_chapters"
        private const val TOC_CACHE = "toc.cache"
    }
}
