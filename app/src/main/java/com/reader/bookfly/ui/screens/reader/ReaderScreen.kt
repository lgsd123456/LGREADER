package com.reader.bookfly.ui.screens.reader

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.reader.bookfly.tts.TtsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.reader.bookfly.data.model.PageMode
import com.reader.bookfly.data.model.PdfViewMode
import com.reader.bookfly.data.model.ReaderFontFamily
import com.reader.bookfly.data.model.ReadingSettings
import com.reader.bookfly.data.model.ReadingTextAlign
import com.reader.bookfly.data.model.ReadingTheme
import com.reader.bookfly.data.model.ScreenOrientationMode
import com.reader.bookfly.data.model.TocEntry
import com.reader.bookfly.reader.engine.PdfReader

private const val PDF_BASE_FONT_SIZE = 18f

@Composable
fun ReaderScreen(
    onBack: () -> Unit,
    viewModel: ReaderViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val bgColor = Color(settings.theme.backgroundColor)
    val textColor = Color(settings.theme.textColor)
    var pendingPdfTocJump by remember { mutableStateOf<Int?>(null) }
    val hasOverlay = uiState.showSettings || uiState.showToc || uiState.showControls

    val context = LocalContext.current

    // ── Screen orientation (follow system / landscape / portrait) ──
    val activity = remember(context) {
        var c = context
        while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
        c as? android.app.Activity
    }
    LaunchedEffect(settings.screenOrientation) {
        activity?.requestedOrientation = when (settings.screenOrientation) {
            ScreenOrientationMode.AUTO -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ScreenOrientationMode.LANDSCAPE -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ScreenOrientationMode.PORTRAIT -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }
    // Leaving the reader gives orientation control back to the system.
    DisposableEffect(activity) {
        onDispose {
            activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // ── Read aloud (TTS) ──
    val ttsState by viewModel.ttsState.collectAsStateWithLifecycle()
    val speaking by viewModel.ttsSpeaking.collectAsStateWithLifecycle()
    var askedNotificationPermission by rememberSaveable { mutableStateOf(false) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> viewModel.startTts() } // start regardless; the notification is optional
    val onTtsClick = {
        val needsPermission = Build.VERSION.SDK_INT >= 33 && !askedNotificationPermission &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            askedNotificationPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.startTts()
        }
    }
    LaunchedEffect(ttsState.message) {
        ttsState.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.ttsClearMessage()
        }
    }
    // Read-aloud asks the PDF bitmap view to follow along
    LaunchedEffect(uiState.pdfJumpRequest) {
        uiState.pdfJumpRequest?.let {
            pendingPdfTocJump = it
            viewModel.consumePdfJump()
        }
    }

    // Save progress with offset when the composable leaves composition
    DisposableEffect(Unit) {
        onDispose { viewModel.saveProgressWithOffset() }
    }

    BackHandler(enabled = hasOverlay) {
        viewModel.hideOverlays()
    }

    Box(modifier = Modifier.fillMaxSize().background(bgColor)) {
        when {
            uiState.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            uiState.error != null -> ErrorView(error = uiState.error!!, onBack = onBack, modifier = Modifier.align(Alignment.Center))
            else -> {
                if (viewModel.isWebViewFormat()) {
                    EpubWebViewReader(
                        fileUrl = uiState.webViewFileUrl,
                        settings = settings,
                        currentPage = uiState.currentPage,
                        totalPages = uiState.totalPages,
                        scrollToChapter = uiState.scrollToPage,
                        scrollRequestId = uiState.scrollRequestId,
                        restoreOffset = uiState.restoreOffset,
                        continuousScroll = viewModel.isWebViewScrollFormat(),
                        speaking = speaking,
                        onToggleControls = viewModel::toggleControls,
                        onChapterChanged = viewModel::updateCurrentPageSilent,
                        onScrollRequestConsumed = viewModel::consumeScrollRequest,
                        onScrollOffsetChanged = viewModel::updateScrollOffset,
                        onPrevChapter = viewModel::previousPage,
                        onNextChapter = viewModel::nextPage
                    )
                } else {
                    if (viewModel.isPdf() && settings.pdfViewMode == PdfViewMode.REFLOW && uiState.pdfReflowReady && uiState.pageContent.isNotBlank()) {
                        // PDF Reflow mode: extracted text with auto-wrap
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures { offset ->
                                        val third = size.width / 3
                                        if (offset.x > third && offset.x < third * 2) {
                                            viewModel.toggleControls()
                                        }
                                    }
                                }
                        ) {
                            TextContinuousReader(
                                content = uiState.pageContent,
                                currentPage = uiState.currentPage,
                                scrollToPage = uiState.scrollToPage,
                                scrollToCharOffset = uiState.scrollToCharOffset,
                                settings = settings,
                                textColor = textColor,
                                onPageCountChanged = viewModel::updateRuntimePageCount,
                                onPageChanged = viewModel::updateCurrentPageSilent,
                                onScrollRequestConsumed = viewModel::consumeScrollRequest,
                                onFontSizeChange = viewModel::updateFontSize,
                                onScrollOffsetChanged = viewModel::updateScrollOffset,
                                speaking = speaking
                            )
                        }
                    } else if (viewModel.isPdf() && settings.pdfViewMode == PdfViewMode.REFLOW && (!uiState.pdfReflowReady || uiState.pageContent.isBlank())) {
                        // Reflow mode selected but text not yet extracted
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(16.dp))
                                Text("正在提取文字...", color = textColor.copy(alpha = 0.6f), fontSize = 14.sp)
                            }
                        }
                    } else if (viewModel.isPdf()) {
                        PdfScrollView(
                            totalPages = uiState.totalPages,
                            currentPage = uiState.currentPage,
                            settings = settings,
                            pdfReader = viewModel.getPdfReader(),
                            pendingTocJumpPage = pendingPdfTocJump,
                            onTocJumpConsumed = { pendingPdfTocJump = null },
                            onPageChanged = { viewModel.updateCurrentPageSilent(it) },
                            onFontSizeChange = viewModel::updateFontSize,
                            onCenterTap = viewModel::toggleControls
                        )
                    } else {
                        if (settings.pageMode == PageMode.PAGE_FLIP) {
                            TextPageFlipReader(
                                content = uiState.pageContent,
                                currentPage = uiState.currentPage,
                                scrollToPage = uiState.scrollToPage,
                                scrollToCharOffset = uiState.scrollToCharOffset,
                                settings = settings,
                                textColor = textColor,
                                onPageCountChanged = viewModel::updateRuntimePageCount,
                                onPageChanged = viewModel::updateCurrentPageSilent,
                                onScrollRequestConsumed = viewModel::consumeScrollRequest,
                                onCenterTap = viewModel::toggleControls
                            )
                        } else {
                            Box(
                                modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                                    detectTapGestures { offset ->
                                        val third = size.width / 3
                                        if (offset.x > third && offset.x < third * 2) {
                                            viewModel.toggleControls()
                                        }
                                    }
                                }
                            ) {
                                TextContinuousReader(
                                    content = uiState.pageContent,
                                    currentPage = uiState.currentPage,
                                    scrollToPage = uiState.scrollToPage,
                                    scrollToCharOffset = uiState.scrollToCharOffset,
                                    settings = settings,
                                    textColor = textColor,
                                    onPageCountChanged = viewModel::updateRuntimePageCount,
                                    onPageChanged = viewModel::updateCurrentPageSilent,
                                    onScrollRequestConsumed = viewModel::consumeScrollRequest,
                                    onScrollOffsetChanged = viewModel::updateScrollOffset,
                                    speaking = speaking
                                )
                            }
                        }
                    }
                }

                // Page indicator
                Text(
                    "${uiState.currentPage + 1} / ${uiState.totalPages}",
                    color = textColor.copy(alpha = 0.4f), fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                )

                // Top bar
                AnimatedVisibility(visible = uiState.showControls, enter = fadeIn() + slideInVertically(), exit = fadeOut() + slideOutVertically()) {
                    ReaderTopBar(title = uiState.book?.title ?: "", onBack = onBack, onTocClick = viewModel::toggleToc, onSettingsClick = viewModel::toggleSettings)
                }
                // Bottom bar
                AnimatedVisibility(visible = uiState.showControls, enter = fadeIn() + slideInVertically { it }, exit = fadeOut() + slideOutVertically { it }, modifier = Modifier.align(Alignment.BottomCenter)) {
                    ReaderBottomBar(
                        currentPage = uiState.currentPage,
                        totalPages = uiState.totalPages,
                        showZoomControls = viewModel.isPdf(),
                        onPageChange = viewModel::goToPage,
                        onPrevious = viewModel::previousPage,
                        onNext = viewModel::nextPage,
                        onZoomIn = viewModel::zoomIn,
                        onZoomOut = viewModel::zoomOut,
                        ttsActive = ttsState.active || ttsState.preparing,
                        onTtsClick = onTtsClick,
                        screenOrientation = settings.screenOrientation,
                        onOrientationClick = {
                            val next = settings.screenOrientation.next()
                            viewModel.cycleScreenOrientation()
                            Toast.makeText(context, "屏幕方向：${next.label}", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
                // Read-aloud control bar (stays visible while listening)
                AnimatedVisibility(
                    visible = ttsState.active || ttsState.preparing,
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = if (uiState.showControls) 190.dp else 32.dp)
                ) {
                    TtsControlBar(
                        state = ttsState,
                        onPrevious = viewModel::ttsPrevious,
                        onTogglePlay = viewModel::ttsTogglePlayPause,
                        onNext = viewModel::ttsNext,
                        onRate = viewModel::ttsCycleRate,
                        onSleep = viewModel::ttsCycleSleepTimer,
                        onStop = viewModel::ttsStop
                    )
                }
                // TOC
                AnimatedVisibility(visible = uiState.showToc, enter = slideInHorizontally() + fadeIn(), exit = slideOutHorizontally() + fadeOut()) {
                    TocPanel(
                        toc = uiState.toc,
                        currentPage = uiState.currentPage,
                        isTxt = viewModel.isTxt(),
                        onEntryClick = { page, tocIndex ->
                            when {
                                viewModel.isTxt() -> viewModel.jumpToTxtChapter(tocIndex)
                                viewModel.isPdf() && settings.pdfViewMode == PdfViewMode.REFLOW -> {
                                    // In reflow mode, jump by char offset
                                    viewModel.jumpToPdfReflowPage(page)
                                }
                                viewModel.isPdf() -> {
                                    pendingPdfTocJump = page
                                    viewModel.jumpToPdfTocPage(page)
                                }
                                else -> viewModel.goToPage(page, forceScroll = true)
                            }
                            viewModel.hideOverlays()
                        },
                        onDismiss = viewModel::toggleToc
                    )
                }
                // Settings
                AnimatedVisibility(visible = uiState.showSettings, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
                    SettingsPanel(
                        settings = settings,
                        isPdfBitmapMode = viewModel.isPdf() && settings.pdfViewMode != PdfViewMode.REFLOW,
                        isPdf = viewModel.isPdf(),
                        onFontSizeChange = viewModel::updateFontSize,
                        onFontFamilyChange = viewModel::updateFontFamily,
                        onLineSpacingChange = viewModel::updateLineSpacing,
                        onPageMarginChange = viewModel::updatePageMargin,
                        onParagraphSpacingChange = viewModel::updateParagraphSpacing,
                        onFirstLineIndentChange = viewModel::updateFirstLineIndent,
                        onTextAlignChange = viewModel::updateTextAlign,
                        onPageModeChange = viewModel::updatePageMode,
                        onPdfViewModeChange = viewModel::updatePdfViewMode,
                        onThemeChange = viewModel::updateTheme,
                        onBrightnessChange = viewModel::updateBrightness,
                        showVerticalOption = viewModel.isWebViewFormat(),
                        onVerticalToHorizontalChange = viewModel::updateVerticalToHorizontal,
                        onDismiss = viewModel::hideOverlays
                    )
                }
            }
        }
    }
}

// ─── EPUB WebView ────────────────────────────────────────────────────

/** JS → Kotlin bridge for EPUB continuous scroll (chapter tracking & taps). */
private class BookFlyJsBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    var onChapterChanged: (Int) -> Unit = {}

    @JavascriptInterface
    fun reportChapter(index: Int) {
        mainHandler.post { onChapterChanged(index) }
    }
}

/** Detect center-screen tap on WebView without blocking scroll. */
private class MenuTapBridge {
    var onCenterTap: () -> Unit = {}
}

@SuppressLint("ClickableViewAccessibility")
private fun WebView.attachMenuTapListener(bridge: MenuTapBridge) {
    var downX = 0f
    var downY = 0f
    var downTime = 0L
    var moved = false
    var multiTouch = false
    // Use the platform touch slop so a real drag is never treated as a tap.
    val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = System.currentTimeMillis()
                moved = false
                multiTouch = false
                false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = kotlin.math.abs(event.x - downX)
                val dy = kotlin.math.abs(event.y - downY)
                if (dx > touchSlop || dy > touchSlop) moved = true
                false
            }
            MotionEvent.ACTION_UP -> {
                val dx = kotlin.math.abs(event.x - downX)
                val dy = kotlin.math.abs(event.y - downY)
                val isTap = !moved && !multiTouch &&
                    dx <= touchSlop && dy <= touchSlop &&
                    System.currentTimeMillis() - downTime < 350
                if (isTap && v.width > 0) {
                    val third = v.width / 3f
                    if (event.x > third && event.x < third * 2f) {
                        bridge.onCenterTap()
                        return@setOnTouchListener true
                    }
                }
                false
            }
            else -> false
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EpubWebViewReader(
    fileUrl: String,
    settings: ReadingSettings,
    currentPage: Int,
    totalPages: Int,
    scrollToChapter: Int? = null,
    scrollRequestId: Long = 0L,
    restoreOffset: Float = 0f,
    continuousScroll: Boolean = false,
    speaking: TtsSpeaking? = null,
    onToggleControls: () -> Unit,
    onChapterChanged: (Int) -> Unit = {},
    onScrollRequestConsumed: () -> Unit = {},
    onScrollOffsetChanged: (Float) -> Unit = {},
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit
) {
    val pageMode = settings.pageMode
    // Use page-flip mode with HorizontalPager for EPUB
    if (pageMode == PageMode.PAGE_FLIP && !continuousScroll && totalPages > 1) {
        EpubPageFlipReader(
            currentPage = currentPage,
            totalPages = totalPages,
            settings = settings,
            scrollToChapter = scrollToChapter,
            scrollRequestId = scrollRequestId,
            speaking = speaking,
            onToggleControls = onToggleControls,
            onChapterChanged = onChapterChanged,
            onScrollRequestConsumed = onScrollRequestConsumed,
            onPrevChapter = onPrevChapter,
            onNextChapter = onNextChapter
        )
        return
    }

    // Build CSS injection JS string from settings
    val bgHex = remember(settings.theme) { colorToHex(settings.theme.backgroundColor) }
    val txtHex = remember(settings.theme) { colorToHex(settings.theme.textColor) }
    val cssJs = remember(
        settings.fontSize,
        settings.fontFamily,
        settings.lineSpacing,
        settings.pageMargin,
        settings.paragraphSpacing,
        settings.firstLineIndent,
        settings.textAlign,
        settings.verticalToHorizontal,
        bgHex,
        txtHex,
        continuousScroll
    ) {
        buildCssInjectionJs(settings, bgHex, txtHex, continuousScroll)
    }

    val scrollBridgeJs = remember(continuousScroll) {
        if (continuousScroll) SCROLL_TRACKING_JS else TAP_DETECTION_JS
    }

    // Stable callbacks via lambda references (no object allocation in remember)
    val currentOnToggle by rememberUpdatedState(onToggleControls)
    val currentOnPrev by rememberUpdatedState(onPrevChapter)
    val currentOnNext by rememberUpdatedState(onNextChapter)
    val currentOnChapter by rememberUpdatedState(onChapterChanged)
    val currentOnScrollConsumed by rememberUpdatedState(onScrollRequestConsumed)
    val currentOnScrollOffset by rememberUpdatedState(onScrollOffsetChanged)

    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var loadedUrl by remember { mutableStateOf("") }
    var pageReady by remember { mutableStateOf(false) }
    val jsBridge = remember { BookFlyJsBridge() }

    SideEffect {
        jsBridge.onChapterChanged = { currentOnChapter(it) }
    }

    val menuTapBridge = remember { MenuTapBridge() }
    SideEffect { menuTapBridge.onCenterTap = currentOnToggle }

    val setPageReady = { pageReady = true }
    val currentSetPageReady by rememberUpdatedState(newValue = setPageReady)
    val cssJsState by rememberUpdatedState(cssJs)
    val scrollBridgeJsState by rememberUpdatedState(scrollBridgeJs)

    fun injectReaderScripts(view: WebView?) {
        view ?: return
        view.evaluateJavascript(cssJsState, null)
        view.evaluateJavascript(VERTICAL_SETUP_JS, null)
        view.evaluateJavascript(TTS_HIGHLIGHT_JS, null)
        if (scrollBridgeJsState.isNotBlank()) {
            view.evaluateJavascript(scrollBridgeJsState, null)
        }
        // Inject scroll offset tracking
        view.evaluateJavascript(SCROLL_OFFSET_JS, null)
    }

    fun scrollToChapterIndex(view: WebView?, chapter: Int, onDone: () -> Unit = {}) {
        view ?: return
        val js = """
            (function() {
                var el = document.getElementById('bookfly-chapter-$chapter');
                if (!el) return -1;
                var top = 0;
                var node = el;
                while (node) {
                    top += node.offsetTop || 0;
                    node = node.offsetParent;
                }
                return Math.round(top);
            })();
        """.trimIndent()
        view.evaluateJavascript(js) { result ->
            val top = result?.trim()?.removeSurrounding("\"")?.toDoubleOrNull()?.toInt()
                ?: result?.trim()?.toIntOrNull()
            view.post {
                if (top != null && top >= 0) {
                    view.scrollTo(0, top)
                } else {
                    view.evaluateJavascript(
                        """
                        (function() {
                            var el = document.getElementById('bookfly-chapter-$chapter');
                            if (!el) return;
                            window.scrollTo(0, el.offsetTop || 0);
                        })();
                        """.trimIndent(),
                        null
                    )
                }
                onDone()
            }
        }
    }

    // Load book (once for continuous scroll, per chapter otherwise)
    LaunchedEffect(fileUrl) {
        val wv = webViewInstance
        if (wv != null && fileUrl.isNotBlank() && fileUrl != loadedUrl) {
            pageReady = false
            wv.loadUrl(fileUrl)
            loadedUrl = fileUrl
        }
    }

    // Re-inject CSS when settings change (without reloading page)
    LaunchedEffect(cssJs, pageReady) {
        if (pageReady) {
            injectReaderScripts(webViewInstance)
        }
    }

    // Read aloud: highlight the sentence being spoken and keep it on screen
    LaunchedEffect(speaking, pageReady, currentPage) {
        if (!pageReady) return@LaunchedEffect
        buildSpeakJs(speaking, currentPage)?.let { webViewInstance?.evaluateJavascript(it, null) }
    }

    // Restore scroll offset after page loads
    var offsetRestored by remember { mutableStateOf(false) }
    LaunchedEffect(pageReady, restoreOffset) {
        if (pageReady && !offsetRestored && restoreOffset > 0f) {
            delay(100)
            webViewInstance?.evaluateJavascript(
                """
                (function() {
                    var maxScroll = document.documentElement.scrollHeight - window.innerHeight;
                    if (maxScroll > 0) window.scrollTo(0, Math.round(maxScroll * $restoreOffset));
                })();
                """.trimIndent(),
                null
            )
            offsetRestored = true
        }
    }

    // TOC / slider / restore — scroll to chapter inside the merged document
    LaunchedEffect(scrollToChapter, scrollRequestId, pageReady) {
        val target = scrollToChapter ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        delay(50)
        scrollToChapterIndex(webViewInstance, target) {
            currentOnScrollConsumed()
        }
    }

    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                this.settings.javaScriptEnabled = true
                this.settings.allowFileAccess = true
                this.settings.allowContentAccess = true
                this.settings.domStorageEnabled = true
                this.settings.useWideViewPort = false
                this.settings.loadWithOverviewMode = true
                this.settings.builtInZoomControls = false
                this.settings.setSupportZoom(false)
                isVerticalScrollBarEnabled = true
                isHorizontalScrollBarEnabled = false
                overScrollMode = android.view.View.OVER_SCROLL_NEVER
                setBackgroundColor(android.graphics.Color.TRANSPARENT)

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.let { injectReaderScripts(it) }
                        currentSetPageReady()
                    }
                }

                if (continuousScroll) {
                    addJavascriptInterface(jsBridge, "BookFly")
                    attachMenuTapListener(menuTapBridge)
                }

                // Chapter-flip mode: tap zones
                webChromeClient = object : WebChromeClient() {
                    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                        when (message) {
                            "BOOKFLY_CENTER" -> currentOnToggle()
                            "BOOKFLY_PREV" -> currentOnPrev()
                            "BOOKFLY_NEXT" -> currentOnNext()
                            else -> {
                                // Scroll offset report
                                if (message?.startsWith("BOOKFLY_OFFSET:") == true) {
                                    val offset = message.removePrefix("BOOKFLY_OFFSET:").toFloatOrNull()
                                    if (offset != null) currentOnScrollOffset(offset)
                                }
                            }
                        }
                        result?.confirm()
                        return true
                    }
                }

                if (fileUrl.isNotBlank()) {
                    loadUrl(fileUrl)
                    loadedUrl = fileUrl
                }
                webViewInstance = this
            }
        },
        update = { /* handled by LaunchedEffect */ },
        modifier = Modifier.fillMaxSize()
    )
}

// ─── EPUB Page-Flip Mode (HorizontalPager) ──────────────────────────

@Composable
private fun EpubPageFlipReader(
    currentPage: Int,
    totalPages: Int,
    settings: ReadingSettings,
    scrollToChapter: Int?,
    scrollRequestId: Long,
    speaking: TtsSpeaking?,
    onToggleControls: () -> Unit,
    onChapterChanged: (Int) -> Unit,
    onScrollRequestConsumed: () -> Unit,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit
) {
    val pagerState = rememberPagerState(initialPage = currentPage) { totalPages }

    // Sync pager with external navigation (TOC, slider)
    LaunchedEffect(scrollToChapter, scrollRequestId) {
        val target = scrollToChapter ?: return@LaunchedEffect
        if (target in 0 until totalPages) {
            pagerState.animateScrollToPage(target)
            onScrollRequestConsumed()
        }
    }

    // Report page changes back to ViewModel
    LaunchedEffect(pagerState.currentPage) {
        onChapterChanged(pagerState.currentPage)
    }

    // Chapters in vertical writing turn pages inside the WebView, so the pager must not steal their swipes.
    val verticalPages = remember { mutableStateMapOf<Int, Boolean>() }
    val pagerScope = rememberCoroutineScope()

    HorizontalPager(
        state = pagerState,
        userScrollEnabled = verticalPages[pagerState.currentPage] != true,
        modifier = Modifier.fillMaxSize()
    ) { page ->
        // Each page is a self-contained WebView for one chapter
        EpubPageContent(
            page = page,
            settings = settings,
            speaking = speaking,
            onToggleControls = onToggleControls,
            onVertical = { verticalPages[page] = it },
            onPrevChapter = {
                pagerScope.launch {
                    if (pagerState.currentPage > 0) pagerState.animateScrollToPage(pagerState.currentPage - 1)
                }
            },
            onNextChapter = {
                pagerScope.launch {
                    if (pagerState.currentPage < totalPages - 1) pagerState.animateScrollToPage(pagerState.currentPage + 1)
                }
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EpubPageContent(
    page: Int,
    settings: ReadingSettings,
    speaking: TtsSpeaking?,
    onToggleControls: () -> Unit,
    onVertical: (Boolean) -> Unit,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit
) {
    // We need the ViewModel to get URLs — access it from the composition context
    val viewModel: ReaderViewModel = hiltViewModel()
    val fileUrl = remember(page) {
        when (val r = viewModel.reader()) {
            is com.reader.bookfly.reader.engine.EpubReader -> r.getChapterFileUrl(page)
            is com.reader.bookfly.reader.engine.MobiReader -> r.getChapterFileUrl(page)
            else -> ""
        }
    }

    val bgHex = remember(settings.theme) { colorToHex(settings.theme.backgroundColor) }
    val txtHex = remember(settings.theme) { colorToHex(settings.theme.textColor) }
    val cssJs = remember(settings.fontSize, settings.fontFamily, settings.lineSpacing, settings.pageMargin, settings.paragraphSpacing, settings.firstLineIndent, settings.textAlign, settings.verticalToHorizontal, bgHex, txtHex) {
        buildCssInjectionJs(settings, bgHex, txtHex, false)
    }

    val currentOnToggle by rememberUpdatedState(onToggleControls)
    val currentOnVertical by rememberUpdatedState(onVertical)
    val currentOnPrev by rememberUpdatedState(onPrevChapter)
    val currentOnNext by rememberUpdatedState(onNextChapter)
    var webView by remember { mutableStateOf<WebView?>(null) }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(cssJs) {
        webView?.evaluateJavascript(cssJs, null)
        webView?.evaluateJavascript(VERTICAL_SETUP_JS, null)
    }

    // Read aloud: highlight the sentence being spoken and keep it on screen
    LaunchedEffect(speaking, loaded) {
        if (!loaded) return@LaunchedEffect
        buildSpeakJs(speaking, page)?.let { webView?.evaluateJavascript(it, null) }
    }

    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                this.settings.javaScriptEnabled = true
                this.settings.allowFileAccess = true
                this.settings.allowContentAccess = true
                this.settings.domStorageEnabled = true
                this.settings.useWideViewPort = false
                this.settings.loadWithOverviewMode = true
                this.settings.builtInZoomControls = false
                this.settings.setSupportZoom(false)
                isVerticalScrollBarEnabled = true
                isHorizontalScrollBarEnabled = false
                overScrollMode = android.view.View.OVER_SCROLL_NEVER
                setBackgroundColor(android.graphics.Color.TRANSPARENT)

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(cssJs, null)
                        view?.evaluateJavascript(VERTICAL_SETUP_JS, null)
                        view?.evaluateJavascript(TTS_HIGHLIGHT_JS, null)
                        loaded = true
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                        when (message) {
                            "BOOKFLY_CENTER" -> currentOnToggle()
                            "BOOKFLY_VERTICAL" -> currentOnVertical(true)
                            "BOOKFLY_HORIZONTAL" -> currentOnVertical(false)
                            "BOOKFLY_PREV" -> currentOnPrev()
                            "BOOKFLY_NEXT" -> currentOnNext()
                        }
                        result?.confirm()
                        return true
                    }
                }

                if (fileUrl.isNotBlank()) loadUrl(fileUrl)
                webView = this
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}

private fun colorToHex(colorLong: Long): String {
    return "#%02X%02X%02X".format(
        (colorLong shr 16 and 0xFF).toInt(),
        (colorLong shr 8 and 0xFF).toInt(),
        (colorLong and 0xFF).toInt()
    )
}

private fun buildCssInjectionJs(
    settings: ReadingSettings,
    bgColor: String,
    textColor: String,
    continuousScroll: Boolean = false
): String {
    val textAlign = when (settings.textAlign) {
        ReadingTextAlign.START -> "left"
        ReadingTextAlign.JUSTIFY -> "justify"
    }
    val fontFamily = settings.fontFamily.cssName
    return """
    (function() {
        var old = document.getElementById('bookfly-style');
        if (old) old.remove();
        var s = document.createElement('style');
        s.id = 'bookfly-style';
        s.textContent = `
            html {
                background-color: $bgColor !important;
                color: $textColor !important;
                font-size: ${settings.fontSize}px !important;
                -webkit-text-size-adjust: none !important;
                ${if (continuousScroll) "overflow-y: auto !important; height: auto !important; -webkit-overflow-scrolling: touch;" else ""}
            }
            body {
                background-color: $bgColor !important;
                color: $textColor !important;
                font-size: ${settings.fontSize}px !important;
                line-height: ${settings.lineSpacing} !important;
                padding: 24px ${settings.pageMargin}px !important;
                margin: 0 !important;
                word-wrap: break-word;
                overflow-wrap: break-word;
                font-family: $fontFamily;
                ${if (continuousScroll) "overflow: visible !important; height: auto !important; min-height: 100vh;" else ""}
            }
            .bookfly-chapter { margin-bottom: 2em; }
            * {
                max-width: 100% !important;
                box-sizing: border-box !important;
                -webkit-text-size-adjust: none !important;
            }
            ${if (settings.verticalToHorizontal) "html, body, * { writing-mode: horizontal-tb !important; -webkit-writing-mode: horizontal-tb !important; text-orientation: mixed !important; }" else ""}
            body, body p, body div, body span, body section, body article, body li, body td, body th {
                font-size: ${settings.fontSize}px !important;
                line-height: ${settings.lineSpacing} !important;
                font-family: $fontFamily;
            }
            p {
                margin: ${settings.paragraphSpacing}em 0;
                text-indent: ${settings.firstLineIndent}em;
                text-align: $textAlign;
            }
            h1, h2, h3, h4, h5, h6 {
                color: $textColor !important;
                text-indent: 0 !important;
                line-height: 1.3 !important;
                margin-top: 1.2em;
                margin-bottom: 0.5em;
            }
            h1 { font-size: 1.5em; text-align: center; }
            h2 { font-size: 1.3em; }
            h3 { font-size: 1.15em; }
            a { color: $textColor !important; text-decoration: none; }
            img, svg, video {
                max-width: 100% !important;
                height: auto !important;
                display: block;
                margin: 1em auto;
            }
            blockquote {
                margin: 1em 0;
                padding: 0.5em 1em;
                border-left: 3px solid ${textColor}44;
                text-indent: 0 !important;
            }
            pre, code {
                font-size: 0.85em;
                overflow-x: auto;
            }
            pre { padding: 12px; margin: 1em 0; }
            table { width: 100%; border-collapse: collapse; margin: 1em 0; }
            td, th { padding: 6px 10px; border: 1px solid ${textColor}22; }
            hr { border: none; border-top: 1px solid ${textColor}22; margin: 2em 0; }
            ul, ol { padding-left: 2em; margin: 0.8em 0; text-indent: 0 !important; }
            li { margin: 0.3em 0; text-indent: 0 !important; }
        `;
        document.head.appendChild(s);
    })();
    """.trimIndent()
}

// JS for chapter navigation: tap left = prev chapter, tap right = next chapter, center = menu.
// Anti-mis-tap: track the whole finger path (touchmove), use a strict slop threshold, reject
// multi-touch, and ignore taps briefly after any scroll so a scroll flick can't turn the page.
private const val TAP_DETECTION_JS = """
(function() {
    if (window._bookflyTapInit) return;
    window._bookflyTapInit = true;
    var sx=0, sy=0, st=0;
    var maxMove=0;        // max distance from the start point during the gesture
    var moved=false;      // becomes true once the finger travels past the slop
    var multiTouch=false; // becomes true if a second finger touches (pinch/scroll)
    var lastScroll=0;     // timestamp of the most recent scroll

    // A tap must not travel more than ~10 CSS px in any direction.
    var TAP_SLOP = 10;
    // Max duration for a tap (ms).
    var TAP_MAX_DT = 350;
    // Ignore taps within this window after the page last scrolled (ms).
    var SCROLL_GUARD = 350;

    window.addEventListener('scroll', function() {
        lastScroll = Date.now();
    }, {passive:true});

    document.addEventListener('touchstart', function(e) {
        if (e.touches.length > 1) { multiTouch = true; return; }
        sx = e.touches[0].clientX;
        sy = e.touches[0].clientY;
        st = Date.now();
        maxMove = 0;
        moved = false;
        multiTouch = false;
    }, {passive:true});

    document.addEventListener('touchmove', function(e) {
        if (e.touches.length > 1) { multiTouch = true; return; }
        var dx = e.touches[0].clientX - sx;
        var dy = e.touches[0].clientY - sy;
        var dist = Math.max(Math.abs(dx), Math.abs(dy));
        if (dist > maxMove) maxMove = dist;
        if (maxMove > TAP_SLOP) moved = true;
    }, {passive:true});

    document.addEventListener('touchend', function(e) {
        // Vertical-writing chapters have their own page turning (VERTICAL_SETUP_JS).
        if (window._bookflyVertical) return;
        var dt = Date.now() - st;
        var sinceScroll = Date.now() - lastScroll;
        // Reject: finger moved too far, multi-touch, too slow, or too soon after a scroll.
        if (moved || multiTouch || maxMove > TAP_SLOP || dt >= TAP_MAX_DT || sinceScroll < SCROLL_GUARD) {
            return;
        }
        var x = e.changedTouches[0].clientX;
        var w = window.innerWidth;
        if (x < w * 0.25) { alert('BOOKFLY_PREV'); }
        else if (x > w * 0.75) { alert('BOOKFLY_NEXT'); }
        else { alert('BOOKFLY_CENTER'); }
    }, {passive:true});
})();
"""

// Vertical writing (writing-mode: vertical-rl, e.g. Japanese / traditional Chinese books).
// Text runs top to bottom, columns run right to left, so the chapter overflows horizontally.
// Native scrolling is turned off and replaced by page turns:
//   swipe left-to-right or tap the LEFT edge = forward, swipe right-to-left or tap the RIGHT edge = back,
//   tap the middle = menu. Past the first/last page it moves to the previous/next chapter.
// Safe to run repeatedly (e.g. after the style is re-injected on a settings change).
private const val VERTICAL_SETUP_JS = """
(function() {
    function isVert(el) {
        var c = window.getComputedStyle(el);
        return ((c.writingMode || '') + ' ' + (c.webkitWritingMode || '')).indexOf('vertical') >= 0;
    }
    var vertical = isVert(document.documentElement) || (document.body && isVert(document.body));
    if (!vertical && document.body) {
        // Some books set the writing mode on a wrapper or on the paragraphs instead of <body>.
        var els = document.body.querySelectorAll('div, section, article, p, h1, h2, h3, span');
        for (var i = 0; i < els.length && i < 60; i++) {
            if (isVert(els[i])) { vertical = true; break; }
        }
    }
    var wasVertical = !!window._bookflyVertical;
    window._bookflyVertical = vertical;
    var old = document.getElementById('bookfly-vertical-style');
    if (old) old.remove();
    if (!vertical) {
        if (wasVertical) {
            window.scrollTo(0, 0);
            alert('BOOKFLY_HORIZONTAL');
        }
        return;
    }

    var s = document.createElement('style');
    s.id = 'bookfly-vertical-style';
    s.textContent = 'html { overflow: hidden !important; height: 100% !important; scroll-behavior: auto !important; max-width: none !important; } ' +
        'body { height: 100vh !important; max-width: none !important; box-sizing: border-box !important; padding: 32px 20px !important; }';
    document.head.appendChild(s);
    if (!wasVertical) alert('BOOKFLY_VERTICAL');

    if (window._bookflyVertInit) return;
    window._bookflyVertInit = true;

    function lineSize() {
        var c = window.getComputedStyle(document.body);
        var lh = parseFloat(c.lineHeight);
        if (!lh || isNaN(lh)) lh = (parseFloat(c.fontSize) || 16) * 1.8;
        return lh;
    }
    function turn(forward) {
        // Keep ~2 columns of overlap so a column cut at the edge is shown whole on the next page.
        var step = Math.max(window.innerWidth * 0.5, window.innerWidth - 2 * lineSize());
        var before = window.scrollX;
        window.scrollBy(forward ? -step : step, 0);
        if (Math.abs(window.scrollX - before) < 2) {
            alert(forward ? 'BOOKFLY_NEXT' : 'BOOKFLY_PREV');
        }
    }

    var sx = 0, sy = 0, st = 0, maxMove = 0, multi = false;
    document.addEventListener('touchstart', function(e) {
        if (e.touches.length > 1) { multi = true; return; }
        sx = e.touches[0].clientX; sy = e.touches[0].clientY; st = Date.now();
        maxMove = 0; multi = false;
    }, {passive: true});
    document.addEventListener('touchmove', function(e) {
        if (e.touches.length > 1) { multi = true; return; }
        var d = Math.max(Math.abs(e.touches[0].clientX - sx), Math.abs(e.touches[0].clientY - sy));
        if (d > maxMove) maxMove = d;
    }, {passive: true});
    document.addEventListener('touchend', function(e) {
        if (multi || !window._bookflyVertical) return;
        var t = e.changedTouches[0];
        var dx = t.clientX - sx, dy = t.clientY - sy, dt = Date.now() - st;
        if (Math.abs(dx) > 40 && Math.abs(dx) > Math.abs(dy) * 1.3 && dt < 900) {
            turn(dx > 0);
            return;
        }
        if (maxMove > 10 || dt >= 350) return;
        var w = window.innerWidth;
        if (t.clientX < w * 0.3) turn(true);
        else if (t.clientX > w * 0.7) turn(false);
        else alert('BOOKFLY_CENTER');
    }, {passive: true});
})();
"""

// Read-aloud support inside a chapter: find the sentence being spoken, highlight it and scroll it
// into view. Whitespace is ignored when matching, so line breaks / indentation in the HTML don't matter.
private const val TTS_HIGHLIGHT_JS = """
(function() {
    if (window.bookflySpeak) return;
    var index = null;

    function build() {
        var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
            acceptNode: function(n) {
                var p = n.parentNode;
                if (!p) return NodeFilter.FILTER_REJECT;
                var t = p.nodeName;
                if (t === 'SCRIPT' || t === 'STYLE' || t === 'NOSCRIPT') return NodeFilter.FILTER_REJECT;
                return NodeFilter.FILTER_ACCEPT;
            }
        });
        var parts = [], entries = [], total = 0, n;
        while ((n = walker.nextNode())) {
            var s = n.nodeValue, chars = [], offs = [];
            for (var i = 0; i < s.length; i++) {
                if (!/\s/.test(s.charAt(i))) { chars.push(s.charAt(i)); offs.push(i); }
            }
            if (!chars.length) continue;
            entries.push({ node: n, start: total, offs: offs });
            parts.push(chars.join(''));
            total += chars.length;
        }
        return { text: parts.join(''), entries: entries };
    }

    function locate(idx, pos, isEnd) {
        var e = idx.entries, lo = 0, hi = e.length - 1;
        while (lo < hi) {
            var mid = (lo + hi + 1) >> 1;
            if (e[mid].start <= pos) lo = mid; else hi = mid - 1;
        }
        var entry = e[lo];
        var raw = entry.offs[Math.min(pos - entry.start, entry.offs.length - 1)];
        return { node: entry.node, offset: isEnd ? raw + 1 : raw };
    }

    function ensureStyle() {
        if (document.getElementById('bookfly-tts-style')) return;
        var s = document.createElement('style');
        s.id = 'bookfly-tts-style';
        s.textContent = '::highlight(bookfly-tts) { background-color: rgba(255, 193, 7, 0.5); }';
        document.head.appendChild(s);
    }

    function show(range) {
        if (window.CSS && CSS.highlights && window.Highlight) {
            ensureStyle();
            CSS.highlights.set('bookfly-tts', new Highlight(range));
        } else {
            var sel = window.getSelection();
            sel.removeAllRanges();
            sel.addRange(range);
        }
    }

    function scrollIntoComfortableView(range) {
        var rects = range.getClientRects();
        if (!rects.length) return;
        if (window._bookflyVertical) {
            // Vertical writing: columns run right to left, keep the start of the sentence near the right edge.
            var W = window.innerWidth, right = -1e9, left = 1e9;
            for (var i = 0; i < rects.length; i++) { right = Math.max(right, rects[i].right); left = Math.min(left, rects[i].left); }
            if (right > W * 0.97 || left < W * 0.03) {
                window.scrollBy({ left: right - W * 0.88, top: 0, behavior: 'smooth' });
            }
        } else {
            var H = window.innerHeight;
            var top = rects[0].top, bottom = rects[rects.length - 1].bottom;
            if (top < H * 0.08 || bottom > H * 0.78) {
                window.scrollBy({ top: top - H * 0.22, left: 0, behavior: 'smooth' });
            }
        }
    }

    window.bookflySpeak = function(needle, ratio) {
        if (!document.body) return;
        if (!index) index = build();
        var nd = needle.replace(/\s+/g, '');
        if (!nd) return;
        var from = Math.max(0, Math.floor(ratio * index.text.length) - 4000);
        var pos = index.text.indexOf(nd, from);
        if (pos < 0) pos = index.text.indexOf(nd);
        if (pos < 0) {
            // Text differs slightly from the page (e.g. special characters): match on the beginning only.
            nd = nd.substring(0, Math.min(24, nd.length));
            pos = index.text.indexOf(nd, from);
            if (pos < 0) pos = index.text.indexOf(nd);
            if (pos < 0) return;
        }
        var a = locate(index, pos, false), b = locate(index, pos + nd.length - 1, true);
        var range = document.createRange();
        range.setStart(a.node, a.offset);
        range.setEnd(b.node, b.offset);
        show(range);
        scrollIntoComfortableView(range);
    };

    window.bookflyClearSpeak = function() {
        if (window.CSS && CSS.highlights) CSS.highlights.delete('bookfly-tts');
        var sel = window.getSelection();
        if (sel) sel.removeAllRanges();
    };
})();
"""

/** JS to run for the sentence being read aloud in the chapter [segment]; null if it's another chapter. */
private fun buildSpeakJs(speaking: TtsSpeaking?, segment: Int): String? {
    if (speaking == null) return "window.bookflyClearSpeak && window.bookflyClearSpeak();"
    if (speaking.segment != segment) return null
    val ratio = if (speaking.segmentLength > 0) speaking.start.toDouble() / speaking.segmentLength else 0.0
    return "window.bookflySpeak && window.bookflySpeak(${org.json.JSONObject.quote(speaking.text)}, $ratio);"
}

// EPUB continuous scroll: track visible chapter while scrolling
private const val SCROLL_TRACKING_JS = """
(function() {
    if (window._bookflyScrollInit) return;
    window._bookflyScrollInit = true;
    var lastChapter = -1;
    var timer = null;
    function reportChapter() {
        var chapters = document.querySelectorAll('.bookfly-chapter');
        if (!chapters.length) return;
        var current = 0;
        for (var i = 0; i < chapters.length; i++) {
            var rect = chapters[i].getBoundingClientRect();
            if (rect.top <= window.innerHeight * 0.35) current = i;
        }
        if (current !== lastChapter) {
            lastChapter = current;
            BookFly.reportChapter(current);
        }
    }
    window.addEventListener('scroll', function() {
        clearTimeout(timer);
        timer = setTimeout(reportChapter, 120);
    }, {passive: true});
    reportChapter();
})();
"""

// JS to track scroll offset for fine-grained progress saving
private const val SCROLL_OFFSET_JS = """
(function() {
    if (window._bookflyOffsetInit) return;
    window._bookflyOffsetInit = true;
    var timer = null;
    window.addEventListener('scroll', function() {
        clearTimeout(timer);
        timer = setTimeout(function() {
            var maxScroll = document.documentElement.scrollHeight - window.innerHeight;
            if (maxScroll > 0) {
                var ratio = (window.scrollY / maxScroll).toFixed(4);
                alert('BOOKFLY_OFFSET:' + ratio);
            }
        }, 500);
    }, {passive: true});
})();
"""

// ─── PDF Reflow (text layer, zoom + auto wrap) ─────────────────────

// ─── PDF Bitmap Scroll (scan / fallback) with Dark Mode ─────────────

@Composable
private fun PdfScrollView(
    totalPages: Int,
    currentPage: Int,
    settings: ReadingSettings,
    pdfReader: PdfReader?,
    pendingTocJumpPage: Int?,
    onTocJumpConsumed: () -> Unit,
    onPageChanged: (Int) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    onCenterTap: () -> Unit
) {
    if (pdfReader == null || totalPages == 0) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    // FIT_PAGE mode: show one full page per screen, swipe left/right to turn pages
    if (settings.pdfViewMode == PdfViewMode.FIT_PAGE) {
        PdfFitPageView(
            totalPages = totalPages,
            currentPage = currentPage,
            settings = settings,
            pdfReader = pdfReader,
            pendingTocJumpPage = pendingTocJumpPage,
            onTocJumpConsumed = onTocJumpConsumed,
            onPageChanged = onPageChanged,
            onFontSizeChange = onFontSizeChange,
            onCenterTap = onCenterTap
        )
        return
    }

    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val screenWidthPx = with(density) { screenWidthDp.roundToPx() }

    // Committed zoom: the level that triggers actual bitmap re-render
    val committedZoom = (settings.fontSize / PDF_BASE_FONT_SIZE).coerceIn(1.0f, 3.5f)
    val renderWidthPx = (screenWidthPx * committedZoom).toInt()

    // Two-phase zoom: pinchScale is the transient visual scale during gesture.
    // It starts at 1.0 (relative to committed zoom). On gesture end, we commit.
    var pinchScale by remember { mutableFloatStateOf(1.0f) }
    // Debounce: commit the zoom after pinch gesture settles (no change for 300ms)
    var pinchTick by remember { mutableStateOf(0L) }

    // When pinchScale stops changing for 300ms, commit the new zoom level
    LaunchedEffect(pinchTick) {
        if (pinchScale == 1.0f) return@LaunchedEffect
        delay(300)
        // Gesture has settled — commit
        val finalZoom = (committedZoom * pinchScale).coerceIn(1.0f, 3.5f)
        val newFontSize = (finalZoom * PDF_BASE_FONT_SIZE).toInt().coerceIn(12, 60)
        pinchScale = 1.0f
        if (newFontSize != settings.fontSize) {
            onFontSizeChange(newFontSize)
        }
    }

    val listState = rememberLazyListState()
    var isJumping by remember { mutableStateOf(false) }
    val isDarkTheme = settings.theme.isDark

    // Horizontal scroll for panning when zoomed beyond screen width
    val horizontalScrollState = rememberScrollState()
    // Track previous zoom to detect transitions and preserve relative scroll position
    var prevZoom by remember { mutableFloatStateOf(1.0f) }
    LaunchedEffect(committedZoom) {
        if (committedZoom > 1.05f && prevZoom <= 1.05f) {
            // First time zooming in: center the view
            kotlinx.coroutines.delay(100)
            val maxScroll = horizontalScrollState.maxValue
            if (maxScroll > 0) {
                horizontalScrollState.scrollTo(maxScroll / 2)
            }
        } else if (committedZoom > 1.05f && prevZoom > 1.05f) {
            // Zoom level changed while already zoomed: preserve relative position
            val maxScroll = horizontalScrollState.maxValue
            if (maxScroll > 0 && prevZoom > 0f) {
                val ratio = if (horizontalScrollState.maxValue > 0) {
                    horizontalScrollState.value.toFloat() / horizontalScrollState.maxValue.coerceAtLeast(1)
                } else 0.5f
                kotlinx.coroutines.delay(50)
                val newMax = horizontalScrollState.maxValue
                if (newMax > 0) {
                    horizontalScrollState.scrollTo((newMax * ratio).toInt())
                }
            }
        } else if (committedZoom <= 1.05f && horizontalScrollState.value > 0) {
            horizontalScrollState.scrollTo(0)
        }
        prevZoom = committedZoom
    }

    // TOC jump
    LaunchedEffect(pendingTocJumpPage) {
        val target = pendingTocJumpPage ?: return@LaunchedEffect
        if (target in 0 until totalPages) {
            isJumping = true
            listState.scrollToItem(target)
            onTocJumpConsumed()
            isJumping = false
        }
    }

    // Slider jump
    LaunchedEffect(currentPage) {
        if (isJumping) return@LaunchedEffect
        val firstVisible = listState.firstVisibleItemIndex
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: firstVisible
        if (currentPage < firstVisible || currentPage > lastVisible) {
            isJumping = true
            listState.scrollToItem(currentPage)
            isJumping = false
        }
    }

    // Track visible page
    val firstVisiblePage by remember { derivedStateOf { listState.firstVisibleItemIndex } }
    LaunchedEffect(firstVisiblePage) {
        if (!isJumping) {
            onPageChanged(firstVisiblePage)
        }
    }

    // The display width of each page: render at higher res, display at that full width.
    // When committedZoom > 1, the page image is wider than the screen, so we allow horizontal scroll.
    val pageDisplayWidthDp = screenWidthDp * committedZoom

    // Double-tap zoom target: toggle between 1x and 2x
    val doubleTapZoomTarget = 2.0f

    // Effective visual zoom = committed * pinchScale (for graphicsLayer during gesture)
    val effectiveVisualScale = pinchScale

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        // Toggle between 1x and 2x zoom
                        val newZoom = if (committedZoom < 1.5f) doubleTapZoomTarget else 1.0f
                        val newFontSize = (newZoom * PDF_BASE_FONT_SIZE).toInt().coerceIn(12, 60)
                        onFontSizeChange(newFontSize)
                    },
                    onTap = { offset ->
                        val third = size.width / 3
                        if (offset.x > third && offset.x < third * 2) {
                            onCenterTap()
                        }
                    }
                )
            }
            .pointerInput(committedZoom) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (zoom == 1f) return@detectTransformGestures
                    // Update visual scale (graphicsLayer only, no re-render)
                    val newScale = (pinchScale * zoom).coerceIn(
                        // Don't let total zoom go below 1.0 or above 3.5
                        (1.0f / committedZoom).coerceAtLeast(0.3f),
                        (3.5f / committedZoom).coerceAtMost(3.0f)
                    )
                    pinchScale = newScale
                    pinchTick = System.nanoTime()
                }
            }
    ) {
        // Wrap in horizontal scroll when zoomed so user can pan left/right
        val outerModifier = if (committedZoom > 1.05f || pinchScale > 1.05f) {
            Modifier
                .fillMaxSize()
                .horizontalScroll(horizontalScrollState)
        } else {
            Modifier.fillMaxSize()
        }

        Box(modifier = outerModifier) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .width(pageDisplayWidthDp)
                    .then(
                        if (effectiveVisualScale != 1.0f) {
                            Modifier.graphicsLayer {
                                scaleX = effectiveVisualScale
                                scaleY = effectiveVisualScale
                                // Scale from center of viewport
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin.Center
                            }
                        } else {
                            Modifier
                        }
                    )
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                val newZoom = if (committedZoom < 1.5f) doubleTapZoomTarget else 1.0f
                                val newFontSize = (newZoom * PDF_BASE_FONT_SIZE).toInt().coerceIn(12, 60)
                                onFontSizeChange(newFontSize)
                            },
                            onTap = { offset ->
                                val third = size.width / 3
                                if (offset.x > third && offset.x < third * 2) {
                                    onCenterTap()
                                }
                            }
                        )
                    },
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(count = totalPages, key = { it }) { pageIndex ->
                    Column {
                        PdfPageItem(
                            pageIndex = pageIndex,
                            displayWidthDp = pageDisplayWidthDp,
                            renderWidthPx = renderWidthPx,
                            pdfReader = pdfReader,
                            invertColors = isDarkTheme
                        )
                        // Page separator: a visible divider line
                        if (pageIndex < totalPages - 1) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(Color(0xFFBDBDBD))
                            )
                        }
                    }
                }
            }
        }
    }
}

// ─── PDF Fit Page Mode (single page per screen, swipe to turn) ──────

@Composable
private fun PdfFitPageView(
    totalPages: Int,
    currentPage: Int,
    settings: ReadingSettings,
    pdfReader: PdfReader,
    pendingTocJumpPage: Int?,
    onTocJumpConsumed: () -> Unit,
    onPageChanged: (Int) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    onCenterTap: () -> Unit
) {
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    val screenWidthPx = with(density) { screenWidthDp.roundToPx() }
    val isDarkTheme = settings.theme.isDark

    val pagerState = rememberPagerState(initialPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))) { totalPages }

    // TOC jump
    LaunchedEffect(pendingTocJumpPage) {
        val target = pendingTocJumpPage ?: return@LaunchedEffect
        if (target in 0 until totalPages) {
            pagerState.animateScrollToPage(target)
            onTocJumpConsumed()
        }
    }

    // Slider jump
    LaunchedEffect(currentPage) {
        if (currentPage != pagerState.currentPage && currentPage in 0 until totalPages) {
            pagerState.animateScrollToPage(currentPage)
        }
    }

    // Report page changes
    LaunchedEffect(pagerState.currentPage) {
        onPageChanged(pagerState.currentPage)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        // Double-tap switches to fit-width mode (handled via font size bump)
                        val currentZoom = settings.fontSize / PDF_BASE_FONT_SIZE
                        val newFontSize = if (currentZoom < 1.5f) {
                            (2.0f * PDF_BASE_FONT_SIZE).toInt()
                        } else {
                            PDF_BASE_FONT_SIZE.toInt()
                        }
                        onFontSizeChange(newFontSize)
                    },
                    onTap = { offset ->
                        val third = size.width / 3
                        if (offset.x > third && offset.x < third * 2) {
                            onCenterTap()
                        }
                    }
                )
            }
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { pageIndex ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                PdfFitPageItem(
                    pageIndex = pageIndex,
                    screenWidthDp = screenWidthDp,
                    screenHeightDp = screenHeightDp,
                    renderWidthPx = screenWidthPx,
                    pdfReader = pdfReader,
                    invertColors = isDarkTheme
                )
            }
        }
    }
}

@Composable
private fun PdfFitPageItem(
    pageIndex: Int,
    screenWidthDp: Dp,
    screenHeightDp: Dp,
    renderWidthPx: Int,
    pdfReader: PdfReader,
    invertColors: Boolean = false
) {
    var aspectRatio by remember(pageIndex) { mutableFloatStateOf(1.414f) }
    var bitmap by remember(pageIndex, renderWidthPx) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(pageIndex, renderWidthPx) {
        bitmap = null
        val rendered = withContext(Dispatchers.IO) {
            val ratio = pdfReader.getPageAspectRatio(pageIndex)
            val image = pdfReader.renderPage(pageIndex, renderWidthPx)
            ratio to image
        }
        aspectRatio = rendered.first
        bitmap = rendered.second
    }

    // Fit the entire page within the screen: constrain by both width and height
    val pageNaturalHeight = screenWidthDp * aspectRatio
    val (displayWidth, displayHeight) = if (pageNaturalHeight <= screenHeightDp) {
        // Page fits vertically when filling width
        screenWidthDp to pageNaturalHeight
    } else {
        // Page is too tall: constrain by height, shrink width
        val fitWidth = screenHeightDp / aspectRatio
        fitWidth to screenHeightDp
    }

    val renderedBitmap = bitmap
    if (renderedBitmap != null) {
        val displayBitmap = if (invertColors) {
            remember(renderedBitmap) { invertBitmapColors(renderedBitmap) }
        } else {
            renderedBitmap
        }
        Image(
            bitmap = displayBitmap.asImageBitmap(),
            contentDescription = "Page ${pageIndex + 1}",
            modifier = Modifier
                .width(displayWidth)
                .height(displayHeight),
            contentScale = ContentScale.Fit
        )
    } else {
        Box(
            modifier = Modifier
                .width(displayWidth)
                .height(displayHeight)
                .background(Color.White),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun PdfPageItem(
    pageIndex: Int,
    displayWidthDp: Dp,
    renderWidthPx: Int,
    pdfReader: PdfReader,
    invertColors: Boolean = false,
    cropMargins: Boolean = true
) {
    var aspectRatio by remember(pageIndex) { mutableFloatStateOf(1.414f) }
    var bitmap by remember(pageIndex, renderWidthPx) { mutableStateOf<Bitmap?>(null) }
    var cropInsets by remember(pageIndex) { mutableStateOf(PdfReader.CropInsets.NONE) }

    LaunchedEffect(pageIndex, renderWidthPx) {
        bitmap = null
        val rendered = withContext(Dispatchers.IO) {
            val ratio = pdfReader.getPageAspectRatio(pageIndex)
            val insets = if (cropMargins) pdfReader.detectCropMargins(pageIndex) else PdfReader.CropInsets.NONE
            val image = pdfReader.renderPage(pageIndex, renderWidthPx)
            Triple(ratio, image, insets)
        }
        aspectRatio = rendered.first
        bitmap = rendered.second
        cropInsets = rendered.third
    }

    val renderedBitmap = bitmap

    if (renderedBitmap != null) {
        val displayBitmap = if (invertColors) {
            remember(renderedBitmap) { invertBitmapColors(renderedBitmap) }
        } else {
            renderedBitmap
        }

        if (cropMargins && cropInsets.hasMargins) {
            // Crop: calculate the visible content region and display only that part
            val bmpWidth = displayBitmap.width
            val bmpHeight = displayBitmap.height
            val cropLeft = (bmpWidth * cropInsets.left).toInt()
            val cropTop = (bmpHeight * cropInsets.top).toInt()
            val cropRight = (bmpWidth * cropInsets.right).toInt()
            val cropBottom = (bmpHeight * cropInsets.bottom).toInt()
            val contentWidth = (bmpWidth - cropLeft - cropRight).coerceAtLeast(1)
            val contentHeight = (bmpHeight - cropTop - cropBottom).coerceAtLeast(1)

            val croppedBitmap = remember(displayBitmap, cropInsets) {
                Bitmap.createBitmap(displayBitmap, cropLeft, cropTop, contentWidth, contentHeight)
            }
            val croppedAspect = contentHeight.toFloat() / contentWidth.toFloat()
            val croppedDisplayHeight = displayWidthDp * croppedAspect

            Image(
                bitmap = croppedBitmap.asImageBitmap(),
                contentDescription = "Page ${pageIndex + 1}",
                modifier = Modifier
                    .width(displayWidthDp)
                    .height(croppedDisplayHeight),
                contentScale = ContentScale.FillWidth
            )
        } else {
            // No crop: display full page
            val displayHeightDp = displayWidthDp * aspectRatio
            Image(
                bitmap = displayBitmap.asImageBitmap(),
                contentDescription = "Page ${pageIndex + 1}",
                modifier = Modifier
                    .width(displayWidthDp)
                    .height(displayHeightDp),
                contentScale = ContentScale.FillWidth
            )
        }
    } else {
        val displayHeightDp = displayWidthDp * aspectRatio
        Box(
            modifier = Modifier
                .width(displayWidthDp)
                .height(displayHeightDp)
                .background(Color.White),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
        }
    }
}

/** Invert bitmap colors for PDF dark mode reading. */
private fun invertBitmapColors(source: Bitmap): Bitmap {
    val inverted = Bitmap.createBitmap(source.width, source.height, source.config ?: Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(inverted)
    val paint = Paint()
    val colorMatrix = ColorMatrix(
        floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f
        )
    )
    paint.colorFilter = ColorMatrixColorFilter(colorMatrix)
    canvas.drawBitmap(source, 0f, 0f, paint)
    return inverted
}

@Composable
private fun TextContinuousReader(
    content: String,
    currentPage: Int,
    scrollToPage: Int? = null,
    scrollToCharOffset: Int? = null,
    settings: ReadingSettings,
    textColor: Color,
    onPageCountChanged: (Int) -> Unit,
    onPageChanged: (Int) -> Unit,
    onScrollRequestConsumed: () -> Unit = {},
    onFontSizeChange: ((Int) -> Unit)? = null,
    onScrollOffsetChanged: ((Float) -> Unit)? = null,
    speaking: TtsSpeaking? = null
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val listState = rememberLazyListState()
        var restored by remember(content) { mutableStateOf(false) }
        var pinchFontSize by remember(settings.fontSize) { mutableIntStateOf(settings.fontSize) }
        LaunchedEffect(settings.fontSize) { pinchFontSize = settings.fontSize }
        val textStyle = TextStyle(
            color = textColor,
            fontSize = settings.fontSize.sp,
            lineHeight = (settings.fontSize * settings.lineSpacing).sp,
            textAlign = settings.textAlign.toComposeTextAlign()
        )
        // Slightly reduce padding for large fonts so each line fits more text
        val horizontalPadding = if (settings.fontSize > 22) {
            (settings.pageMargin * 0.75f).coerceAtLeast(12f).dp
        } else {
            settings.pageMargin.dp
        }
        val verticalPadding = 32.dp
        val pageWidthPx = (constraints.maxWidth - with(density) { (horizontalPadding * 2).roundToPx() }).coerceAtLeast(1)
        val pageHeightPx = (constraints.maxHeight - with(density) { (verticalPadding * 2).roundToPx() }).coerceAtLeast(1)

        var paragraphs by remember(content) { mutableStateOf<List<String>>(emptyList()) }
        var sourceOffsets by remember(content) { mutableStateOf(IntArray(0)) }

        LaunchedEffect(content, settings.firstLineIndent) {
            if (content.isBlank()) {
                paragraphs = emptyList()
                sourceOffsets = IntArray(0)
                return@LaunchedEffect
            }
            val built = withContext(Dispatchers.Default) {
                buildParagraphsWithSourceOffsetsChunked(
                    content,
                    "　".repeat(settings.firstLineIndent.toInt().coerceIn(0, 3))
                )
            }
            paragraphs = built.first
            sourceOffsets = built.second
            restored = false
        }

        val totalChars = content.length

        val charsPerPage = remember(
            settings.fontSize,
            settings.lineSpacing,
            pageWidthPx,
            pageHeightPx,
            density.density
        ) {
            estimateCharsPerPage(settings, density.density, pageWidthPx, pageHeightPx)
        }
        val estimatedTotalPages = remember(totalChars, charsPerPage) {
            ((totalChars / charsPerPage.toFloat()).toInt() + 1).coerceAtLeast(1)
        }

        LaunchedEffect(estimatedTotalPages) {
            onPageCountChanged(estimatedTotalPages)
        }

        val visiblePage by remember {
            derivedStateOf {
                val offsets = sourceOffsets
                if (offsets.isEmpty() || estimatedTotalPages <= 1) {
                    0
                } else {
                    val idx = listState.firstVisibleItemIndex.coerceIn(0, offsets.size - 1)
                    (offsets[idx] / charsPerPage).coerceIn(0, estimatedTotalPages - 1)
                }
            }
        }

        // Report scroll offset for progress saving
        LaunchedEffect(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) {
            if (paragraphs.isEmpty() || sourceOffsets.isEmpty()) return@LaunchedEffect
            val idx = listState.firstVisibleItemIndex.coerceIn(0, sourceOffsets.size - 1)
            val charPos = sourceOffsets[idx]
            val ratio = if (totalChars > 0) charPos.toFloat() / totalChars else 0f
            onScrollOffsetChanged?.invoke(ratio.coerceIn(0f, 1f))
        }

        // Restore saved reading position on first layout
        LaunchedEffect(paragraphs) {
            if (paragraphs.isEmpty() || restored) return@LaunchedEffect
            scrollToReadingPage(listState, sourceOffsets, charsPerPage, currentPage)
            restored = true
        }

        // Slider navigation
        LaunchedEffect(scrollToPage, paragraphs.size) {
            val target = scrollToPage ?: return@LaunchedEffect
            if (paragraphs.isEmpty()) return@LaunchedEffect
            scrollToReadingPage(listState, sourceOffsets, charsPerPage, target)
            onScrollRequestConsumed()
        }

        // PDF reflow TOC / TXT chapter jump
        LaunchedEffect(scrollToCharOffset, paragraphs.size) {
            val offset = scrollToCharOffset ?: return@LaunchedEffect
            if (paragraphs.isEmpty()) return@LaunchedEffect
            scrollToSourceOffset(listState, sourceOffsets, offset)
            onScrollRequestConsumed()
        }

        // Keep same paragraph visible when font size changes
        LaunchedEffect(settings.fontSize) {
            if (!restored || paragraphs.isEmpty() || sourceOffsets.isEmpty()) return@LaunchedEffect
            val idx = listState.firstVisibleItemIndex.coerceIn(0, sourceOffsets.size - 1)
            scrollToSourceOffset(listState, sourceOffsets, sourceOffsets[idx])
        }

        LaunchedEffect(visiblePage) {
            onPageChanged(visiblePage)
        }

        // ── Read aloud: highlight the sentence being spoken and keep it on screen ──
        val textLayouts = remember(content) { HashMap<Int, TextLayoutResult>() }
        val speakingIdx = remember(speaking?.seq, sourceOffsets) {
            val s = speaking
            if (s == null || sourceOffsets.isEmpty() || s.start < sourceOffsets[0]) {
                -1
            } else {
                var lo = 0
                var hi = sourceOffsets.size - 1
                while (lo < hi) {
                    val mid = (lo + hi + 1) ushr 1
                    if (sourceOffsets[mid] <= s.start) lo = mid else hi = mid - 1
                }
                lo
            }
        }
        LaunchedEffect(speaking?.seq, speakingIdx, paragraphs.size) {
            val sp = speaking ?: return@LaunchedEffect
            val idx = speakingIdx
            if (idx < 0 || idx >= paragraphs.size) return@LaunchedEffect

            // Bring the paragraph into the list if it is not on screen at all.
            var item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == idx }
            if (item == null) {
                listState.scrollToItem(idx)
                item = withTimeoutOrNull(800) {
                    snapshotFlow { listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == idx } }
                        .filterNotNull().first()
                } ?: return@LaunchedEffect
            }
            // Wait for the paragraph's text layout so we know which line the sentence is on.
            var layout = textLayouts[idx]
            var tries = 0
            while (layout == null && tries++ < 15) {
                delay(30)
                layout = textLayouts[idx]
            }
            val lay = layout ?: return@LaunchedEffect

            val para = paragraphs[idx]
            val indentLen = para.takeWhile { it == '\u3000' }.length
            val textLen = lay.layoutInput.text.length
            val local = ((sp.start - sourceOffsets[idx]) + indentLen).coerceIn(0, (textLen - 1).coerceAtLeast(0))
            val localEnd = (local + sp.text.length).coerceIn(local, (textLen - 1).coerceAtLeast(0))
            val firstLine = lay.getLineForOffset(local)
            val lastLine = lay.getLineForOffset(localEnd)

            val current = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == idx } ?: return@LaunchedEffect
            val viewport = listState.layoutInfo.viewportSize.height.toFloat()
            val top = current.offset + lay.getLineTop(firstLine)
            val bottom = current.offset + lay.getLineBottom(lastLine)
            if (top < viewport * 0.08f || bottom > viewport * 0.78f) {
                listState.animateScrollBy(top - viewport * 0.2f)
            }
        }

        val listModifier = Modifier
            .fillMaxSize()
            .then(
                if (onFontSizeChange != null) {
                    Modifier.pointerInput(pinchFontSize) {
                        detectTransformGestures { _, _, zoom, _ ->
                            if (zoom == 1f) return@detectTransformGestures
                            val scaled = (pinchFontSize * zoom).toInt().coerceIn(12, 60)
                            if (scaled != pinchFontSize) {
                                pinchFontSize = scaled
                                onFontSizeChange(scaled)
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )

        if (paragraphs.isEmpty()) {
            if (content.isNotBlank()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = listModifier,
                contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = verticalPadding),
                verticalArrangement = Arrangement.spacedBy(
                    (settings.paragraphSpacing * settings.fontSize * 0.5f).coerceIn(4f, 32f).dp
                )
            ) {
                items(count = paragraphs.size, key = { it }) { i ->
                    val sp = speaking
                    if (i == speakingIdx && sp != null) {
                        val para = paragraphs[i]
                        val indentLen = para.takeWhile { it == '\u3000' }.length
                        val s = ((sp.start - sourceOffsets[i]) + indentLen).coerceIn(0, para.length)
                        val e = (s + sp.text.length).coerceIn(s, para.length)
                        val highlighted = buildAnnotatedString {
                            append(para)
                            addStyle(SpanStyle(background = Color(0xFFFFC107).copy(alpha = 0.45f)), s, e)
                        }
                        Text(
                            text = highlighted,
                            style = textStyle,
                            modifier = Modifier.fillMaxWidth(),
                            softWrap = true,
                            onTextLayout = { textLayouts[i] = it }
                        )
                    } else {
                        Text(
                            text = paragraphs[i],
                            style = textStyle,
                            modifier = Modifier.fillMaxWidth(),
                            softWrap = true
                        )
                    }
                }
            }
        }
    }
}

private suspend fun scrollToReadingPage(
    listState: androidx.compose.foundation.lazy.LazyListState,
    sourceOffsets: IntArray,
    charsPerPage: Int,
    page: Int
) {
    if (sourceOffsets.isEmpty()) return
    val targetOffset = page.toLong() * charsPerPage.coerceAtLeast(1)
    scrollToSourceOffset(listState, sourceOffsets, targetOffset.toInt())
}

private suspend fun scrollToSourceOffset(
    listState: androidx.compose.foundation.lazy.LazyListState,
    sourceOffsets: IntArray,
    charOffset: Int
) {
    if (sourceOffsets.isEmpty()) return
    var idx = 0
    for (i in sourceOffsets.indices) {
        if (sourceOffsets[i] <= charOffset) idx = i else break
    }
    listState.scrollToItem(idx)
}

/**
 * Chunked paragraph builder: processes text incrementally without loading all regex
 * matches into memory at once. For large texts (>1MB), this avoids OOM from the
 * intermediate match list. Also caps individual paragraph size to prevent Compose
 * layout thrashing from extremely long single paragraphs.
 */
private fun buildParagraphsWithSourceOffsetsChunked(
    content: String,
    indent: String
): Pair<List<String>, IntArray> {
    if (content.length < 500_000) {
        // For smaller texts, use the simple approach (fast enough, no memory concern)
        return buildParagraphsWithSourceOffsets(content, indent)
    }

    // Large text: iterate through content with a simple char scan instead of Regex.findAll()
    val paragraphs = mutableListOf<String>()
    val sourceOffsets = mutableListOf<Int>()
    val maxParagraphLen = 4000 // Cap paragraph length to prevent layout issues

    var blockStart = 0
    var i = 0
    val len = content.length

    fun addBlock(from: Int, to: Int) {
        if (from >= to) return
        // Find first non-whitespace char
        var src = from
        while (src < to && content[src].isWhitespace()) src++
        if (src >= to) return // all whitespace

        val raw = content.substring(src, to).trimEnd()
        if (raw.isBlank()) return

        // Split oversized paragraphs into chunks to prevent Compose layout issues
        if (raw.length > maxParagraphLen) {
            var chunkStart = 0
            while (chunkStart < raw.length) {
                val chunkEnd = (chunkStart + maxParagraphLen).coerceAtMost(raw.length)
                val chunk = raw.substring(chunkStart, chunkEnd)
                sourceOffsets.add(src + chunkStart)
                paragraphs.add(if (indent.isBlank() || chunkStart > 0) chunk else indent + chunk)
                chunkStart = chunkEnd
            }
        } else {
            sourceOffsets.add(src)
            paragraphs.add(if (indent.isBlank()) raw else indent + raw)
        }
    }

    // Scan for double-newline paragraph breaks (equivalent to \n\s*\n)
    while (i < len) {
        if (content[i] == '\n') {
            // Check if this is a paragraph break (newline followed by optional whitespace + newline)
            var j = i + 1
            while (j < len && content[j] != '\n' && content[j].isWhitespace()) j++
            if (j < len && content[j] == '\n') {
                // Found paragraph break at i..j
                addBlock(blockStart, i)
                blockStart = j + 1
                i = j + 1
                continue
            }
        }
        i++
    }
    // Last block
    addBlock(blockStart, len)

    return paragraphs to sourceOffsets.toIntArray()
}

private fun buildParagraphsWithSourceOffsets(
    content: String,
    indent: String
): Pair<List<String>, IntArray> {
    val paragraphs = mutableListOf<String>()
    val sourceOffsets = mutableListOf<Int>()
    val delimiter = Regex("\\n\\s*\\n")
    val matches = delimiter.findAll(content).toList()

    fun addBlock(from: Int, to: Int) {
        if (from >= to) return
        val raw = content.substring(from, to).trim()
        if (raw.isBlank()) return
        var src = from
        while (src < to && content[src].isWhitespace()) src++
        sourceOffsets.add(src)
        paragraphs.add(if (indent.isBlank()) raw else indent + raw)
    }

    if (matches.isEmpty()) {
        addBlock(0, content.length)
    } else {
        addBlock(0, matches[0].range.first)
        for (i in matches.indices) {
            val nextStart = matches[i].range.last + 1
            val nextEnd = if (i + 1 < matches.size) matches[i + 1].range.first else content.length
            addBlock(nextStart, nextEnd)
        }
    }

    return paragraphs to sourceOffsets.toIntArray()
}

private fun estimateCharsPerPage(
    settings: ReadingSettings,
    density: Float,
    pageWidthPx: Int,
    pageHeightPx: Int
): Int {
    val fontPx = (settings.fontSize * density).coerceAtLeast(1f)
    val lineHeightPx = (settings.fontSize * settings.lineSpacing * density).coerceAtLeast(fontPx)
    val charsPerLine = (pageWidthPx / (fontPx * 0.58f)).toInt().coerceAtLeast(8)
    val linesPerPage = (pageHeightPx / lineHeightPx).toInt().coerceAtLeast(4)
    return (charsPerLine * linesPerPage).coerceAtLeast(200)
}

// ─── TXT/PDF Page-Flip Mode ─────────────────────────────────────────

@Composable
private fun TextPageFlipReader(
    content: String,
    currentPage: Int,
    scrollToPage: Int?,
    scrollToCharOffset: Int?,
    settings: ReadingSettings,
    textColor: Color,
    onPageCountChanged: (Int) -> Unit,
    onPageChanged: (Int) -> Unit,
    onScrollRequestConsumed: () -> Unit,
    onCenterTap: () -> Unit
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val horizontalPadding = if (settings.fontSize > 22) {
            (settings.pageMargin * 0.75f).coerceAtLeast(12f).dp
        } else {
            settings.pageMargin.dp
        }
        val verticalPadding = 32.dp
        val pageWidthPx = (constraints.maxWidth - with(density) { (horizontalPadding * 2).roundToPx() }).coerceAtLeast(1)
        val pageHeightPx = (constraints.maxHeight - with(density) { (verticalPadding * 2).roundToPx() }).coerceAtLeast(1)

        val charsPerPage = remember(settings.fontSize, settings.lineSpacing, pageWidthPx, pageHeightPx, density.density) {
            estimateCharsPerPage(settings, density.density, pageWidthPx, pageHeightPx)
        }

        // Split content into pages
        var pages by remember(content, charsPerPage) { mutableStateOf<List<String>>(emptyList()) }
        var pageCharOffsets by remember(content, charsPerPage) { mutableStateOf(IntArray(0)) }

        LaunchedEffect(content, charsPerPage, settings.firstLineIndent) {
            if (content.isBlank()) {
                pages = emptyList()
                pageCharOffsets = IntArray(0)
                return@LaunchedEffect
            }
            val result = withContext(Dispatchers.Default) {
                splitContentIntoPages(content, charsPerPage, settings.firstLineIndent.toInt())
            }
            pages = result.first
            pageCharOffsets = result.second
        }

        val totalPages = pages.size.coerceAtLeast(1)
        LaunchedEffect(totalPages) { onPageCountChanged(totalPages) }

        // Determine initial page from currentPage or charOffset
        val initialPage = remember(content, charsPerPage) {
            if (scrollToCharOffset != null && pageCharOffsets.isNotEmpty()) {
                findPageForCharOffset(pageCharOffsets, scrollToCharOffset)
            } else {
                currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
            }
        }

        if (pages.isEmpty()) {
            if (content.isNotBlank()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            return@BoxWithConstraints
        }

        val pagerState = rememberPagerState(initialPage = initialPage.coerceIn(0, pages.size - 1)) { pages.size }

        // External navigation (TOC, slider)
        LaunchedEffect(scrollToPage) {
            val target = scrollToPage ?: return@LaunchedEffect
            val page = target.coerceIn(0, pages.size - 1)
            pagerState.animateScrollToPage(page)
            onScrollRequestConsumed()
        }

        LaunchedEffect(scrollToCharOffset) {
            val offset = scrollToCharOffset ?: return@LaunchedEffect
            if (pageCharOffsets.isEmpty()) return@LaunchedEffect
            val page = findPageForCharOffset(pageCharOffsets, offset)
            pagerState.animateScrollToPage(page.coerceIn(0, pages.size - 1))
            onScrollRequestConsumed()
        }

        // Report page changes
        LaunchedEffect(pagerState.currentPage) {
            onPageChanged(pagerState.currentPage)
        }

        val textStyle = TextStyle(
            color = textColor,
            fontSize = settings.fontSize.sp,
            lineHeight = (settings.fontSize * settings.lineSpacing).sp,
            textAlign = settings.textAlign.toComposeTextAlign()
        )

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { offset ->
                    val third = size.width / 3
                    if (offset.x > third && offset.x < third * 2) {
                        onCenterTap()
                    }
                }
            }
        ) { pageIndex ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = horizontalPadding, vertical = verticalPadding)
            ) {
                Text(
                    text = pages.getOrElse(pageIndex) { "" },
                    style = textStyle,
                    modifier = Modifier.fillMaxSize(),
                    softWrap = true
                )
            }
        }
    }
}

/** Split text content into screen-sized pages with character offset tracking */
private fun splitContentIntoPages(content: String, charsPerPage: Int, indentChars: Int): Pair<List<String>, IntArray> {
    if (content.isBlank()) return emptyList<String>() to IntArray(0)
    val indent = "　".repeat(indentChars.coerceIn(0, 3))
    val pages = mutableListOf<String>()
    val offsets = mutableListOf<Int>()
    var pos = 0
    while (pos < content.length) {
        offsets.add(pos)
        var end = (pos + charsPerPage).coerceAtMost(content.length)
        if (end < content.length) {
            // Try to break at paragraph or sentence boundary
            val paraBreak = content.lastIndexOf("\n\n", end)
            if (paraBreak > pos + charsPerPage / 2) {
                end = paraBreak + 2
            } else {
                val sentenceBreak = listOf("。", "！", "？", ".", "!", "?")
                    .map { content.lastIndexOf(it, end) }
                    .maxOrNull() ?: -1
                if (sentenceBreak > pos + charsPerPage / 2) {
                    end = sentenceBreak + 1
                } else {
                    val lineBreak = content.lastIndexOf("\n", end)
                    if (lineBreak > pos + charsPerPage / 2) {
                        end = lineBreak + 1
                    }
                }
            }
        }
        val pageText = content.substring(pos, end).trim()
        // Add indent to paragraphs
        val formatted = if (indent.isNotBlank()) {
            pageText.split("\n\n").joinToString("\n\n") { para ->
                if (para.isNotBlank()) indent + para.trimStart() else para
            }
        } else {
            pageText
        }
        pages.add(formatted)
        pos = end
    }
    return pages to offsets.toIntArray()
}

private fun findPageForCharOffset(pageCharOffsets: IntArray, charOffset: Int): Int {
    var page = 0
    for (i in pageCharOffsets.indices) {
        if (pageCharOffsets[i] <= charOffset) page = i else break
    }
    return page
}

private fun ReadingTextAlign.toComposeTextAlign(): TextAlign {
    return when (this) {
        ReadingTextAlign.START -> TextAlign.Start
        ReadingTextAlign.JUSTIFY -> TextAlign.Justify
    }
}

@Composable
private fun ErrorView(error: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(Icons.Outlined.ErrorOutline, contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.error)
        Text(text = error, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Button(onClick = onBack) { Text("Go Back") }
    }
}

// ─── Controls ────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderTopBar(title: String, onBack: () -> Unit, onTocClick: () -> Unit, onSettingsClick: () -> Unit) {
    Surface(color = Color.Black.copy(alpha = 0.75f), modifier = Modifier.fillMaxWidth()) {
        TopAppBar(
            title = { Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "Back", tint = Color.White) } },
            actions = {
                IconButton(onClick = onTocClick) { Icon(Icons.Filled.Toc, "TOC", tint = Color.White) }
                IconButton(onClick = onSettingsClick) { Icon(Icons.Filled.Settings, "Settings", tint = Color.White) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
        )
    }
}

@Composable
private fun ReaderBottomBar(
    currentPage: Int,
    totalPages: Int,
    showZoomControls: Boolean,
    onPageChange: (Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    ttsActive: Boolean,
    onTtsClick: () -> Unit,
    screenOrientation: ScreenOrientationMode,
    onOrientationClick: () -> Unit
) {
    Surface(color = Color.Black.copy(alpha = 0.75f), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${currentPage + 1}", color = Color.White, fontSize = 14.sp)
                Text("$totalPages", color = Color.White, fontSize = 14.sp)
            }
            if (totalPages > 1) {
                Slider(
                    value = currentPage.toFloat(), onValueChange = { onPageChange(it.toInt()) },
                    valueRange = 0f..(totalPages - 1).toFloat(), modifier = Modifier.fillMaxWidth(),
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f))
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                IconButton(onClick = onPrevious) { Icon(Icons.Filled.SkipPrevious, "Prev", tint = Color.White) }
                IconButton(onClick = onTtsClick, enabled = !ttsActive) {
                    Icon(
                        Icons.Filled.Headphones, "听书",
                        tint = if (ttsActive) Color.White.copy(alpha = 0.4f) else Color.White
                    )
                }
                IconButton(onClick = onOrientationClick) {
                    Icon(
                        when (screenOrientation) {
                            ScreenOrientationMode.AUTO -> Icons.Filled.ScreenRotation
                            ScreenOrientationMode.LANDSCAPE -> Icons.Filled.StayCurrentLandscape
                            ScreenOrientationMode.PORTRAIT -> Icons.Filled.StayCurrentPortrait
                        },
                        "屏幕方向：${screenOrientation.label}", tint = Color.White
                    )
                }
                if (showZoomControls) {
                    IconButton(onClick = onZoomOut) { Icon(Icons.Outlined.ZoomOut, "Zoom out", tint = Color.White) }
                    IconButton(onClick = onZoomIn) { Icon(Icons.Outlined.ZoomIn, "Zoom in", tint = Color.White) }
                }
                IconButton(onClick = onNext) { Icon(Icons.Filled.SkipNext, "Next", tint = Color.White) }
            }
        }
    }
}

@Composable
private fun TtsControlBar(
    state: TtsState,
    onPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onRate: () -> Unit,
    onSleep: () -> Unit,
    onStop: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = Color.Black.copy(alpha = 0.85f),
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.preparing && !state.active) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("正在准备朗读…", color = Color.White, fontSize = 14.sp)
                Spacer(Modifier.width(16.dp))
            } else {
                IconButton(onClick = onPrevious) { Icon(Icons.Filled.SkipPrevious, "上一句", tint = Color.White) }
                IconButton(onClick = onTogglePlay) {
                    Icon(
                        if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (state.playing) "暂停" else "播放",
                        tint = Color.White
                    )
                }
                IconButton(onClick = onNext) { Icon(Icons.Filled.SkipNext, "下一句", tint = Color.White) }
                val rateText = if (state.rate % 1f == 0f) state.rate.toInt().toString() else state.rate.toString()
                TextButton(onClick = onRate) { Text("${rateText}x", color = Color.White, fontSize = 14.sp) }
                TextButton(onClick = onSleep) {
                    Icon(Icons.Outlined.Timer, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (state.sleepMinutes > 0) "${state.sleepMinutes}分" else "定时",
                        color = Color.White, fontSize = 14.sp
                    )
                }
                IconButton(onClick = onStop) { Icon(Icons.Filled.Close, "停止朗读", tint = Color.White) }
            }
        }
    }
}

@Composable
private fun TocPanel(
    toc: List<TocEntry>,
    currentPage: Int,
    isTxt: Boolean = false,
    onEntryClick: (Int, Int) -> Unit,
    onDismiss: () -> Unit
) {
    Surface(modifier = Modifier.fillMaxHeight().width(300.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Table of Contents", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Close") }
            }
            HorizontalDivider()
            if (toc.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("No table of contents", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(toc.size) { index ->
                        val entry = toc[index]
                        val active = entry.pageIndex == currentPage
                        ListItem(
                            headlineContent = {
                                Text(entry.title, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            },
                            modifier = Modifier
                                .clickable { onEntryClick(entry.pageIndex, index) }
                                .then(if (active) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)) else Modifier),
                            leadingContent = if (active) {{ Icon(Icons.Filled.PlayArrow, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp)) }} else null
                        )
                    }
                }
            }
        }
    }
}

// ─── Settings ────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsPanel(
    settings: ReadingSettings,
    isPdfBitmapMode: Boolean,
    isPdf: Boolean = false,
    onFontSizeChange: (Int) -> Unit,
    onFontFamilyChange: (ReaderFontFamily) -> Unit,
    onLineSpacingChange: (Float) -> Unit,
    onPageMarginChange: (Int) -> Unit,
    onParagraphSpacingChange: (Float) -> Unit,
    onFirstLineIndentChange: (Float) -> Unit,
    onTextAlignChange: (ReadingTextAlign) -> Unit,
    onPageModeChange: (PageMode) -> Unit,
    onPdfViewModeChange: (PdfViewMode) -> Unit,
    onThemeChange: (ReadingTheme) -> Unit,
    onBrightnessChange: (Float) -> Unit,
    showVerticalOption: Boolean = false,
    onVerticalToHorizontalChange: (Boolean) -> Unit = {},
    onDismiss: () -> Unit
) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 16.dp) {
        Column(
            Modifier
                .padding(24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Box(Modifier.width(40.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Reading Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close settings")
                }
            }

            if (isPdf) {
                // PDF View Mode toggle
                Column {
                    Text("PDF 视图模式", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PdfViewMode.entries.forEach { mode ->
                            val selected = settings.pdfViewMode == mode
                            AssistChip(
                                onClick = { onPdfViewModeChange(mode) },
                                label = { Text(mode.label, fontSize = 12.sp) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    labelColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                ),
                                border = AssistChipDefaults.assistChipBorder(
                                    enabled = true,
                                    borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                )
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when (settings.pdfViewMode) {
                            PdfViewMode.FIT_WIDTH -> "适应宽度：页面填满屏幕宽度，上下滚动阅读，支持缩放"
                            PdfViewMode.FIT_PAGE -> "适应页面：整页显示在屏幕内，左右滑动翻页"
                            PdfViewMode.REFLOW -> "文字重排：提取文字后自动换行，字体放大也不会超出屏幕"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Font Size
            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Font Size"); Text("${settings.fontSize}sp", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("A", fontSize = 14.sp)
                    Slider(value = settings.fontSize.toFloat(), onValueChange = { onFontSizeChange(it.toInt()) }, valueRange = 12f..60f, steps = 47, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                    Text("A", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                }
            }

            if (!isPdfBitmapMode) {
                // Font Family
                Column {
                    Text("字体")
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ReaderFontFamily.entries.forEach { family ->
                            val selected = settings.fontFamily == family
                            AssistChip(
                                onClick = { onFontFamilyChange(family) },
                                label = { Text(family.displayName, fontSize = 12.sp) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    labelColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                )
                            )
                        }
                    }
                }

                // Page Mode
                Column {
                    Text("翻页模式")
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PageMode.entries.forEach { mode ->
                            val selected = settings.pageMode == mode
                            AssistChip(
                                onClick = { onPageModeChange(mode) },
                                label = { Text(mode.label, fontSize = 12.sp) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    labelColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                )
                            )
                        }
                    }
                }

                // Line Spacing
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Line Spacing"); Text("%.1fx".format(settings.lineSpacing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Slider(value = settings.lineSpacing, onValueChange = onLineSpacingChange, valueRange = 1.0f..3.0f, steps = 7, modifier = Modifier.fillMaxWidth())
                }

                // Page Margin
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Page Margin"); Text("${settings.pageMargin}dp", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Slider(value = settings.pageMargin.toFloat(), onValueChange = { onPageMarginChange(it.toInt()) }, valueRange = 8f..48f, steps = 9, modifier = Modifier.fillMaxWidth())
                }

                // Paragraph Spacing
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Paragraph Spacing"); Text("%.1fem".format(settings.paragraphSpacing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Slider(value = settings.paragraphSpacing, onValueChange = onParagraphSpacingChange, valueRange = 0f..2.5f, steps = 9, modifier = Modifier.fillMaxWidth())
                }

                // First Line Indent
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("First Line Indent"); Text("%.1fem".format(settings.firstLineIndent), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Slider(value = settings.firstLineIndent, onValueChange = onFirstLineIndentChange, valueRange = 0f..3f, steps = 5, modifier = Modifier.fillMaxWidth())
                }

                // Text Align
                Column {
                    Text("Text Align")
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ReadingTextAlign.entries.forEach { align ->
                            val selected = settings.textAlign == align
                            AssistChip(
                                onClick = { onTextAlignChange(align) },
                                label = { Text(align.label) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    labelColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                )
                            )
                        }
                    }
                }
            }

            // Vertical-writing books (EPUB/MOBI)
            if (showVerticalOption) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("竖排书籍转为横排显示")
                        Text(
                            "关闭后保持竖排，点屏幕左右两侧或左右滑动翻页",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = settings.verticalToHorizontal, onCheckedChange = onVerticalToHorizontalChange)
                }
            }

            // Theme
            Column {
                Text("Theme"); Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ReadingTheme.entries.forEach { t -> ThemeButton(t, settings.theme == t) { onThemeChange(t) } }
                }
            }

            // Brightness
            Column {
                Text("Brightness"); Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.BrightnessLow, null, Modifier.size(20.dp))
                    Slider(value = if (settings.brightness < 0) 0.5f else settings.brightness, onValueChange = onBrightnessChange, valueRange = 0.01f..1f, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                    Icon(Icons.Outlined.BrightnessHigh, null, Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun ThemeButton(theme: ReadingTheme, isSelected: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(Color(theme.backgroundColor)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
            Text("Aa", color = Color(theme.textColor), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        if (isSelected) Box(Modifier.size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        Text(theme.label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
