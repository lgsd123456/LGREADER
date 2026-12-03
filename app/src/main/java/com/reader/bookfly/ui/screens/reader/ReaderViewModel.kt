package com.reader.bookfly.ui.screens.reader

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reader.bookfly.data.model.Book
import com.reader.bookfly.data.model.BookFormat
import com.reader.bookfly.data.model.PageMode
import com.reader.bookfly.data.model.PdfViewMode
import com.reader.bookfly.data.model.ReaderFontFamily
import com.reader.bookfly.data.model.ReadingSettings
import com.reader.bookfly.data.model.ReadingTextAlign
import com.reader.bookfly.data.model.ReadingTheme
import com.reader.bookfly.data.model.TocEntry
import com.reader.bookfly.data.repository.BookRepository
import com.reader.bookfly.data.repository.SettingsRepository
import com.reader.bookfly.reader.engine.BookReader
import com.reader.bookfly.reader.engine.EpubReader
import com.reader.bookfly.reader.engine.MobiReader
import com.reader.bookfly.reader.engine.PdfOcr
import com.reader.bookfly.reader.engine.PdfReader
import com.reader.bookfly.reader.engine.ReaderFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.reader.bookfly.reader.engine.TxtReader
import com.reader.bookfly.tts.SegmentedTtsSource
import com.reader.bookfly.tts.TtsManager
import com.reader.bookfly.tts.TtsSource
import com.reader.bookfly.tts.TtsState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

data class ReaderUiState(
    val isLoading: Boolean = true,
    val book: Book? = null,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val pageContent: String = "",
    val webViewFileUrl: String = "",
    val toc: List<TocEntry> = emptyList(),
    /** Whether PDF text extraction is complete and reflow mode is available. */
    val pdfReflowReady: Boolean = false,
    /** One-shot scroll target for reflow/TXT readers (slider navigation). */
    val scrollToPage: Int? = null,
    /** Bumps on each WebView scroll request so LaunchedEffect re-runs for same chapter. */
    val scrollRequestId: Long = 0L,
    /** One-shot char-offset scroll for PDF reflow TOC jumps. */
    val scrollToCharOffset: Int? = null,
    /** Saved scroll ratio (0..1) to restore within current chapter/page. */
    val restoreOffset: Float = 0f,
    val showControls: Boolean = false,
    val showToc: Boolean = false,
    val showSettings: Boolean = false,
    /** One-shot: scroll the PDF bitmap view to this page (used by read-aloud follow). */
    val pdfJumpRequest: Int? = null,
    val error: String? = null
)

/**
 * The sentence currently being read aloud. [start] is its offset in the text of [segment]
 * (chapter for EPUB/MOBI, whole text for TXT/PDF); it covers `start until start + text.length`.
 */
data class TtsSpeaking(
    val segment: Int,
    val start: Int,
    val text: String,
    val segmentLength: Int,
    val seq: Long
)

/** Width in pixels scanned pages are rendered at before OCR. */
private const val OCR_RENDER_WIDTH = 1800

@HiltViewModel
class ReaderViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val bookRepository: BookRepository,
    private val settingsRepository: SettingsRepository,
    private val readerFactory: ReaderFactory,
    private val tts: TtsManager
) : ViewModel() {

    private val bookId: Long = savedStateHandle["bookId"] ?: 0L

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    val settings: StateFlow<ReadingSettings> = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ReadingSettings())

    private var reader: BookReader? = null
    /** Current scroll offset within the chapter (0..1), reported by UI for progress saving */
    private var currentScrollOffset: Float = 0f

    /** Expose reader for page-flip mode URL resolution */
    fun reader(): BookReader? = reader

    init { loadBook() }

    /** Formats that render via WebView (local HTML files) */
    fun isWebViewFormat(): Boolean {
        val fmt = _uiState.value.book?.format
        return fmt == BookFormat.EPUB || fmt == BookFormat.MOBI || fmt == BookFormat.AZW3
    }

    fun isPdf(): Boolean = _uiState.value.book?.format == BookFormat.PDF
    fun getPdfReader(): PdfReader? = reader as? PdfReader
    fun getTxtReader(): TxtReader? = reader as? TxtReader

    fun consumeScrollRequest() {
        val state = _uiState.value
        if (state.scrollToPage != null || state.scrollToCharOffset != null) {
            _uiState.value = state.copy(scrollToPage = null, scrollToCharOffset = null)
        }
    }

    /** Called by UI to report current scroll offset (0..1) for fine-grained progress. */
    fun updateScrollOffset(offset: Float) {
        currentScrollOffset = offset.coerceIn(0f, 1f)
    }

    /** Jump to a PDF table-of-contents entry (bitmap page index). */
    fun jumpToPdfTocPage(pdfPage: Int) {
        goToPage(pdfPage, forceScroll = true)
    }

    /** Jump to a PDF TOC entry in reflow mode (by char offset). */
    fun jumpToPdfReflowPage(pdfPage: Int) {
        val pdfReader = reader as? PdfReader ?: return
        val charOffset = pdfReader.charOffsetForPdfPage(pdfPage)
        _uiState.value = _uiState.value.copy(scrollToCharOffset = charOffset)
    }

    /** Jump to a TXT chapter by its TOC index (using character offset). */
    fun jumpToTxtChapter(tocIndex: Int) {
        val txtReader = getTxtReader() ?: return
        val charOffset = txtReader.getChapterCharOffset(tocIndex)
        _uiState.value = _uiState.value.copy(scrollToCharOffset = charOffset)
    }

    private fun getWebViewUrl(page: Int): String {
        return when (val r = reader) {
            is EpubReader -> r.getChapterFileUrl(page)
            is MobiReader -> r.getChapterFileUrl(page)
            else -> ""
        }
    }

    /** Whether to use continuous vertical scroll (currently: none, all use page-flip). */
    fun isWebViewScrollFormat(): Boolean {
        return false
    }

    fun isEpub(): Boolean = _uiState.value.book?.format == BookFormat.EPUB
    fun isTxt(): Boolean = _uiState.value.book?.format == BookFormat.TXT

    private fun loadBook() {
        viewModelScope.launch {
            try {
                val book = withContext(Dispatchers.IO) {
                    bookRepository.getBookById(bookId)
                } ?: run {
                    _uiState.value = _uiState.value.copy(isLoading = false, error = "Book not found")
                    return@launch
                }
                val bookReader = readerFactory.getReader(book.format)
                reader = bookReader

                val readerState = withContext(Dispatchers.IO) {
                    bookReader.open(book.uri)
                    val pdfReader = bookReader as? PdfReader
                    // For PDF, always use the actual page count (not the reflow "1 page" count)
                    val totalPages = pdfReader?.getPdfPageCount() ?: bookReader.getPageCount()
                    if (totalPages == 0) {
                        return@withContext null
                    }

                    val startPage = book.currentPage.coerceIn(0, totalPages - 1)
                    ReaderUiState(
                        isLoading = false,
                        book = book,
                        currentPage = startPage,
                        totalPages = totalPages,
                        pageContent = if (pdfReader != null) "" else bookReader.getPageContent(startPage),
                        webViewFileUrl = getWebViewUrl(startPage),
                        toc = bookReader.getTableOfContents(),
                        pdfReflowReady = false,
                        restoreOffset = book.readingOffset,
                        scrollToPage = null
                    )
                }

                val loadedState = readerState ?: run {
                    _uiState.value = _uiState.value.copy(isLoading = false, error = "Book is empty or could not be parsed")
                    return@launch
                }
                val totalPages = loadedState.totalPages

                _uiState.value = loadedState
                withContext(Dispatchers.IO) {
                    val progress = (loadedState.currentPage + 1).toFloat() / totalPages
                    bookRepository.updateReadingProgress(book.id, loadedState.currentPage, progress)
                }

                val pdfReader = reader as? PdfReader
                if (pdfReader != null) {
                    viewModelScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            pdfReader.prepareInBackground()
                        }
                        val state = _uiState.value
                        var next = state
                        if (result.toc.isNotEmpty() && state.toc != result.toc) {
                            next = next.copy(toc = result.toc)
                        }
                        if (result.reflowReady && !state.pdfReflowReady) {
                            next = next.copy(pdfReflowReady = true)
                        }
                        // If user is in REFLOW mode, load text (extract if needed)
                        if (settings.value.pdfViewMode == PdfViewMode.REFLOW && next.pageContent.isBlank()) {
                            try {
                                val loaded = withTimeoutOrNull(60_000L) {
                                    withContext(Dispatchers.IO) { pdfReader.loadReflowText() }
                                } ?: false
                                if (loaded) {
                                    val content = pdfReader.getPageContent(0)
                                    if (content.isNotEmpty()) {
                                        next = next.copy(
                                            pdfReflowReady = true,
                                            pageContent = content,
                                            scrollToCharOffset = pdfReader.charOffsetForPdfPage(state.currentPage)
                                        )
                                    }
                                } else {
                                    // Extraction not possible (low memory, timeout, or no text), fall back
                                    withContext(Dispatchers.IO) {
                                        settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH)
                                    }
                                }
                            } catch (_: OutOfMemoryError) {
                                withContext(Dispatchers.IO) {
                                    settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH)
                                }
                            } catch (_: Exception) {
                                withContext(Dispatchers.IO) {
                                    settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH)
                                }
                            }
                        }
                        if (next != state) {
                            _uiState.value = next
                        }
                    }
                }
            } catch (e: OutOfMemoryError) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = "书籍过大，内存不足。请清除该书缓存后重试。"
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = "Failed to open book: ${e.message}")
            }
        }
    }

    fun goToPage(page: Int, forceScroll: Boolean = false) {
        viewModelScope.launch {
            val state = _uiState.value
            val target = page.coerceIn(0, (state.totalPages - 1).coerceAtLeast(0))
            if (target == state.currentPage && !forceScroll) return@launch

            if (isWebViewScrollFormat()) {
                val progress = if (state.totalPages > 0) (target + 1).toFloat() / state.totalPages else 0f
                val current = _uiState.value
                _uiState.value = current.copy(
                    currentPage = target,
                    scrollToPage = target,
                    scrollRequestId = System.nanoTime()
                )
                withContext(Dispatchers.IO) {
                    current.book?.let { bookRepository.updateReadingProgress(it.id, target, progress) }
                }
                return@launch
            }

            val content = withContext(Dispatchers.IO) {
                reader?.getPageContent(target)
            } ?: return@launch
            val progress = if (state.totalPages > 0) (target + 1).toFloat() / state.totalPages else 0f
            val webUrl = getWebViewUrl(target)
            val current = _uiState.value
            _uiState.value = current.copy(
                currentPage = target,
                pageContent = content,
                webViewFileUrl = webUrl,
                scrollToPage = if (forceScroll || isTxt() || (isPdf() && settings.value.pdfViewMode == PdfViewMode.REFLOW)) target else null
            )
            withContext(Dispatchers.IO) {
                current.book?.let { bookRepository.updateReadingProgress(it.id, target, progress) }
            }
        }
    }

    fun nextPage() { val s = _uiState.value; if (s.currentPage < s.totalPages - 1) goToPage(s.currentPage + 1) }
    fun previousPage() { val s = _uiState.value; if (s.currentPage > 0) goToPage(s.currentPage - 1) }

    fun toggleControls() { _uiState.value = _uiState.value.copy(showControls = !_uiState.value.showControls, showToc = false, showSettings = false) }
    fun toggleToc() { _uiState.value = _uiState.value.copy(showToc = !_uiState.value.showToc, showSettings = false) }
    fun toggleSettings() { _uiState.value = _uiState.value.copy(showSettings = !_uiState.value.showSettings, showToc = false) }
    fun hideOverlays() { _uiState.value = _uiState.value.copy(showControls = false, showToc = false, showSettings = false) }

    fun updateFontSize(size: Int) { viewModelScope.launch { settingsRepository.updateFontSize(size) } }
    fun updateFontFamily(family: ReaderFontFamily) { viewModelScope.launch { settingsRepository.updateFontFamily(family) } }
    fun zoomIn() {
        val next = (settings.value.fontSize + 1).coerceAtMost(60)
        if (next != settings.value.fontSize) updateFontSize(next)
    }
    fun zoomOut() {
        val next = (settings.value.fontSize - 1).coerceAtLeast(12)
        if (next != settings.value.fontSize) updateFontSize(next)
    }
    fun updateLineSpacing(spacing: Float) { viewModelScope.launch { settingsRepository.updateLineSpacing(spacing) } }
    fun updatePageMargin(margin: Int) { viewModelScope.launch { settingsRepository.updatePageMargin(margin) } }
    fun updateParagraphSpacing(spacing: Float) { viewModelScope.launch { settingsRepository.updateParagraphSpacing(spacing) } }
    fun updateFirstLineIndent(indent: Float) { viewModelScope.launch { settingsRepository.updateFirstLineIndent(indent) } }
    fun updateTextAlign(textAlign: ReadingTextAlign) { viewModelScope.launch { settingsRepository.updateTextAlign(textAlign) } }
    fun updatePageMode(mode: PageMode) { viewModelScope.launch { settingsRepository.updatePageMode(mode) } }
    fun updatePdfZoom(zoom: Float) { viewModelScope.launch { settingsRepository.updatePdfZoom(zoom) } }
    fun updatePdfViewMode(mode: PdfViewMode) {
        viewModelScope.launch {
            settingsRepository.updatePdfViewMode(mode)
            // When switching to REFLOW, load text content
            if (mode == PdfViewMode.REFLOW) {
                val pdfReader = reader as? PdfReader ?: return@launch
                // Guard: skip reflow for very large PDFs
                val pageCount = pdfReader.getPdfPageCount()
                if (pageCount > 500) {
                    withContext(Dispatchers.IO) {
                        settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH)
                    }
                    return@launch
                }
                try {
                    val ready = withTimeoutOrNull(60_000L) {
                        withContext(Dispatchers.IO) { pdfReader.loadReflowText() }
                    } ?: false
                    if (ready) {
                        val content = withContext(Dispatchers.IO) { pdfReader.getPageContent(0) }
                        if (content.isEmpty()) {
                            withContext(Dispatchers.IO) { settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH) }
                            return@launch
                        }
                        val state = _uiState.value
                        _uiState.value = state.copy(
                            pdfReflowReady = true,
                            pageContent = content,
                            scrollToCharOffset = pdfReader.charOffsetForPdfPage(state.currentPage)
                        )
                    } else {
                        withContext(Dispatchers.IO) { settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH) }
                    }
                } catch (_: OutOfMemoryError) {
                    withContext(Dispatchers.IO) { settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH) }
                } catch (_: Exception) {
                    withContext(Dispatchers.IO) { settingsRepository.updatePdfViewMode(PdfViewMode.FIT_WIDTH) }
                }
            } else if (mode == PdfViewMode.FIT_WIDTH || mode == PdfViewMode.FIT_PAGE) {
                // Switching back to bitmap mode — restore PDF page count
                val pdfReader = reader as? PdfReader ?: return@launch
                val pageCount = pdfReader.getPdfPageCount()
                val state = _uiState.value
                if (pageCount > 0 && state.totalPages != pageCount) {
                    _uiState.value = state.copy(totalPages = pageCount)
                }
            }
        }
    }
    fun updateTheme(theme: ReadingTheme) { viewModelScope.launch { settingsRepository.updateTheme(theme) } }
    fun updateBrightness(brightness: Float) { viewModelScope.launch { settingsRepository.updateBrightness(brightness) } }
    fun cycleScreenOrientation() {
        val next = settings.value.screenOrientation.next()
        viewModelScope.launch { settingsRepository.updateScreenOrientation(next) }
    }
    fun updateVerticalToHorizontal(enabled: Boolean) { viewModelScope.launch { settingsRepository.updateVerticalToHorizontal(enabled) } }

    fun updateRuntimePageCount(totalPages: Int) {
        val safeTotal = totalPages.coerceAtLeast(1)
        val state = _uiState.value
        val isPdfReflow = isPdf() && settings.value.pdfViewMode == PdfViewMode.REFLOW
        if ((!isTxt() && !isPdfReflow) || state.totalPages == safeTotal) return

        val clampedPage = state.currentPage.coerceIn(0, safeTotal - 1)
        _uiState.value = state.copy(totalPages = safeTotal, currentPage = clampedPage)
        viewModelScope.launch {
            val progress = (clampedPage + 1).toFloat() / safeTotal
            withContext(Dispatchers.IO) {
                state.book?.let { bookRepository.updateReadingProgress(it.id, clampedPage, progress) }
            }
        }
    }

    fun updateCurrentPageSilent(page: Int) {
        val state = _uiState.value
        if (page == state.currentPage) return
        val clamped = page.coerceIn(0, (state.totalPages - 1).coerceAtLeast(0))
        _uiState.value = state.copy(currentPage = clamped)
        viewModelScope.launch {
            val progress = if (state.totalPages > 0) (clamped + 1).toFloat() / state.totalPages else 0f
            withContext(Dispatchers.IO) {
                state.book?.let {
                    bookRepository.updateReadingProgressWithOffset(it.id, clamped, currentScrollOffset, progress)
                }
            }
        }
    }

    /** Save progress with current scroll offset when the reader is paused/closed. */
    fun saveProgressWithOffset() {
        val state = _uiState.value
        val book = state.book ?: return
        viewModelScope.launch {
            val progress = if (state.totalPages > 0) (state.currentPage + 1).toFloat() / state.totalPages else 0f
            withContext(Dispatchers.IO) {
                bookRepository.updateReadingProgressWithOffset(book.id, state.currentPage, currentScrollOffset, progress)
            }
        }
    }

    // ─── Read aloud (TTS) ────────────────────────────────────────────

    val ttsState: StateFlow<TtsState> = tts.state
    private var ttsSource: TtsSource? = null

    /** Start reading aloud from the current position. */
    fun startTts() {
        val state = _uiState.value
        val book = state.book ?: return
        val r = reader ?: return
        if (tts.state.value.preparing) return
        viewModelScope.launch {
            tts.setPreparing(true)
            val source = try {
                buildTtsSource(r, state)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            if (source == null) {
                tts.setPreparing(false)
                tts.postMessage("这本书没有可朗读的文字")
                return@launch
            }
            ttsSource = source
            tts.start(source, book.title)
        }
    }

    fun ttsTogglePlayPause() = tts.togglePlayPause()
    fun ttsNext() = tts.next()
    fun ttsPrevious() = tts.previous()
    fun ttsStop() = tts.stop()
    fun ttsCycleRate() = tts.cycleRate()
    fun ttsCycleSleepTimer() = tts.cycleSleepTimer()
    fun ttsClearMessage() = tts.clearMessage()

    fun consumePdfJump() {
        if (_uiState.value.pdfJumpRequest != null) {
            _uiState.update { it.copy(pdfJumpRequest = null) }
        }
    }

    private suspend fun buildTtsSource(r: BookReader, state: ReaderUiState): TtsSource? {
        return when (r) {
            is EpubReader, is MobiReader -> {
                val total = state.totalPages
                SegmentedTtsSource(
                    startSegment = state.currentPage,
                    startOffset = 0,
                    joinLines = false,
                    loadSegment = { i ->
                        if (i in 0 until total) withContext(Dispatchers.IO) { r.getPageContent(i) } else null
                    },
                    onPosition = { segment, start, text, length -> onTtsPosition(segment, start, text, length) }
                )
            }
            is TxtReader -> {
                val text = withContext(Dispatchers.IO) { r.getPageContent(0) }
                if (text.isBlank()) return null
                val ratio = if (settings.value.pageMode == PageMode.PAGE_FLIP && state.totalPages > 0) {
                    state.currentPage.toFloat() / state.totalPages
                } else {
                    currentScrollOffset
                }
                SegmentedTtsSource(
                    startSegment = 0,
                    startOffset = paragraphStart(text, (ratio * text.length).toInt()),
                    joinLines = false,
                    loadSegment = { i -> if (i == 0) text else null },
                    onPosition = { segment, start, chunk, length -> onTtsPosition(segment, start, chunk, length) }
                )
            }
            is PdfReader -> {
                val ready = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(120_000L) { r.loadReflowText() } ?: false
                }
                val text = if (ready) withContext(Dispatchers.IO) { r.getPageContent(0) } else ""
                // No text layer (scanned PDF): recognize pages with OCR instead.
                if (text.isBlank() || text.startsWith("##PDF_PAGE##")) return buildOcrSource(r, state)
                val start = if (settings.value.pdfViewMode == PdfViewMode.REFLOW) {
                    paragraphStart(text, (currentScrollOffset * text.length).toInt())
                } else {
                    r.charOffsetForPdfPage(state.currentPage)
                }
                SegmentedTtsSource(
                    startSegment = 0,
                    startOffset = start,
                    joinLines = true,
                    loadSegment = { i -> if (i == 0) text else null },
                    onPosition = { segment, start, chunk, length -> onTtsPosition(segment, start, chunk, length) }
                )
            }
            else -> null
        }
    }

    // ── OCR for scanned PDFs ──

    private var pdfOcr: PdfOcr? = null
    private val ocrMutex = Mutex()
    private val ocrInFlight: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun buildOcrSource(r: PdfReader, state: ReaderUiState): TtsSource? {
        val count = r.getPdfPageCount()
        if (count <= 0) return null
        val startPage = state.currentPage.coerceIn(0, count - 1)
        // Recognize the first page now, while the "preparing" indicator is shown.
        withContext(Dispatchers.IO) { ocrPage(r, startPage) }
        return SegmentedTtsSource(
            startSegment = startPage,
            startOffset = 0,
            joinLines = true,
            loadSegment = { i ->
                if (i in 0 until count) {
                    val text = withContext(Dispatchers.IO) { ocrPage(r, i) }
                    prefetchOcr(r, i + 1, count)
                    text
                } else {
                    null
                }
            },
            onPosition = { segment, _, _, _ -> followPdfPage(segment) }
        )
    }

    /** Text of one scanned page: from the on-disk cache, or recognized now (one page at a time). */
    private suspend fun ocrPage(r: PdfReader, page: Int): String {
        r.readOcrCache(page)?.let { return it }
        return ocrMutex.withLock {
            r.readOcrCache(page)?.let { return@withLock it }
            val ocr = pdfOcr ?: PdfOcr().also { pdfOcr = it }
            val text = withContext(Dispatchers.Default) {
                val bitmap = r.renderPageForOcr(page, OCR_RENDER_WIDTH) ?: return@withContext null
                try {
                    ocr.recognize(bitmap)
                } catch (_: Exception) {
                    null
                } finally {
                    bitmap.recycle()
                }
            }
            // Only cache real results, so a failed attempt can be retried later.
            if (text != null) r.writeOcrCache(page, text)
            text ?: ""
        }
    }

    /** Recognize the next page in the background so there is no pause at page turns. */
    private fun prefetchOcr(r: PdfReader, page: Int, count: Int) {
        if (page !in 0 until count || !ocrInFlight.add(page)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                ocrPage(r, page)
            } catch (_: Exception) {
            } finally {
                ocrInFlight.remove(page)
            }
        }
    }

    private fun followPdfPage(page: Int) {
        if (page != _uiState.value.currentPage) {
            _uiState.update { it.copy(pdfJumpRequest = page) }
            goToPage(page, forceScroll = true)
        }
    }

    private fun paragraphStart(text: String, pos: Int): Int {
        val p = pos.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        val nl = text.lastIndexOf('\n', p)
        return if (nl < 0) 0 else nl + 1
    }

    /** Sentence being read right now. The reading views highlight it and scroll it into view. */
    private val _ttsSpeaking = MutableStateFlow<TtsSpeaking?>(null)
    val ttsSpeaking: StateFlow<TtsSpeaking?> = _ttsSpeaking.asStateFlow()
    private var speakingSeq = 0L

    init {
        // Remove the highlight when reading aloud ends.
        viewModelScope.launch {
            tts.state.map { it.active }.distinctUntilChanged().collect { active ->
                if (!active) _ttsSpeaking.value = null
            }
        }
    }

    /** Called for every sentence that starts being read. Keeps the reading view in step with it. */
    private fun onTtsPosition(segment: Int, start: Int, text: String, segmentLength: Int) {
        _ttsSpeaking.value = TtsSpeaking(segment, start, text, segmentLength, ++speakingSeq)
        val state = _uiState.value
        when {
            // EPUB/MOBI: change chapter here; the WebView scrolls to the sentence itself.
            isWebViewFormat() -> {
                if (segment != state.currentPage) goToPage(segment, forceScroll = true)
            }
            // TXT page-flip view: change page. The scrolling view follows the sentence itself.
            isTxt() -> {
                if (settings.value.pageMode == PageMode.PAGE_FLIP) {
                    _uiState.update { it.copy(scrollToCharOffset = start) }
                }
            }
            isPdf() -> {
                val pdfReader = reader as? PdfReader ?: return
                // Reflow view scrolls to the sentence itself; the page view needs the page number.
                if (!(settings.value.pdfViewMode == PdfViewMode.REFLOW && state.pdfReflowReady)) {
                    followPdfPage(pdfReader.pageForCharOffset(start))
                }
            }
        }
    }

    override fun onCleared() {
        ttsSource?.let { tts.stop(it) }
        pdfOcr?.close()
        pdfOcr = null
        saveProgressWithOffset()
        super.onCleared()
        reader?.close()
    }
}
