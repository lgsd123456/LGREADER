package com.reader.bookfly.reader.engine

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device OCR (ML Kit, bundled Chinese model; also reads Latin text). Works offline.
 * Used to read scanned PDFs aloud.
 */
class PdfOcr {
    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** Recognize the text on one rendered page. Blocks become paragraphs separated by a blank line. */
    suspend fun recognize(bitmap: Bitmap): String {
        val result = suspendCancellableCoroutine<Text> { cont ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        return result.textBlocks
            .map { block -> joinLines(block.lines.map { it.text.trim() }.filter { it.isNotEmpty() }) }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }

    fun close() {
        try {
            recognizer.close()
        } catch (_: Exception) {
        }
    }

    /** Join wrapped lines: no space between CJK characters, a space between Latin words. */
    private fun joinLines(lines: List<String>): String {
        val sb = StringBuilder()
        for (line in lines) {
            if (sb.isNotEmpty()) {
                val prev = sb.last()
                val next = line.first()
                if (!(isCjk(prev) || isCjk(next))) sb.append(' ')
            }
            sb.append(line)
        }
        return sb.toString()
    }

    private fun isCjk(c: Char): Boolean =
        c in '\u3000'..'\u9FFF' || c in '\uFF00'..'\uFFEF'
}
