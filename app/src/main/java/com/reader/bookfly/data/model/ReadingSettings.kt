package com.reader.bookfly.data.model

data class ReadingSettings(
    val fontSize: Int = 18,
    val fontFamily: ReaderFontFamily = ReaderFontFamily.SYSTEM,
    val lineSpacing: Float = 1.5f,
    val pageMargin: Int = 20,
    val paragraphSpacing: Float = 0.8f,
    val firstLineIndent: Float = 2f,
    val textAlign: ReadingTextAlign = ReadingTextAlign.JUSTIFY,
    val pageMode: PageMode = PageMode.SCROLL,
    val pdfZoom: Float = 1f,
    val pdfViewMode: PdfViewMode = PdfViewMode.FIT_WIDTH,
    val theme: ReadingTheme = ReadingTheme.LIGHT,
    val brightness: Float = -1f, // -1 means system default
    /** EPUB/MOBI: show vertical-writing books (writing-mode: vertical-rl) as normal horizontal text. */
    val verticalToHorizontal: Boolean = true,
    val screenOrientation: ScreenOrientationMode = ScreenOrientationMode.AUTO
)

/** Screen orientation while reading. */
enum class ScreenOrientationMode(val label: String) {
    AUTO("跟随系统"),
    LANDSCAPE("横屏"),
    PORTRAIT("竖屏");

    fun next(): ScreenOrientationMode = entries[(ordinal + 1) % entries.size]
}

enum class ReadingTextAlign(val label: String) {
    START("Left"),
    JUSTIFY("Justify")
}

/** Page turning mode */
enum class PageMode(val label: String) {
    SCROLL("连续滚动"),
    PAGE_FLIP("左右翻页"),
    PAGE_SLIDE("上下翻页")
}

/** PDF viewing mode */
enum class PdfViewMode(val label: String) {
    FIT_WIDTH("适应宽度"),
    FIT_PAGE("适应页面"),
    REFLOW("文字重排")
}

/** Available font families */
enum class ReaderFontFamily(val displayName: String, val cssName: String) {
    SYSTEM("系统默认", "-apple-system, \"Noto Sans SC\", \"PingFang SC\", \"Hiragino Sans GB\", \"Microsoft YaHei\", sans-serif"),
    SERIF("宋体", "\"Noto Serif SC\", \"Source Han Serif SC\", \"STSong\", \"SimSun\", serif"),
    KAITI("楷体", "\"LXGW WenKai\", \"KaiTi\", \"STKaiti\", cursive"),
    SANS("黑体", "\"Noto Sans SC\", \"Source Han Sans SC\", \"STHeiti\", \"SimHei\", sans-serif"),
    FANGSONG("仿宋", "\"FangSong\", \"STFangsong\", serif");
}

enum class ReadingTheme(
    val backgroundColor: Long,
    val textColor: Long,
    val label: String,
    val isDark: Boolean = false
) {
    LIGHT(0xFFFFFFFF, 0xFF212121, "Light"),
    DARK(0xFF1A1A2E, 0xFFE0E0E0, "Dark", isDark = true),
    SEPIA(0xFFF5E6CA, 0xFF5D4037, "Sepia"),
    GREEN(0xFFE8F5E9, 0xFF2E7D32, "Green"),
    NIGHT(0xFF000000, 0xFF888888, "Night", isDark = true)
}
