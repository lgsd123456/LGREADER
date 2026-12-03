package com.reader.bookfly.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.reader.bookfly.data.model.PageMode
import com.reader.bookfly.data.model.PdfViewMode
import com.reader.bookfly.data.model.ReaderFontFamily
import com.reader.bookfly.data.model.ReadingSettings
import com.reader.bookfly.data.model.ReadingTextAlign
import com.reader.bookfly.data.model.ReadingTheme
import com.reader.bookfly.data.model.ScreenOrientationMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "reading_settings")

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val FONT_SIZE = intPreferencesKey("font_size")
        val FONT_FAMILY = stringPreferencesKey("font_family")
        val LINE_SPACING = floatPreferencesKey("line_spacing")
        val PAGE_MARGIN = intPreferencesKey("page_margin")
        val PARAGRAPH_SPACING = floatPreferencesKey("paragraph_spacing")
        val FIRST_LINE_INDENT = floatPreferencesKey("first_line_indent")
        val TEXT_ALIGN = stringPreferencesKey("text_align")
        val PAGE_MODE = stringPreferencesKey("page_mode")
        val PDF_ZOOM = floatPreferencesKey("pdf_zoom")
        val PDF_VIEW_MODE = stringPreferencesKey("pdf_view_mode")
        val THEME = stringPreferencesKey("reading_theme")
        val BRIGHTNESS = floatPreferencesKey("brightness")
        val VERTICAL_TO_HORIZONTAL = booleanPreferencesKey("vertical_to_horizontal")
        val SCREEN_ORIENTATION = stringPreferencesKey("screen_orientation")
    }

    val settings: Flow<ReadingSettings> = context.dataStore.data.map { prefs ->
        ReadingSettings(
            fontSize = prefs[Keys.FONT_SIZE] ?: 18,
            fontFamily = try {
                ReaderFontFamily.valueOf(prefs[Keys.FONT_FAMILY] ?: "SYSTEM")
            } catch (_: Exception) {
                ReaderFontFamily.SYSTEM
            },
            lineSpacing = prefs[Keys.LINE_SPACING] ?: 1.5f,
            pageMargin = prefs[Keys.PAGE_MARGIN] ?: 20,
            paragraphSpacing = prefs[Keys.PARAGRAPH_SPACING] ?: 0.8f,
            firstLineIndent = prefs[Keys.FIRST_LINE_INDENT] ?: 2f,
            textAlign = try {
                ReadingTextAlign.valueOf(prefs[Keys.TEXT_ALIGN] ?: "JUSTIFY")
            } catch (_: Exception) {
                ReadingTextAlign.JUSTIFY
            },
            pageMode = try {
                PageMode.valueOf(prefs[Keys.PAGE_MODE] ?: "SCROLL")
            } catch (_: Exception) {
                PageMode.SCROLL
            },
            pdfZoom = prefs[Keys.PDF_ZOOM] ?: 1f,
            pdfViewMode = try {
                PdfViewMode.valueOf(prefs[Keys.PDF_VIEW_MODE] ?: "FIT_WIDTH")
            } catch (_: Exception) {
                PdfViewMode.FIT_WIDTH
            },
            theme = try {
                ReadingTheme.valueOf(prefs[Keys.THEME] ?: "LIGHT")
            } catch (_: Exception) {
                ReadingTheme.LIGHT
            },
            brightness = prefs[Keys.BRIGHTNESS] ?: -1f,
            verticalToHorizontal = prefs[Keys.VERTICAL_TO_HORIZONTAL] ?: true,
            screenOrientation = try {
                ScreenOrientationMode.valueOf(prefs[Keys.SCREEN_ORIENTATION] ?: "AUTO")
            } catch (_: Exception) {
                ScreenOrientationMode.AUTO
            }
        )
    }

    suspend fun updateFontSize(size: Int) {
        context.dataStore.edit { it[Keys.FONT_SIZE] = size.coerceIn(12, 60) }
    }

    suspend fun updateFontFamily(family: ReaderFontFamily) {
        context.dataStore.edit { it[Keys.FONT_FAMILY] = family.name }
    }

    suspend fun updateLineSpacing(spacing: Float) {
        context.dataStore.edit { it[Keys.LINE_SPACING] = spacing.coerceIn(1.0f, 3.0f) }
    }

    suspend fun updatePageMargin(margin: Int) {
        context.dataStore.edit { it[Keys.PAGE_MARGIN] = margin.coerceIn(8, 48) }
    }

    suspend fun updateParagraphSpacing(spacing: Float) {
        context.dataStore.edit { it[Keys.PARAGRAPH_SPACING] = spacing.coerceIn(0f, 2.5f) }
    }

    suspend fun updateFirstLineIndent(indent: Float) {
        context.dataStore.edit { it[Keys.FIRST_LINE_INDENT] = indent.coerceIn(0f, 3f) }
    }

    suspend fun updateTextAlign(textAlign: ReadingTextAlign) {
        context.dataStore.edit { it[Keys.TEXT_ALIGN] = textAlign.name }
    }

    suspend fun updatePageMode(mode: PageMode) {
        context.dataStore.edit { it[Keys.PAGE_MODE] = mode.name }
    }

    suspend fun updatePdfZoom(zoom: Float) {
        context.dataStore.edit { it[Keys.PDF_ZOOM] = zoom.coerceIn(1.0f, 2.2f) }
    }

    suspend fun updatePdfViewMode(mode: PdfViewMode) {
        context.dataStore.edit { it[Keys.PDF_VIEW_MODE] = mode.name }
    }

    suspend fun updateTheme(theme: ReadingTheme) {
        context.dataStore.edit { it[Keys.THEME] = theme.name }
    }

    suspend fun updateBrightness(brightness: Float) {
        context.dataStore.edit { it[Keys.BRIGHTNESS] = brightness }
    }

    suspend fun updateScreenOrientation(mode: ScreenOrientationMode) {
        context.dataStore.edit { it[Keys.SCREEN_ORIENTATION] = mode.name }
    }

    suspend fun updateVerticalToHorizontal(enabled: Boolean) {
        context.dataStore.edit { it[Keys.VERTICAL_TO_HORIZONTAL] = enabled }
    }
}
