package ai.mecka.hardware

import ai.mecka.pal.AudioDevice
import ai.mecka.runtime.StateManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager as PlatformBluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo as PlatformAudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * Hardware access for audio routing and Bluetooth discovery.
 *
 * Audio output enumeration uses [AudioManager.getDevices] and routing uses
 * [AudioManager.setCommunicationDevice] on API 31+, falling back to Bluetooth
 * SCO on older releases.
 */
class HardwareManager(private val context: Context) {

    private val stateManager: StateManager by lazy { StateManager.getInstance(context) }
    private val bluetoothManager: PlatformBluetoothManager by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as PlatformBluetoothManager
    }
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val platformAudioManager: AudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private var receiverRegistered = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    device?.let { onBluetoothDeviceFound(it) }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    Timber.d("Bluetooth discovery finished")
                    stateManager.setState("bluetooth_discovery_status", "finished")
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    when (state) {
                        BluetoothAdapter.STATE_ON -> {
                            Timber.d("Bluetooth turned on")
                            stateManager.setState("bluetooth_status", "on")
                        }
                        BluetoothAdapter.STATE_OFF -> {
                            Timber.d("Bluetooth turned off")
                            stateManager.setState("bluetooth_status", "off")
                        }
                    }
                }
            }
        }
    }

    fun initialize(): Boolean {
        Timber.d("HardwareManager initializing")

        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(bluetoothReceiver, filter)
                }
                receiverRegistered = true
            } catch (e: Exception) {
                Timber.e(e, "Unable to register Bluetooth receiver")
                return false
            }
        }

        stateManager.setState("bluetooth_status", if (isBluetoothEnabled()) "on" else "off")
        stateManager.setState("audio_output_count", getAudioOutputDevices().size)

        return true
    }

    fun shutdown() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(bluetoothReceiver)
            } catch (e: Exception) {
                Timber.e(e, "Unable to unregister Bluetooth receiver")
            }
            receiverRegistered = false
        }
        Timber.d("HardwareManager shutdown")
    }

    fun startBluetoothDiscovery(): Boolean {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            Timber.w("Bluetooth is not enabled")
            return false
        }
        if (!hasScanPermission()) {
            Timber.w("Missing BLUETOOTH_SCAN permission")
            return false
        }
        return try {
            val started = adapter.startDiscovery()
            if (started) stateManager.setState("bluetooth_discovery_status", "discovering")
            started
        } catch (e: SecurityException) {
            Timber.w("Bluetooth discovery denied: ${e.message}")
            false
        }
    }

    fun stopBluetoothDiscovery(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        if (!hasScanPermission()) return false
        return try {
            adapter.cancelDiscovery()
        } catch (e: SecurityException) {
            false
        }
    }

    fun getPairedDevices(): List<BluetoothDevice> {
        if (!hasConnectPermission()) return emptyList()
        return try {
            bluetoothAdapter?.bondedDevices?.toList().orEmpty()
        } catch (e: SecurityException) {
            Timber.w("Unable to read bonded devices")
            emptyList()
        }
    }

    fun isBluetoothEnabled(): Boolean {
        if (!hasConnectPermission()) return false
        return try {
            bluetoothAdapter?.isEnabled == true
        } catch (e: SecurityException) {
            false
        }
    }

    /**
     * Enumerates every currently available audio output device, including
     * built-in speaker/earpiece, wired headsets and Bluetooth devices.
     */
    fun getAudioOutputDevices(): List<AudioDevice> {
        val devices = try {
            platformAudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (e: Exception) {
            Timber.e(e, "Unable to enumerate audio outputs")
            return emptyList()
        }

        return devices.map { device ->
            AudioDevice(
                id = device.id.toString(),
                name = deviceName(device),
                type = deviceType(device),
                isConnected = device.isSink
            )
        }
    }

    /**
     * Routes communication audio to the first available Bluetooth device.
     *
     * Returns false when no Bluetooth output is available or the platform
     * refuses the switch.
     */
    fun setAudioOutputToBluetooth(): Boolean {
        val bluetoothOutput = getAudioOutputDevices().firstOrNull { it.type == "bluetooth" }
        if (bluetoothOutput == null) {
            Timber.w("No Bluetooth audio output available")
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val platformDevice = platformAudioManager.availableCommunicationDevices
                .firstOrNull { it.id.toString() == bluetoothOutput.id }
            if (platformDevice == null) {
                Timber.w("Bluetooth output ${bluetoothOutput.id} cannot be used for communication")
                return false
            }
            val routed = platformAudioManager.setCommunicationDevice(platformDevice)
            if (routed) {
                stateManager.setState("audio_output", "bluetooth")
                stateManager.setState("audio_output_device_id", bluetoothOutput.id)
            }
            return routed
        }

        return try {
            @Suppress("DEPRECATION")
            platformAudioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            platformAudioManager.isBluetoothScoOn = true
            stateManager.setState("audio_output", "bluetooth")
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to start Bluetooth SCO")
            false
        }
    }

    /** Returns audio to the built-in speaker. */
    fun setAudioOutputToSpeaker(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = platformAudioManager.availableCommunicationDevices
                .firstOrNull { it.type == PlatformAudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: return false
            val routed = platformAudioManager.setCommunicationDevice(speaker)
            if (routed) stateManager.setState("audio_output", "speaker")
            return routed
        }
        return try {
            @Suppress("DEPRECATION")
            platformAudioManager.stopBluetoothSco()
            @Suppress("DEPRECATION")
            platformAudioManager.isBluetoothScoOn = false
            stateManager.setState("audio_output", "speaker")
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to reset audio routing")
            false
        }
    }

    /** Clears the explicit communication device so the system can choose. */
    fun clearAudioRouting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                platformAudioManager.clearCommunicationDevice()
            } catch (e: Exception) {
                Timber.e(e, "clearCommunicationDevice failed")
            }
        }
    }

    fun getAudioManager(): AudioManager = platformAudioManager

    fun getAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun onBluetoothDeviceFound(device: BluetoothDevice) {
        val address = try {
            device.address
        } catch (e: SecurityException) {
            null
        }
        Timber.d("Found Bluetooth device: ${safeName(device)} ($address)")
        address?.let { stateManager.setState("bluetooth_device_found", it) }
    }

    private fun safeName(device: BluetoothDevice): String? = try {
        device.name
    } catch (e: SecurityException) {
        null
    }

    private fun deviceName(device: PlatformAudioDeviceInfo): String {
        val productName = device.productName?.toString()
        if (!productName.isNullOrBlank()) return productName
        return when (device.type) {
            PlatformAudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            PlatformAudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            PlatformAudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            PlatformAudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            PlatformAudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            PlatformAudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
            PlatformAudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            PlatformAudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
            else -> "Audio device ${device.id}"
        }
    }

    private fun deviceType(device: PlatformAudioDeviceInfo): String = when (device.type) {
        PlatformAudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        PlatformAudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        PlatformAudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        PlatformAudioDeviceInfo.TYPE_WIRED_HEADSET -> "headphones"
        PlatformAudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        PlatformAudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
        PlatformAudioDeviceInfo.TYPE_USB_HEADSET,
        PlatformAudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
        else -> "other"
    }

    private fun hasScanPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private var instance: HardwareManager? = null

        fun getInstance(context: Context): HardwareManager {
            return instance ?: synchronized(this) {
                instance ?: HardwareManager(context).also {
                    instance = it
                }
            }
        }
    }
}
