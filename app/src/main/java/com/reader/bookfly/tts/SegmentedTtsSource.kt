package com.reader.bookfly.tts

/**
 * Reads a book as a series of segments (chapters, or one big text) and cuts each
 * segment into sentence-sized chunks. Keeps a short history so "previous" works.
 *
 * @param startSegment segment index to start in (e.g. chapter)
 * @param startOffset char offset inside [startSegment] to start from
 * @param joinLines true when single line breaks are just hard wraps (PDF text)
 * @param loadSegment returns the text of a segment, or null when the index is out of range
 * @param onPosition called whenever a chunk becomes current, so the reader can scroll to and
 *        highlight it. Gives the segment, the chunk's start offset in that segment, the chunk text
 *        (it occupies `start until start + text.length`) and the total length of the segment.
 */
class SegmentedTtsSource(
    private val startSegment: Int,
    private val startOffset: Int,
    private val joinLines: Boolean,
    private val loadSegment: suspend (Int) -> String?,
    private val onPosition: (segment: Int, start: Int, text: String, segmentLength: Int) -> Unit
) : TtsSource {

    private class Entry(val segment: Int, val start: Int, val end: Int, val text: String, val segmentLength: Int)

    private val history = ArrayList<Entry>()
    private var index = -1
    private var cachedSegment = Int.MIN_VALUE
    private var cachedText: String? = null

    override suspend fun move(delta: Int): TtsChunk? {
        val target = if (index < 0) 0 else (index + delta).coerceAtLeast(0)
        while (history.size <= target) {
            if (!computeNext()) return null
        }
        index = target
        val entry = history[target]
        onPosition(entry.segment, entry.start, entry.text, entry.segmentLength)
        trimHistory()
        return TtsChunk(entry.text)
    }

    private suspend fun textOf(segment: Int): String? {
        if (segment == cachedSegment) return cachedText
        val text = loadSegment(segment)
        cachedSegment = segment
        cachedText = text
        return text
    }

    /** Append the chunk that follows the last known one. Returns false at the end of the book. */
    private suspend fun computeNext(): Boolean {
        val last = history.lastOrNull()
        var segment = last?.segment ?: startSegment
        var pos = last?.end ?: startOffset
        var emptySegments = 0
        while (true) {
            val text = textOf(segment) ?: return false
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length) {
                segment++
                pos = 0
                if (++emptySegments > MAX_EMPTY_SEGMENTS) return false
                continue
            }
            emptySegments = 0
            val end = findChunkEnd(text, pos, joinLines)
            val chunk = text.substring(pos, end).trim()
            if (chunk.any { it.isLetterOrDigit() }) {
                history.add(Entry(segment, pos, end, chunk.replace('\n', ' '), text.length))
                return true
            }
            pos = end
        }
    }

    private fun trimHistory() {
        if (history.size <= MAX_HISTORY) return
        val drop = minOf(history.size - KEEP_HISTORY, index)
        if (drop <= 0) return
        history.subList(0, drop).clear()
        index -= drop
    }

    companion object {
        private const val MAX_CHUNK = 220
        private const val MAX_HISTORY = 400
        private const val KEEP_HISTORY = 200
        private const val MAX_EMPTY_SEGMENTS = 30
        private const val SENTENCE_END = "。！？!?；;…"
        private const val CLOSERS = "”’」』）)\"'】》"
        private const val SOFT_BREAK = "，,、：: 　\t"

        /** Exclusive end index of the chunk that starts at [start]. Always > [start]. */
        internal fun findChunkEnd(text: String, start: Int, joinLines: Boolean): Int {
            val n = text.length
            val limit = minOf(n, start + MAX_CHUNK)
            var i = start
            var terminated = false
            while (i < limit) {
                val c = text[i]
                i++
                if (c == '\n') {
                    if (!joinLines || (i < n && text[i] == '\n')) {
                        terminated = true
                        break
                    }
                    continue
                }
                if (c in SENTENCE_END || (c == '.' && (i >= n || text[i].isWhitespace()))) {
                    while (i < n && (text[i] in SENTENCE_END || text[i] in CLOSERS)) i++
                    terminated = true
                    break
                }
            }
            if (!terminated && i < n) {
                // Hit the length cap: back up to a comma/space so we don't cut a word in half.
                var j = i - 1
                val floor = start + MAX_CHUNK / 2
                while (j > floor && text[j] !in SOFT_BREAK) j--
                if (j > floor) i = j + 1
            }
            if (i < n && Character.isLowSurrogate(text[i])) i++
            return i
        }
    }
}
