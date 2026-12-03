package com.reader.bookfly.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** One piece of text handed to the speech engine. */
data class TtsChunk(val text: String)

/**
 * Supplies text to read, one chunk at a time.
 * [move] is always called on the main thread.
 */
interface TtsSource {
    /**
     * Move relative to the current chunk and return the chunk there.
     * `0` = current chunk (or the very first one), `1` = next, `-1` = previous.
     * Returns null when there is nothing left to read.
     */
    suspend fun move(delta: Int): TtsChunk?
}

data class TtsState(
    /** A reading session exists (playing or paused). */
    val active: Boolean = false,
    val playing: Boolean = false,
    /** Text is being prepared (e.g. extracting PDF text). */
    val preparing: Boolean = false,
    val rate: Float = 1f,
    val sleepMinutes: Int = 0,
    val title: String = "",
    /** One-shot message for the UI; clear with [TtsManager.clearMessage]. */
    val message: String? = null
)

/**
 * App-wide text-to-speech controller. Owns the [TextToSpeech] engine, audio focus,
 * the sleep timer and the foreground service that keeps playback alive in background.
 * All public methods must be called on the main thread.
 */
@Singleton
class TtsManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("tts_prefs", Context.MODE_PRIVATE)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _state = MutableStateFlow(TtsState(rate = prefs.getFloat(KEY_RATE, 1f)))
    val state: StateFlow<TtsState> = _state.asStateFlow()

    private var engine: TextToSpeech? = null
    private var engineReady = false
    private var engineInitializing = false
    private val pendingOnReady = mutableListOf<() -> Unit>()

    private var source: TtsSource? = null
    /** Incremented on every (re)start/pause so late engine callbacks can be ignored. */
    private var generation = 0
    private var moveJob: Job? = null
    private var sleepJob: Job? = null
    private var consecutiveErrors = 0
    private var lastLocale: Locale? = null
    private var warnedMissingVoice = false

    private var focusRequest: AudioFocusRequest? = null
    private var pausedByFocusLoss = false
    private var noisyRegistered = false

    // ── Public API ───────────────────────────────────────────────

    fun start(newSource: TtsSource, title: String) {
        resetPlayback()
        source = newSource
        consecutiveErrors = 0
        _state.update { it.copy(active = true, playing = true, preparing = false, title = title, message = null) }
        requestFocus()
        registerNoisyReceiver()
        startService()
        withEngine { if (source === newSource && _state.value.playing) speakAt(0) }
    }

    fun togglePlayPause() {
        val s = _state.value
        if (!s.active) return
        if (s.playing) pause() else resume()
    }

    fun pause() = pauseInternal(abandonFocus = true)

    fun resume() {
        val s = _state.value
        if (!s.active || s.playing) return
        pausedByFocusLoss = false
        _state.update { it.copy(playing = true) }
        requestFocus()
        registerNoisyReceiver()
        speakAt(0)
    }

    fun next() = jump(1)

    fun previous() = jump(-1)

    /** Stop and release the session. */
    fun stop(message: String? = null) {
        resetPlayback()
        sleepJob?.cancel()
        sleepJob = null
        _state.update { TtsState(rate = it.rate, message = message) }
    }

    /** Stop only if [src] is the one currently being read. */
    fun stop(src: TtsSource) {
        if (source === src) stop()
    }

    fun setPreparing(preparing: Boolean) {
        _state.update { it.copy(preparing = preparing) }
    }

    fun postMessage(message: String) {
        _state.update { it.copy(message = message) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    fun cycleRate() {
        val current = _state.value.rate
        val next = RATES.firstOrNull { it > current + 0.001f } ?: RATES.first()
        prefs.edit().putFloat(KEY_RATE, next).apply()
        _state.update { it.copy(rate = next) }
        engine?.setSpeechRate(next)
        // Re-read the current sentence at the new speed.
        if (_state.value.active && _state.value.playing) speakAt(0)
    }

    fun cycleSleepTimer() {
        val current = _state.value.sleepMinutes
        val next = SLEEP_OPTIONS.firstOrNull { it > current } ?: 0
        sleepJob?.cancel()
        sleepJob = null
        _state.update { it.copy(sleepMinutes = next) }
        if (next > 0) {
            sleepJob = scope.launch {
                delay(next * 60_000L)
                stop("定时时间到，已停止朗读")
            }
        }
    }

    // ── Playback core ────────────────────────────────────────────

    private fun jump(delta: Int) {
        val s = _state.value
        if (!s.active) return
        if (!s.playing) {
            pausedByFocusLoss = false
            _state.update { it.copy(playing = true) }
            requestFocus()
            registerNoisyReceiver()
        }
        speakAt(delta)
    }

    private fun pauseInternal(abandonFocus: Boolean) {
        val s = _state.value
        if (!s.active || !s.playing) return
        generation++
        moveJob?.cancel()
        engine?.stop()
        _state.update { it.copy(playing = false) }
        if (abandonFocus) abandonFocus()
        unregisterNoisyReceiver()
    }

    private fun speakAt(delta: Int) {
        val src = source ?: return
        val gen = ++generation
        moveJob?.cancel()
        engine?.stop()
        moveJob = scope.launch {
            val chunk = try {
                src.move(delta)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (gen != generation) return@launch
            if (chunk == null) {
                stop("已读完")
                return@launch
            }
            speakChunk(chunk, gen)
        }
    }

    private fun speakChunk(chunk: TtsChunk, gen: Int) {
        val tts = engine ?: return
        applyLocale(tts, chunk.text)
        val result = tts.speak(chunk.text, TextToSpeech.QUEUE_FLUSH, null, "$UTTERANCE_PREFIX$gen")
        if (result != TextToSpeech.SUCCESS) {
            stop("朗读失败，请检查系统的文字转语音设置")
        }
    }

    private fun onUtteranceEnded(utteranceId: String?, error: Boolean) {
        val gen = utteranceId?.removePrefix(UTTERANCE_PREFIX)?.toIntOrNull() ?: return
        scope.launch {
            if (gen != generation || !_state.value.playing) return@launch
            if (error) {
                consecutiveErrors++
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    stop("朗读出错，已停止")
                    return@launch
                }
            } else {
                consecutiveErrors = 0
            }
            speakAt(1)
        }
    }

    /** Stop everything that is audible/running but keep the state object for the caller to reset. */
    private fun resetPlayback() {
        generation++
        moveJob?.cancel()
        moveJob = null
        engine?.stop()
        source = null
        pausedByFocusLoss = false
        abandonFocus()
        unregisterNoisyReceiver()
    }

    // ── Engine ───────────────────────────────────────────────────

    private fun withEngine(block: () -> Unit) {
        if (engineReady) {
            block()
            return
        }
        pendingOnReady += block
        if (engineInitializing) return
        engineInitializing = true
        engine = TextToSpeech(context) { status ->
            scope.launch {
                engineInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    engineReady = true
                    configureEngine()
                    val pending = pendingOnReady.toList()
                    pendingOnReady.clear()
                    pending.forEach { it() }
                } else {
                    engine?.shutdown()
                    engine = null
                    pendingOnReady.clear()
                    stop("无法初始化语音引擎，请检查系统的文字转语音设置")
                }
            }
        }
    }

    private fun configureEngine() {
        val tts = engine ?: return
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setSpeechRate(_state.value.rate)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = onUtteranceEnded(utteranceId, error = false)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = onUtteranceEnded(utteranceId, error = true)

            override fun onError(utteranceId: String?, errorCode: Int) = onUtteranceEnded(utteranceId, error = true)
        })
    }

    private fun applyLocale(tts: TextToSpeech, text: String) {
        val locale = detectLocale(text) ?: return
        if (locale == lastLocale) return
        lastLocale = locale
        val result = tts.setLanguage(locale)
        if ((result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) && !warnedMissingVoice) {
            warnedMissingVoice = true
            postMessage("系统语音引擎缺少「${locale.displayLanguage}」语音数据，朗读效果可能不佳")
        }
    }

    private fun detectLocale(text: String): Locale? {
        var han = 0
        var kana = 0
        var latin = 0
        for (c in text) {
            when {
                c in '\u4E00'..'\u9FFF' -> han++
                c in '\u3040'..'\u30FF' -> kana++
                c in 'A'..'Z' || c in 'a'..'z' -> latin++
            }
        }
        return when {
            kana > 0 && kana * 5 >= han -> Locale.JAPANESE
            han > 0 && han >= latin / 2 -> Locale.SIMPLIFIED_CHINESE
            latin > 0 -> Locale.US
            else -> null
        }
    }

    // ── Audio focus / noisy / service ────────────────────────────

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        scope.launch {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pauseInternal(abandonFocus = true)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (_state.value.playing) {
                        pausedByFocusLoss = true
                        pauseInternal(abandonFocus = false)
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (pausedByFocusLoss) {
                        pausedByFocusLoss = false
                        resume()
                    }
                }
            }
        }
    }

    private fun requestFocus() {
        if (focusRequest != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Headphones unplugged: don't blast the speaker.
            pause()
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        noisyRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyRegistered) return
        try {
            context.unregisterReceiver(noisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
        noisyRegistered = false
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(context, Intent(context, TtsPlaybackService::class.java))
        } catch (_: Exception) {
            // Playback still works while the app is in the foreground.
        }
    }

    companion object {
        private const val KEY_RATE = "rate"
        private const val UTTERANCE_PREFIX = "bf-"
        private const val MAX_CONSECUTIVE_ERRORS = 3
        val RATES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val SLEEP_OPTIONS = listOf(15, 30, 60)
    }
}
