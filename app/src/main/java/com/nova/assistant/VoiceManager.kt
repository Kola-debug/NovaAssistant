package com.nova.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Wraps Android speech-to-text (SpeechRecognizer) and text-to-speech (TextToSpeech).
 */
class VoiceManager(
    private val context: Context,
    private val listener: Listener
) : RecognitionListener, TextToSpeech.OnInitListener {

    interface Listener {
        fun onListeningStarted()
        fun onLevel(rms: Float)
        fun onPartial(text: String)
        fun onFinalResult(text: String)
        fun onListenError(code: Int)
        fun onSpeakingDone()
    }

    companion object {
        const val ERROR_NOT_AVAILABLE = -1
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = TextToSpeech(context, this)
    private var ttsReady = false

    var isListening = false
        private set
    var speechRate = 1.0f

    // ---------- Text to speech ----------
    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val result = tts?.setLanguage(Locale.getDefault())
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.setLanguage(Locale.US)
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { listener.onSpeakingDone() }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { listener.onSpeakingDone() }
            }
        })
        ttsReady = true
    }

    fun speak(text: String) {
        if (!ttsReady || tts == null) {
            listener.onSpeakingDone()
            return
        }
        tts?.setSpeechRate(speechRate)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nova-${System.currentTimeMillis()}")
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    // ---------- Speech to text ----------
    fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            listener.onListenError(ERROR_NOT_AVAILABLE)
            return
        }
        stopSpeaking()
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).also {
                it.setRecognitionListener(this)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        isListening = true
        recognizer?.startListening(intent)
    }

    fun stopListening() {
        isListening = false
        recognizer?.cancel()
    }

    fun destroy() {
        isListening = false
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    override fun onReadyForSpeech(params: Bundle?) {
        if (isListening) listener.onListeningStarted()
    }

    override fun onRmsChanged(rmsdB: Float) {
        if (isListening) listener.onLevel(rmsdB)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (!isListening) return
        partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { listener.onPartial(it) }
    }

    override fun onResults(results: Bundle?) {
        if (!isListening) return
        isListening = false
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (text.isBlank()) listener.onListenError(SpeechRecognizer.ERROR_NO_MATCH)
        else listener.onFinalResult(text)
    }

    override fun onError(error: Int) {
        if (!isListening) return
        isListening = false
        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
            // Recreate the recognizer on the next start to recover from a stuck state.
            main.post {
                recognizer?.destroy()
                recognizer = null
            }
        }
        listener.onListenError(error)
    }

    override fun onBeginningOfSpeech() {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}
}
