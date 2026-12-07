package ai.mecka.services

import ai.mecka.MeckaApplication
import ai.mecka.runtime.StateManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import timber.log.Timber

/**
 * Restores Mecka after a reboot.
 *
 * The baseline does not start a foreground service from BOOT_COMPLETED on
 * Android 12+ (microphone access in the background requires an explicit user
 * action), so this receiver only re-arms the boot-time bookkeeping and records
 * that a boot happened. Starting capture stays a deliberate user gesture.
 */
class MeckaBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        Timber.d("MeckaBootReceiver: $action")

        val stateManager = StateManager.getInstance(context)
        stateManager.setState("last_boot_time", System.currentTimeMillis())
        stateManager.setState("boot_action", action)

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            stateManager.setState("last_update_time", System.currentTimeMillis())
            return
        }

        // Only touch the application object; do not start microphone capture.
        if (context.applicationContext is MeckaApplication) {
            stateManager.setState("boot_agents_ready", true)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            stateManager.setState("boot_supported", true)
        }
    }
}
