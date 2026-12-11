package ai.mecka.agents

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.AgentState
import ai.mecka.runtime.MessagePriority
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import ai.mecka.pal.AudioApi
import ai.mecka.pal.BluetoothApi
import ai.mecka.speech.SpeechRecognitionEngine
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import timber.log.Timber
import kotlin.math.sqrt

/**
 * Captures microphone audio, detects speech activity and turns recognised
 * transcripts into commands.
 *
 * Wake-word detection is pluggable: [wakeWordDetector] is consulted for every
 * speech segment. The default detector is energy based, which detects *that*
 * someone is speaking but not *what* they said — a real keyword spotter can be
 * injected without touching the audio pipeline.
 */
class ListenerAgent(
    private val context: Context,
    stateManager: StateManager,
    securityManager: SecurityManager,
    hardwareManager: HardwareManager,
    private val audioApi: AudioApi,
    private val bluetoothApi: BluetoothApi,
    agentRegistry: AgentRegistry? = null
) : AgentBase(
    agentId = AGENT_ID,
    agentName = "Listener Agent",
    agentDescription = "Handles audio input, wake word detection, and command extraction",
    stateManager = stateManager,
    securityManager = securityManager,
    hardwareManager = hardwareManager,
    agentRegistry = agentRegistry,
    category = AgentCategory.LISTENER
) {

    /** Turns a recognised transcript into a command name, or null. */
    fun interface TranscriptCommandMatcher {
        fun match(transcript: String): MatchedCommand?
    }

    /** Decides whether a speech segment contains the wake word. */
    fun interface WakeWordDetector {
        fun detect(samples: ShortArray): Boolean
    }

    data class MatchedCommand(val command: String, val confidence: Float, val extras: Map<String, Any>)

    @Volatile
    private var isRecording = false

    /**
     * Platform speech recogniser. Created in [initialize] and driven by
     * [start]/[shutdown]; its transcripts feed [onTranscript].
     */
    private val speechEngine: SpeechRecognitionEngine by lazy {
        SpeechRecognitionEngine(context).apply {
            onTranscript = { transcript -> this@ListenerAgent.onTranscript(transcript) }
            onError = { code -> stateManager.setState("speech_error", code) }
        }
    }

    /** Replaces the energy-based default when a real keyword spotter is available. */
    @Volatile
    var wakeWordDetector: WakeWordDetector = EnergyWakeWordDetector()

    @Volatile
    var commandMatcher: TranscriptCommandMatcher = DefaultCommandMatcher()

    override fun initialize(): Boolean {
        super.initialize()
        stateManager.setState("listener_status", "initialized")
        stateManager.setState("speech_recognition_available", speechEngine.isAvailable())
        Timber.d("ListenerAgent initialized")
        return true
    }

    override fun start(): Boolean {
        super.start()

        if (isRecording) {
            Timber.w("Already recording")
            return true
        }

        if (!hasRecordPermission()) {
            Timber.w("RECORD_AUDIO not granted; cannot start listening")
            stateManager.setState("listener_status", "permission_denied")
            return false
        }

        isRecording = true
        audioApi.startRecording(SAMPLE_RATE) { chunk -> onAudioChunk(chunk) }
        applyAudioRoute()

        stateManager.setState("listener_status", "listening")
        Timber.d("ListenerAgent started recording")

        // Recognition runs alongside the energy gate so spoken commands
        // reach onTranscript() even when the wake word was detected by the
        // platform recogniser rather than the local detector.
        speechEngine.start()
        return true
    }

    override fun pause(): Boolean {
        stopCapture()
        super.pause()
        stateManager.setState("listener_status", "paused")
        return true
    }

    override fun resume(): Boolean {
        super.resume()
        return start()
    }

    override fun shutdown(): Boolean {
        stopCapture()
        super.shutdown()
        stateManager.setState("listener_status", "stopped")
        return true
    }

    /**
     * Feeds a transcript from an external STT engine into the command pipeline.
     *
     * This is the integration point for a speech recogniser: call it with the
     * recognised text and the agent will emit `COMMAND_DETECTED` when the text
     * matches a known command.
     */
    fun onTranscript(transcript: String) {
        if (transcript.isBlank()) return
        Timber.d("Transcript: $transcript")

        val normalised = transcript.lowercase().trim()
        if (!normalised.contains(WAKE_WORD)) return

        stateManager.setState("last_wake_word_time", System.currentTimeMillis())
        notifyWakeWord("transcript")

        val commandText = normalised.substringAfter(WAKE_WORD).trim().ifBlank { normalised }
        val matched = commandMatcher.match(commandText)
        if (matched == null) {
            Timber.d("No command matched in '$commandText'")
            return
        }
        emitCommand(matched)
    }

    /** Energy gate over one PCM16 chunk delivered by the [AudioApi]. */
    private fun onAudioChunk(bytes: ByteArray) {
        if (!isRecording || getCurrentState() != AgentState.RUNNING) return
        if (bytes.size < BYTES_PER_SAMPLE) return

        val samples = ShortArray(bytes.size / BYTES_PER_SAMPLE)
        for (i in samples.indices) {
            val low = bytes[i * BYTES_PER_SAMPLE].toInt() and 0xFF
            val high = bytes[i * BYTES_PER_SAMPLE + 1].toInt()
            samples[i] = ((high shl 8) or low).toShort()
        }

        val rms = rootMeanSquare(samples)
        stateManager.setState("audio_level", rms.toInt())

        if (rms < SILENCE_THRESHOLD) return
        if (!wakeWordDetector.detect(samples)) return

        Timber.d("Wake word detected (rms=${rms.toInt()})")
        notifyWakeWord("audio")
        // Audio alone cannot yield a transcript; the speech engine calls
        // onTranscript() with the recognised text.
    }

    private fun notifyWakeWord(source: String) {
        sendMessage(
            AgentMessage(
                messageId = "wake_word_${System.currentTimeMillis()}",
                sourceAgentId = agentId,
                targetAgentId = "context_agent",
                intent = "WAKE_WORD_DETECTED",
                priority = MessagePriority.HIGH,
                payload = mapOf("source" to source)
            )
        )
    }

    private fun emitCommand(matched: MatchedCommand) {
        Timber.d("Command detected: ${matched.command} (${matched.confidence})")
        stateManager.setState("last_command", matched.command)
        stateManager.setState("last_command_confidence", matched.confidence)

        sendMessage(
            AgentMessage(
                messageId = "command_${System.currentTimeMillis()}",
                sourceAgentId = agentId,
                targetAgentId = "executor_agent",
                intent = "COMMAND_DETECTED",
                priority = MessagePriority.HIGH,
                payload = mapOf(
                    "command" to matched.command,
                    "confidence" to matched.confidence,
                    "timestamp" to System.currentTimeMillis()
                ) + matched.extras
            )
        )
    }

    private fun stopCapture() {
        speechEngine.stop()
        isRecording = false
        audioApi.stopRecording()
        restoreBuiltinOutput()
        Timber.d("ListenerAgent stopped recording")
    }

    /**
     * Routes output to a validated earbud when one is connected.
     *
     * An earbud that fails authentication keeps the built-in route, so an
     * unknown headset never receives the assistant's voice output.
     */
    private fun applyAudioRoute() {
        val earbud = bluetoothApi.getConnectedDevices().firstOrNull { it.deviceType == EARBUD_TYPE }
        if (earbud == null) {
            stateManager.setState("audio_route", "builtin")
            return
        }

        if (!bluetoothApi.validateDevice(earbud.macAddress)) {
            Timber.w("Earbud ${earbud.id} failed authentication")
            stateManager.setState("audio_route", "untrusted")
            return
        }

        val output = audioApi.getAudioOutputDevices().firstOrNull { it.type == BLUETOOTH_TYPE }
        val routed = output != null && audioApi.setAudioOutputDevice(output.id)
        stateManager.setState("audio_route", if (routed) EARBUD_TYPE else "builtin")
        stateManager.setState("audio_route_device", earbud.name)
        Timber.d("Audio route for ${earbud.name}: ${if (routed) "earbud" else "builtin"}")
    }

    private fun restoreBuiltinOutput() {
        val speaker = audioApi.getAudioOutputDevices().firstOrNull { it.type == SPEAKER_TYPE }
        if (speaker != null && audioApi.setAudioOutputDevice(speaker.id)) {
            stateManager.setState("audio_route", "builtin")
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Root mean square amplitude of a PCM16 buffer. */
    private fun rootMeanSquare(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (sample in samples) {
            val value = sample.toDouble()
            sum += value * value
        }
        return sqrt(sum / samples.size)
    }

    /**
     * Default detector: reports speech when the segment is louder than
     * [SILENCE_THRESHOLD]. It intentionally does not claim keyword accuracy —
     * inject a real keyword spotter via [wakeWordDetector] for that.
     */
    inner class EnergyWakeWordDetector(
        private val threshold: Double = SILENCE_THRESHOLD
    ) : WakeWordDetector {
        override fun detect(samples: ShortArray): Boolean = rootMeanSquare(samples) >= threshold
    }

    /**
     * Matches a transcript against the known command vocabulary.
     *
     * Confidence reflects how much of the transcript the matched phrase
     * covers: an exact phrase scores 0.95, a phrase embedded in extra words
     * scores lower.
     */
    inner class DefaultCommandMatcher : TranscriptCommandMatcher {
        override fun match(transcript: String): MatchedCommand? {
            val text = transcript.lowercase().trim()
            if (text.isEmpty()) return null

            COMMAND_PHRASES.forEach { (phrase, command) ->
                if (text == phrase) {
                    return MatchedCommand(command, EXACT_MATCH_CONFIDENCE, emptyMap())
                }
                if (text.contains(phrase)) {
                    val coverage = phrase.length.toFloat() / text.length
                    return MatchedCommand(
                        command,
                        (CONTAINS_BASE_CONFIDENCE * coverage).coerceIn(0.5f, 0.9f),
                        emptyMap()
                    )
                }
            }

            // "open <app>" needs the target package, which the caller supplies.
            if (text.startsWith("open ")) {
                val target = text.removePrefix("open ").trim()
                if (target.isNotEmpty()) {
                    return MatchedCommand(
                        ExecutorAgent.COMMAND_OPEN_APP,
                        0.7f,
                        mapOf("app_name" to target)
                    )
                }
            }

            return null
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val BYTES_PER_SAMPLE = 2
        const val WAKE_WORD = "hey mecka"

        /** RMS threshold separating silence from speech on 16-bit PCM. */
        private const val SILENCE_THRESHOLD = 500.0
        private const val EXACT_MATCH_CONFIDENCE = 0.95f
        private const val CONTAINS_BASE_CONFIDENCE = 0.85f
        private const val EARBUD_TYPE = "earbud"
        private const val BLUETOOTH_TYPE = "bluetooth"
        private const val SPEAKER_TYPE = "speaker"

        const val AGENT_ID = "listener_agent"

        /** Command vocabulary, ordered longest-first so specific phrases win. */
        private val COMMAND_PHRASES: List<Pair<String, String>> = listOf(
            "open camera" to ExecutorAgent.COMMAND_OPEN_CAMERA,
            "open settings" to ExecutorAgent.COMMAND_OPEN_SETTINGS,
            "go back" to ExecutorAgent.COMMAND_GO_BACK,
            "go home" to ExecutorAgent.COMMAND_GO_HOME,
            "scroll down" to ExecutorAgent.COMMAND_SCROLL,
            "scroll up" to ExecutorAgent.COMMAND_SCROLL
        ).sortedByDescending { it.first.length }
    }
}
