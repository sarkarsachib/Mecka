package ai.mecka.pal

import ai.mecka.hardware.HardwareManager
import ai.mecka.pal.android.AndroidAudioManager
import ai.mecka.pal.android.AndroidBluetoothManager
import ai.mecka.pal.android.AndroidSystemAccessor
import ai.mecka.security.SecurityManager
import android.content.Context

/**
 * Owns the Android implementations of the platform abstraction layer.
 *
 * One instance is shared by the application, the foreground service and the
 * accessibility service, so microphone state, Bluetooth bookkeeping and the
 * attached accessibility service are seen consistently. Agents receive these
 * objects through the interfaces in [PalInterfaces].
 */
class PalProvider private constructor(
    val audio: AndroidAudioManager,
    val bluetooth: AndroidBluetoothManager,
    val system: AndroidSystemAccessor
) {

    /** Registers the Bluetooth receiver. Call once per process. */
    fun initialize(): Boolean = bluetooth.initialize()

    /** Stops audio capture, releases text-to-speech and unregisters Bluetooth. */
    fun shutdown() {
        audio.shutdown()
        bluetooth.shutdown()
    }

    companion object {
        @Volatile
        private var instance: PalProvider? = null

        fun getInstance(
            context: Context,
            hardwareManager: HardwareManager,
            securityManager: SecurityManager
        ): PalProvider = instance ?: synchronized(this) {
            instance ?: PalProvider(
                audio = AndroidAudioManager(context.applicationContext, hardwareManager),
                bluetooth = AndroidBluetoothManager(context.applicationContext, securityManager),
                system = AndroidSystemAccessor(context.applicationContext)
            ).also { instance = it }
        }
    }
}
