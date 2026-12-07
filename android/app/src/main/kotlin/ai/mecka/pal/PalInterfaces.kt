package ai.mecka.pal

/**
 * Platform Abstraction Layer contracts (docs/PAL_INTERFACES.md).
 *
 * Each platform supplies an implementation; the Android implementations live in
 * `ai.mecka.pal.android`. Agents depend only on these interfaces.
 */

interface SystemAccessor {

    /** Launch an application by package name. */
    fun openApp(packageName: String): Boolean

    /** Execute a gesture on the screen. */
    fun executeGesture(gesture: GestureType): Boolean

    /** Get current notifications. */
    fun getNotifications(): List<Notification>

    /** Get current device state. */
    fun getDeviceState(): DeviceState

    /** Check whether a permission is granted. */
    fun hasPermission(permission: String): Boolean

    /** Request a permission from the user. */
    fun requestPermission(permission: String, callback: (Boolean) -> Unit)
}

interface AudioApi {

    /** Play raw PCM audio data. */
    fun playAudio(bytes: ByteArray): Boolean

    /** Start audio recording, delivering chunks to [callback]. */
    fun startRecording(sampleRate: Int, callback: (ByteArray) -> Unit)

    /** Stop audio recording. */
    fun stopRecording()

    /** Route audio output to a specific device. */
    fun setAudioOutputDevice(deviceId: String): Boolean

    /** Enumerate available audio output devices. */
    fun getAudioOutputDevices(): List<AudioDevice>

    /** Speak [text] using text-to-speech. */
    fun textToSpeech(text: String, language: String? = null)
}

interface BluetoothApi {

    /** Discover nearby Bluetooth devices. */
    fun discoverDevices(timeout: Long, callback: (List<BluetoothDevice>) -> Unit)

    /** Validate a device for earbud authentication. */
    fun validateDevice(macAddress: String): Boolean

    /** Connect to a Bluetooth device. */
    fun connectDevice(macAddress: String, callback: (Boolean) -> Unit)

    /** Disconnect from a Bluetooth device. */
    fun disconnectDevice(macAddress: String)

    /** Devices currently connected. */
    fun getConnectedDevices(): List<BluetoothDevice>

    /** Send raw data to a connected device. */
    fun sendData(macAddress: String, data: ByteArray): Boolean
}

interface PalSecurityManager {

    /** Derive an encryption key from an earbud identifier. */
    fun deriveKey(earbudId: String): String

    /** Encrypt data. */
    fun encryptData(plaintext: ByteArray): ByteArray?

    /** Decrypt data. */
    fun decryptData(ciphertext: ByteArray): ByteArray?

    /** Store a value securely. */
    fun storeSecureValue(key: String, value: String): Boolean

    /** Retrieve a secure value. */
    fun retrieveSecureValue(key: String): String?

    /** Remove a secure value. */
    fun removeSecureValue(key: String): Boolean

    /** Validate earbud authentication. */
    fun validateEarbudAuthentication(macAddress: String): Boolean

    /** Generate a cryptographically secure random token. */
    fun generateSecureToken(length: Int): ByteArray
}
