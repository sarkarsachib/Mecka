package ai.mecka.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin wrapper around the platform [SpeechRecognizer] (spec §9.4 Phase 2).
 *
 * The engine runs continuously: when a recognition session ends — with a
 * result, an error or no match — it restarts itself until [stop] is called, so
 * the listener agent can keep matching wake words and commands.
 *
 * `SpeechRecognizer` must be created and driven from the main thread, so every
 * platform call is posted to the main looper.
 */
class SpeechRecognitionEngine(private val context: Context) {

    /** Called on the main thread with each recognised transcript. */
    var onTranscript: ((String) -> Unit)? = null

    /** Called on the main thread when recognition fails. */
    var onError: ((Int) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private val running = AtomicBoolean(false)

    /** True when the device has a recognition service installed. */
    fun isAvailable(): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(context)
    } catch (e: Exception) {
        Timber.w("Speech recognition availability check failed: ${e.message}")
        false
    }

    /** Starts continuous recognition. No-op when already running or unavailable. */
    fun start() {
        if (!isAvailable()) {
            Timber.w("No speech recognition service available")
            return
        }
        if (!running.compareAndSet(false, true)) return

        mainHandler.post {
            if (!running.get()) return@post
            createRecognizer()
            listen()
        }
    }

    /** Stops recognition and releases the platform recogniser. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        mainHandler.post {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (e: Exception) {
                Timber.w("Error releasing SpeechRecognizer: ${e.message}")
            }
            recognizer = null
        }
    }

    private fun createRecognizer() {
        recognizer?.destroy()
        recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(listener)
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to create SpeechRecognizer")
            running.set(false)
            null
        }
    }

    private fun listen() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            Timber.e(e, "startListening failed")
            running.set(false)
        }
    }

    /** Restarts the session after a completed or failed one. */
    private fun restart() {
        if (!running.get()) return
        mainHandler.postDelayed({
            if (!running.get()) return@postDelayed
            if (recognizer == null) createRecognizer()
            listen()
        }, RESTART_DELAY_MS)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            Timber.d("Speech recognition error: $error")
            onError?.invoke(error)
            restart()
        }

        override fun onResults(results: Bundle?) {
            val matches = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            matches.firstOrNull()?.takeIf { it.isNotBlank() }?.let { transcript ->
                Timber.d("Recognised: $transcript")
                onTranscript?.invoke(transcript)
            }
            restart()
        }

        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        private const val RESTART_DELAY_MS = 300L
    }
}
