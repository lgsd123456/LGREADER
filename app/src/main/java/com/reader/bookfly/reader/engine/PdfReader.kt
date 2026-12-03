package com.reader.bookfly.reader.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.reader.bookfly.data.model.TocEntry
import com.reader.bookfly.util.FileUtils
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject

class PdfReader @Inject constructor(
    @ApplicationContext private val context: Context
) : BookReader {

    private var renderer: PdfRenderer? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var title: String = "Unknown"
    private var author: String = "Unknown"
    private var pdfFile: File? = null
    private var sourceUri: String? = null
    private var cacheDir: File? = null
    private var tocEntries: List<TocEntry> = emptyList()
    private var fullText: String = ""
    private var reflowAvailable: Boolean = false
    private var pageCharOffsets: List<Int> = emptyList()

    // Size the bitmap cache by bytes (≈ 1/8 of heap) so a few large zoomed
    // pages cannot push the app into an OutOfMemoryError.
    private val bitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).toInt().coerceAtLeast(8 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    override suspend fun open(uri: String) {
        renderer?.close()
        fileDescriptor?.close()
        bitmapCache.evictAll()
        tocEntries = emptyList()
        fullText = ""
        reflowAvailable = false
        pageCharOffsets = emptyList()
        pdfFile = null
        sourceUri = uri

        val parsedUri = Uri.parse(uri)
        val cache = FileUtils.getParsedBookCacheDir(context, parsedUri, "pdf")
        cache.mkdirs()
        cacheDir = cache

        // Fast path: PdfRenderer only. Text extraction and file copy are deferred
        // to [prepareInBackground] so the reader UI appears immediately.
        openRenderer(parsedUri, cache)

        title = extractTitle(parsedUri)
        loadTocCache(cache)?.let { tocEntries = it }
    }

    /**
     * Open [PdfRenderer] with the least I/O possible.
     * - file://  → direct file access
     * - cached copy exists → use it
     * - content:// → open FD directly (no copy yet)
     */
    private fun openRenderer(parsedUri: Uri, cache: File) {
        when (parsedUri.scheme) {
            "file" -> {
                val local = resolveSourceFile(parsedUri)
                pdfFile = local
                fileDescriptor = ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            else -> {
                val cached = File(cache, CACHED_PDF)
                if (cached.isFile && cached.length() > 0L) {
                    pdfFile = cached
                    fileDescriptor = ParcelFileDescriptor.open(cached, ParcelFileDescriptor.MODE_READ_ONLY)
                } else {
                    val pfd = context.contentResolver.openFileDescriptor(parsedUri, "r")
                        ?: throw IOException("Cannot open PDF")
                    fileDescriptor = pfd
                    // pdfFile stays null — copy deferred to background for PDFBox
                }
            }
        }
        renderer = PdfRenderer(fileDescriptor!!)
    }

    /** Ensure a local [File] exists for PDFBox; copies content URIs on first use. */
    private fun resolvePdfFile(uri: String, cache: File): File {
        pdfFile?.takeIf { it.isFile && it.length() > 0L }?.let { return it }
        val local = ensureLocalPdf(uri, cache)
        pdfFile = local
        return local
    }

    fun isReflowAvailable(): Boolean = reflowAvailable

    /**
     * Map an original PDF page index to a 0..1 progress within the reflowed
     * text, so the table of contents can jump to the right place when reading
     * in reflow mode.
     */
    fun reflowProgressForPage(pdfPage: Int): Float {
        val offsets = pageCharOffsets
        val len = fullText.length
        if (offsets.isEmpty() || len <= 0) return 0f
        val idx = pdfPage.coerceIn(0, offsets.size - 1)
        return (offsets[idx].toFloat() / len).coerceIn(0f, 1f)
    }

    /** Character offset in [fullText] where the given PDF page begins. */
    fun charOffsetForPdfPage(pdfPage: Int): Int {
        val offsets = pageCharOffsets
        if (offsets.isEmpty()) return 0
        return offsets[pdfPage.coerceIn(0, offsets.size - 1)]
    }

    /**
     * Render a page for OCR. Not stored in the display bitmap cache; the caller must recycle it.
     * Returns null if the page can't be rendered (bad index, out of memory).
     */
    fun renderPageForOcr(pageIndex: Int, width: Int): Bitmap? {
        val r = renderer ?: return null
        if (pageIndex < 0 || pageIndex >= r.pageCount) return null
        return synchronized(this) {
            try {
                val page = r.openPage(pageIndex)
                try {
                    val scale = width.toFloat() / page.width
                    val bitmap = Bitmap.createBitmap(width, (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } finally {
                    page.close()
                }
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    private fun ocrCacheFile(page: Int): File? = cacheDir?.let { File(File(it, OCR_CACHE_DIR), "p$page.txt") }

    /** Cached OCR text of a page, or null if the page has not been recognized yet ("" = blank page). */
    fun readOcrCache(page: Int): String? {
        val f = ocrCacheFile(page) ?: return null
        return try {
            if (f.isFile) f.readText() else null
        } catch (_: Exception) {
            null
        }
    }

    fun writeOcrCache(page: Int, text: String) {
        val f = ocrCacheFile(page) ?: return
        try {
            f.parentFile?.mkdirs()
            f.writeText(text)
        } catch (_: Exception) {
        }
    }

    /** PDF page (0-based) that contains the given character offset of the extracted text. */
    fun pageForCharOffset(charOffset: Int): Int {
        val offsets = pageCharOffsets
        if (offsets.isEmpty()) return 0
        var lo = 0
        var hi = offsets.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (offsets[mid] <= charOffset) lo = mid else hi = mid - 1
        }
        return lo
    }

    /**
     * Load TOC after the UI is shown. Never call from [open].
     * Text extraction is NOT done here — it's triggered on-demand when
     * the user selects REFLOW mode via [extractReflowInBackground].
     */
    fun prepareInBackground(): PdfPrepareResult {
        val cache = cacheDir ?: return PdfPrepareResult(reflowAvailable, tocEntries)
        val uri = sourceUri ?: return PdfPrepareResult(reflowAvailable, tocEntries)
        val file = resolvePdfFile(uri, cache)

        if (tocEntries.isEmpty()) {
            loadTocAndMetadata(file, cache)
        }
        // Only check if cached reflow text exists (cheap file check, no memory load)
        if (!reflowAvailable) {
            val marker = File(cache, CACHE_READY_MARKER)
            val textFile = File(cache, EXTRACTED_TEXT)
            if (marker.isFile && textFile.isFile && textFile.length() in MIN_REFLOW_TEXT_LENGTH.toLong()..5L * 1024 * 1024) {
                // Mark as available but don't load text into memory yet
                reflowAvailable = true
            }
        }
        return PdfPrepareResult(reflowAvailable, tocEntries)
    }

    /**
     * Actually load the reflow text into memory. Call only when user enters REFLOW mode.
     * Returns true if text is ready for display.
     */
    fun loadReflowText(): Boolean {
        if (fullText.isNotEmpty()) return true
        val cache = cacheDir ?: return false
        // Try loading from cache first (low memory cost, no PDFBox needed)
        if (loadCachedReflowText(cache)) return true
        // If no cache, check if we have enough memory for PDFBox extraction
        val runtime = Runtime.getRuntime()
        val freeMemory = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        if (freeMemory < (runtime.maxMemory() * 0.4).toLong()) {
            // Not enough memory for PDFBox
            return false
        }
        return extractReflowInBackground()
    }

    /** Load previously extracted text from cache (background only). */
    private fun loadCachedReflowText(cache: File): Boolean {
        val marker = File(cache, CACHE_READY_MARKER)
        val textFile = File(cache, EXTRACTED_TEXT)
        if (!marker.isFile || !textFile.isFile) return false
        // Skip if cached text is too large (> 5MB) to avoid OOM
        if (textFile.length() > 5 * 1024 * 1024) return false
        val text = try {
            textFile.readText()
        } catch (_: OutOfMemoryError) {
            System.gc()
            return false
        }
        if (text.length < MIN_REFLOW_TEXT_LENGTH) return false
        fullText = text
        pageCharOffsets = loadOffsets(File(cache, OFFSETS_CACHE))
        if (pageCharOffsets.isEmpty()) {
            pageCharOffsets = estimateOffsets(fullText.length, renderer?.pageCount ?: 1)
        }
        reflowAvailable = true
        return true
    }

    /**
     * Extract text in background on first open. Returns true when reflow text is ready.
     * Second open reads [EXTRACTED_TEXT] from cache and returns immediately.
     *
     * Text is extracted page by page so we can record the character offset where
     * each PDF page begins; this powers table-of-contents jumps in reflow mode.
     */
    fun extractReflowInBackground(): Boolean {
        if (reflowAvailable) return true

        val uri = sourceUri ?: return false
        val cache = cacheDir ?: return false
        val file = resolvePdfFile(uri, cache)
        val textFile = File(cache, EXTRACTED_TEXT)

        if (textFile.exists()) {
            val cached = try {
                textFile.readText()
            } catch (_: OutOfMemoryError) {
                System.gc()
                return false
            }
            if (cached.length >= MIN_REFLOW_TEXT_LENGTH) {
                fullText = cached
                pageCharOffsets = loadOffsets(File(cache, OFFSETS_CACHE))
                if (pageCharOffsets.isEmpty()) {
                    pageCharOffsets = estimateOffsets(fullText.length, renderer?.pageCount ?: 1)
                }
                reflowAvailable = true
                return true
            }
        }

        // Skip extraction for files > 20MB to avoid OOM on low-memory devices
        if (file.length() > 20 * 1024 * 1024) {
            return false
        }

        return try {
            PDFBoxResourceLoader.init(context)
            PDDocument.load(file).use { document ->
                val pageCount = document.numberOfPages
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                    addMoreFormatting = true
                }
                val builder = StringBuilder()
                val offsets = IntArray(pageCount)
                // Track consecutive failures to detect problematic PDFs early
                var consecutiveFailures = 0
                for (page in 1..pageCount) {
                    offsets[page - 1] = builder.length
                    stripper.startPage = page
                    stripper.endPage = page
                    val pageText = try {
                        stripper.getText(document)
                    } catch (_: OutOfMemoryError) {
                        // Single page caused OOM — skip it, try to continue
                        System.gc()
                        consecutiveFailures++
                        ""
                    } catch (_: Exception) {
                        consecutiveFailures++
                        ""
                    }
                    if (pageText.isNotEmpty()) {
                        consecutiveFailures = 0
                    }
                    builder.append(pageText)
                    // Abort if extracted text is getting too large (> 5MB of chars)
                    if (builder.length > 5 * 1024 * 1024) {
                        break
                    }
                    // Abort if too many consecutive failures (likely a corrupt/scanned PDF)
                    if (consecutiveFailures >= 10) {
                        break
                    }
                    // Memory pressure check every 20 pages
                    if (page % 20 == 0) {
                        val runtime = Runtime.getRuntime()
                        val freeMemory = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
                        if (freeMemory < (runtime.maxMemory() * 0.15).toLong()) {
                            // Running low on memory — stop extracting
                            break
                        }
                    }
                }
                val extracted = builder.toString()
                if (extracted.trim().length < MIN_REFLOW_TEXT_LENGTH) {
                    return false
                }
                fullText = extracted
                pageCharOffsets = offsets.toList()
                reflowAvailable = true
                textFile.writeText(extracted)
                saveOffsets(File(cache, OFFSETS_CACHE), offsets)
                File(cache, CACHE_READY_MARKER).writeText("ok")
                if (tocEntries.isEmpty()) {
                    val pageIndexByCosObject = buildPageIndexMap(document, pageCount)
                    val outline = document.documentCatalog?.documentOutline
                    if (outline != null) {
                        val entries = mutableListOf<TocEntry>()
                        collectOutlineItems(document, outline.getFirstChild(), entries, 0, pageCount, pageIndexByCosObject)
                        tocEntries = entries
                        saveTocCache(cache, entries)
                    }
                }
                true
            }
        } catch (_: OutOfMemoryError) {
            // Clean up any partial state
            fullText = ""
            reflowAvailable = false
            System.gc()
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun estimateOffsets(textLength: Int, pageCount: Int): List<Int> {
        if (pageCount <= 0) return listOf(0)
        return (0 until pageCount).map { i ->
            (textLength.toLong() * i / pageCount).toInt()
        }
    }

    /**
     * Rebuild per-page char offsets from the PDF when [OFFSETS_CACHE] is missing.
     * Runs in background only; result must match [fullText] length to be accepted.
     */
    private fun rebuildPageOffsetsFromPdf(file: File, cache: File) {
        if (fullText.isEmpty()) return
        return try {
            PDFBoxResourceLoader.init(context)
            PDDocument.load(file).use { document ->
                val count = document.numberOfPages
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                    addMoreFormatting = true
                }
                val builder = StringBuilder()
                val offsets = IntArray(count)
                for (page in 1..count) {
                    offsets[page - 1] = builder.length
                    stripper.startPage = page
                    stripper.endPage = page
                    builder.append(
                        try { stripper.getText(document) } catch (_: Throwable) { "" }
                    )
                }
                if (builder.length == fullText.length) {
                    pageCharOffsets = offsets.toList()
                    saveOffsets(File(cache, OFFSETS_CACHE), offsets)
                }
            }
        } catch (_: OutOfMemoryError) {
            System.gc()
        } catch (_: Exception) {
        }
    }

    private fun saveOffsets(file: File, offsets: IntArray) {
        try {
            file.writeText(offsets.joinToString("\n"))
        } catch (_: Exception) {
        }
    }

    private fun loadOffsets(file: File): List<Int> {
        if (!file.isFile) return emptyList()
        return try {
            file.readLines().mapNotNull { it.trim().toIntOrNull() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun ensureLocalPdf(uri: String, cacheDir: File): File {
        val parsed = Uri.parse(uri)
        if (parsed.scheme == "file") {
            return resolveSourceFile(parsed)
        }

        val target = File(cacheDir, CACHED_PDF)
        val info = FileUtils.getFileInfo(context, parsed)
        val needsCopy = !target.exists() ||
            (info.size > 0 && target.length() != info.size)
        if (needsCopy) {
            val input = context.contentResolver.openInputStream(parsed)
                ?: throw IOException("Cannot open PDF")
            input.use { i ->
                target.outputStream().use { o -> i.copyTo(o) }
            }
        }
        if (!target.exists() || target.length() == 0L) {
            throw IOException("PDF file is empty")
        }
        return target
    }

    private fun resolveSourceFile(parsed: Uri): File {
        val path = parsed.path ?: throw IOException("Invalid PDF path")
        val direct = File(path)
        if (direct.exists() && direct.length() > 0L) return direct

        val decoded = File(Uri.decode(path))
        if (decoded.exists() && decoded.length() > 0L) return decoded

        throw IOException("PDF file not found")
    }

    private fun loadTocAndMetadata(file: File, cache: File) {
        loadTocCache(cache)?.let {
            tocEntries = it
            return
        }

        try {
            PDFBoxResourceLoader.init(context)
            PDDocument.load(file).use { document ->
                document.documentInformation?.author?.takeIf { it.isNotBlank() }?.let { author = it }
                document.documentInformation?.title?.takeIf { it.isNotBlank() }?.let { title = it }

                val pageCount = renderer?.pageCount ?: document.numberOfPages
                val pageIndexByCosObject = buildPageIndexMap(document, pageCount)
                val outline = document.documentCatalog?.documentOutline
                if (outline != null) {
                    val entries = mutableListOf<TocEntry>()
                    collectOutlineItems(document, outline.getFirstChild(), entries, 0, pageCount, pageIndexByCosObject)
                    tocEntries = entries
                    if (entries.isNotEmpty()) {
                        saveTocCache(cache, entries)
                    }
                }
            }
        } catch (_: Exception) {
            tocEntries = emptyList()
        }
    }

    private fun extractTitle(uri: Uri): String {
        if (uri.scheme == "file") {
            return uri.path
                ?.substringAfterLast('/')
                ?.removeSuffix(".pdf")
                ?.ifBlank { "PDF Document" }
                ?: "PDF Document"
        }
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex("_display_name")
                    if (nameIndex >= 0) {
                        it.getString(nameIndex)?.removeSuffix(".pdf") ?: "PDF Document"
                    } else {
                        "PDF Document"
                    }
                } else {
                    "PDF Document"
                }
            } ?: "PDF Document"
        } catch (_: Exception) {
            "PDF Document"
        }
    }

    private fun saveTocCache(dir: File, entries: List<TocEntry>) {
        if (entries.isEmpty()) return
        File(dir, TOC_CACHE).writeText(
            entries.joinToString("\n") { entry ->
                "${entry.level}\t${entry.pageIndex}\t${entry.title.replace('\n', ' ').replace('\t', ' ')}"
            }
        )
    }

    private fun loadTocCache(dir: File): List<TocEntry>? {
        val file = File(dir, TOC_CACHE)
        if (!file.isFile) return null
        val entries = file.readLines().mapNotNull { line ->
            val parts = line.split('\t', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val level = parts[0].toIntOrNull() ?: return@mapNotNull null
            val pageIndex = parts[1].toIntOrNull() ?: return@mapNotNull null
            TocEntry(title = parts[2], pageIndex = pageIndex, level = level)
        }
        return entries.ifEmpty { null }
    }

    private fun collectOutlineItems(
        document: PDDocument,
        item: PDOutlineItem?,
        entries: MutableList<TocEntry>,
        level: Int,
        pageCount: Int,
        pageIndexByCosObject: Map<Any, Int>
    ) {
        var current = item
        while (current != null) {
            val bookmarkTitle = current.title?.trim() ?: ""
            if (bookmarkTitle.isNotBlank()) {
                val pageIndex = resolvePageIndex(document, current, pageCount, pageIndexByCosObject)
                if (pageIndex >= 0) {
                    val displayTitle = if (level > 0) {
                        "\u00A0\u00A0".repeat(level) + bookmarkTitle
                    } else {
                        bookmarkTitle
                    }
                    entries.add(TocEntry(displayTitle, pageIndex, level))
                }
            }
            if (current.getFirstChild() != null) {
                collectOutlineItems(document, current.getFirstChild(), entries, level + 1, pageCount, pageIndexByCosObject)
            }
            current = current.nextSibling
        }
    }

    private fun resolvePageIndex(
        document: PDDocument,
        item: PDOutlineItem,
        pageCount: Int,
        pageIndexByCosObject: Map<Any, Int>
    ): Int {
        return try {
            item.findDestinationPage(document)?.let { destinationPage ->
                val pageIdx = pageIndexByCosObject[destinationPage.cosObject] ?: -1
                if (pageIdx in 0 until pageCount) return pageIdx
            }

            val dest = item.destination
            if (dest is com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination) {
                resolvePageNumberFromDestination(dest, pageCount)?.let { return it }
            }
            val action = item.action
            if (action is com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo) {
                val actionDest = action.destination
                if (actionDest is com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination) {
                    resolvePageNumberFromDestination(actionDest, pageCount)?.let { return it }
                }
            }
            -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun buildPageIndexMap(document: PDDocument, pageCount: Int): Map<Any, Int> {
        val map = HashMap<Any, Int>(pageCount.coerceAtLeast(16))
        var index = 0
        val iterator = document.pages.iterator()
        while (iterator.hasNext() && index < pageCount) {
            val page = iterator.next()
            map[page.cosObject] = index
            index++
        }
        return map
    }

    private fun resolvePageNumberFromDestination(
        dest: com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination,
        pageCount: Int
    ): Int? {
        val raw = dest.retrievePageNumber()
        if (raw in 0 until pageCount) return raw
        val oneBased = raw - 1
        if (oneBased in 0 until pageCount) return oneBased
        return null
    }

    override fun getPageCount(): Int {
        if (reflowAvailable) return 1
        return renderer?.pageCount ?: 0
    }

    /** Returns the actual number of pages in the underlying PDF regardless of reflow state. */
    fun getPdfPageCount(): Int = renderer?.pageCount ?: 0

    override suspend fun getPageContent(page: Int): String {
        return if (reflowAvailable) fullText else "##PDF_PAGE##$page"
    }

    fun renderPage(pageIndex: Int, width: Int): Bitmap? {
        val r = renderer ?: return null
        if (pageIndex < 0 || pageIndex >= r.pageCount) return null

        val cacheKey = "${pageIndex}_$width"
        bitmapCache.get(cacheKey)?.let { return it }

        return synchronized(this) {
            bitmapCache.get(cacheKey)?.let { return it }
            try {
                val page = r.openPage(pageIndex)
                val scale = width.toFloat() / page.width
                val bw = width
                val bh = (page.height * scale).toInt()
                val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                bitmapCache.put(cacheKey, bitmap)
                bitmap
            } catch (_: Exception) {
                null
            }
        }
    }

    fun getPageAspectRatio(pageIndex: Int): Float {
        val r = renderer ?: return 1.414f
        if (pageIndex < 0 || pageIndex >= r.pageCount) return 1.414f
        return synchronized(this) {
            try {
                val page = r.openPage(pageIndex)
                val ratio = page.height.toFloat() / page.width.toFloat()
                page.close()
                ratio
            } catch (_: Exception) {
                1.414f
            }
        }
    }

    /**
     * Detect white margins around a PDF page.
     * Returns a [CropInsets] with fractional values (0..1) indicating how much
     * of the page is blank border on each side.
     * Uses a low-res preview (240px wide) for fast scanning.
     */
    fun detectCropMargins(pageIndex: Int): CropInsets {
        val cacheKey = "crop_$pageIndex"
        cropCache[cacheKey]?.let { return it }

        val r = renderer ?: return CropInsets.NONE
        if (pageIndex < 0 || pageIndex >= r.pageCount) return CropInsets.NONE

        return synchronized(this) {
            cropCache[cacheKey]?.let { return it }
            try {
                val page = r.openPage(pageIndex)
                val previewWidth = 240
                val scale = previewWidth.toFloat() / page.width
                val previewHeight = (page.height * scale).toInt()
                val bitmap = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()

                val insets = scanWhiteMargins(bitmap, previewWidth, previewHeight)
                bitmap.recycle()
                cropCache[cacheKey] = insets
                insets
            } catch (_: Exception) {
                CropInsets.NONE
            }
        }
    }

    /**
     * Scan bitmap pixels to find the bounding box of non-white content.
     * Returns fractional insets (0..1) for each side.
     */
    private fun scanWhiteMargins(bitmap: Bitmap, width: Int, height: Int): CropInsets {
        val threshold = 250 // pixels brighter than this are considered "white"
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        var top = 0
        var bottom = height - 1
        var left = 0
        var right = width - 1

        // Scan top
        outer@ for (y in 0 until height) {
            for (x in 0 until width) {
                val pixel = pixels[y * width + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (r < threshold || g < threshold || b < threshold) {
                    top = y
                    break@outer
                }
            }
        }

        // Scan bottom
        outer@ for (y in height - 1 downTo top) {
            for (x in 0 until width) {
                val pixel = pixels[y * width + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (r < threshold || g < threshold || b < threshold) {
                    bottom = y
                    break@outer
                }
            }
        }

        // Scan left
        outer@ for (x in 0 until width) {
            for (y in top..bottom) {
                val pixel = pixels[y * width + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (r < threshold || g < threshold || b < threshold) {
                    left = x
                    break@outer
                }
            }
        }

        // Scan right
        outer@ for (x in width - 1 downTo left) {
            for (y in top..bottom) {
                val pixel = pixels[y * width + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (r < threshold || g < threshold || b < threshold) {
                    right = x
                    break@outer
                }
            }
        }

        // Convert to fractions, add a small padding (2% of page size)
        val pad = 0.02f
        val topF = (top.toFloat() / height - pad).coerceAtLeast(0f)
        val bottomF = ((height - 1 - bottom).toFloat() / height - pad).coerceAtLeast(0f)
        val leftF = (left.toFloat() / width - pad).coerceAtLeast(0f)
        val rightF = ((width - 1 - right).toFloat() / width - pad).coerceAtLeast(0f)

        // Only crop if margins are significant (> 3% on any side)
        val minCrop = 0.03f
        return CropInsets(
            top = if (topF > minCrop) topF else 0f,
            bottom = if (bottomF > minCrop) bottomF else 0f,
            left = if (leftF > minCrop) leftF else 0f,
            right = if (rightF > minCrop) rightF else 0f
        )
    }

    data class CropInsets(
        val top: Float = 0f,
        val bottom: Float = 0f,
        val left: Float = 0f,
        val right: Float = 0f
    ) {
        val hasMargins: Boolean get() = top > 0f || bottom > 0f || left > 0f || right > 0f

        companion object {
            val NONE = CropInsets()
        }
    }

    private val cropCache = HashMap<String, CropInsets>()

    override fun getTableOfContents(): List<TocEntry> = tocEntries

    override fun getTitle(): String = title
    override fun getAuthor(): String = author

    override fun close() {
        renderer?.close()
        fileDescriptor?.close()
        bitmapCache.evictAll()
        renderer = null
        fileDescriptor = null
        pdfFile = null
        sourceUri = null
        cacheDir = null
        tocEntries = emptyList()
        fullText = ""
        reflowAvailable = false
        pageCharOffsets = emptyList()
    }

    data class PdfPrepareResult(
        val reflowReady: Boolean,
        val toc: List<TocEntry>
    )

    companion object {
        private const val CACHED_PDF = "book.pdf"
        private const val EXTRACTED_TEXT = "extracted.txt"
        private const val OFFSETS_CACHE = "offsets.cache"
        private const val TOC_CACHE = "toc.cache"
        private const val CACHE_READY_MARKER = ".bookfly_ready"
        private const val MIN_REFLOW_TEXT_LENGTH = 50
        private const val OCR_CACHE_DIR = "ocr_zh"
    }
}
