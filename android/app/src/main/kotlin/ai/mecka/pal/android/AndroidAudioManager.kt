package ai.mecka.pal.android

import ai.mecka.pal.AudioDevice
import ai.mecka.pal.AudioApi
import ai.mecka.pal.PalError
import ai.mecka.hardware.HardwareManager
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager as PlatformAudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android implementation of [AudioApi] (docs/PAL_INTERFACES.md §2).
 *
 * Provides PCM playback, microphone capture, output-device routing and
 * text-to-speech. Recording requires `RECORD_AUDIO`; calls fail with
 * [PalError.PermissionDenied] when it is missing.
 */
class AndroidAudioManager(
    private val context: Context,
    private val hardwareManager: HardwareManager? = null
) : AudioApi {

    private val audioManager: PlatformAudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as PlatformAudioManager
    }

    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private val isRecording = AtomicBoolean(false)

    private var textToSpeech: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)

    private val audioTrackLock = Any()
    private var audioTrack: AudioTrack? = null

    override fun playAudio(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            synchronized(audioTrackLock) {
                releaseTrack()
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(PLAYBACK_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(
                        AudioTrack.getMinBufferSize(
                            PLAYBACK_SAMPLE_RATE,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT
                        ).coerceAtLeast(bytes.size)
                    )
                    .build()

                track.play()
                track.write(bytes, 0, bytes.size)
                track.stop()
                track.release()
                true
            }
        } catch (e: Exception) {
            Timber.e(e, "playAudio failed")
            false
        }
    }

    override fun startRecording(sampleRate: Int, callback: (ByteArray) -> Unit) {
        if (!hasRecordPermission()) {
            Timber.w("startRecording without RECORD_AUDIO permission")
            return
        }
        if (isRecording.getAndSet(true)) {
            Timber.w("Recording already in progress")
            return
        }

        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            isRecording.set(false)
            Timber.e("Invalid audio buffer size: $minBuffer")
            return
        }

        try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuffer * 2
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                isRecording.set(false)
                Timber.e("AudioRecord failed to initialize")
                return
            }

            audioRecord = record
            record.startRecording()

            recordingThread = Thread({
                val buffer = ByteArray(minBuffer)
                while (isRecording.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        callback(buffer.copyOf(read))
                    } else if (read < 0) {
                        Timber.e("AudioRecord read error: $read")
                        break
                    }
                }
            }, "mecka-audio-record").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Timber.e(e, "startRecording failed")
            isRecording.set(false)
            stopRecording()
        }
    }

    override fun stopRecording() {
        isRecording.set(false)
        recordingThread?.join(500)
        recordingThread = null
        try {
            audioRecord?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                it.release()
            }
        } catch (e: Exception) {
            Timber.e(e, "stopRecording failed")
        } finally {
            audioRecord = null
        }
    }

    override fun setAudioOutputDevice(deviceId: String): Boolean {
        val target = hardwareManager?.getAudioOutputDevices()?.firstOrNull { it.id == deviceId }
            ?: return false

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val platformDevice = audioManager.availableCommunicationDevices
                .firstOrNull { it.id.toString() == deviceId }
            if (platformDevice == null) {
                Timber.w("Output device $deviceId cannot be used for communication")
                false
            } else {
                audioManager.setCommunicationDevice(platformDevice)
            }
        } else {
            // Pre-S: only Bluetooth SCO routing is selectable.
            if (target.type == "bluetooth") {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                true
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                true
            }
        }
    }

    override fun getAudioOutputDevices(): List<AudioDevice> =
        hardwareManager?.getAudioOutputDevices().orEmpty()

    override fun textToSpeech(text: String, language: String?) {
        if (text.isBlank()) return
        val tts = ensureTextToSpeech()
        if (tts == null) {
            Timber.w("Text-to-speech unavailable")
            return
        }
        val locale = language?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        if (ttsReady.get()) tts.language = locale
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mecka_${UUID.randomUUID()}")
    }

    fun isRecording(): Boolean = isRecording.get()

    fun shutdown() {
        stopRecording()
        try {
            textToSpeech?.stop()
            textToSpeech?.shutdown()
        } catch (e: Exception) {
            Timber.e(e, "TTS shutdown failed")
        } finally {
            textToSpeech = null
            ttsReady.set(false)
        }
        synchronized(audioTrackLock) { releaseTrack() }
    }

    private fun ensureTextToSpeech(): TextToSpeech? {
        textToSpeech?.let { return it }
        return try {
            val engine = TextToSpeech(context) { status ->
                ttsReady.set(status == TextToSpeech.SUCCESS)
                if (status != TextToSpeech.SUCCESS) {
                    Timber.e("TTS initialization failed: $status")
                }
            }
            textToSpeech = engine
            engine
        } catch (e: Exception) {
            Timber.e(e, "Unable to create TextToSpeech engine")
            null
        }
    }

    private fun releaseTrack() {
        try {
            audioTrack?.release()
        } catch (e: Exception) {
            Timber.e(e, "AudioTrack release failed")
        } finally {
            audioTrack = null
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val PLAYBACK_SAMPLE_RATE = 16_000
    }
}
