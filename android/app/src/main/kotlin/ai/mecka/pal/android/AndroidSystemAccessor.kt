package ai.mecka.pal.android

import ai.mecka.pal.DeviceState
import ai.mecka.pal.GestureType
import ai.mecka.pal.Notification
import ai.mecka.pal.NotificationAction
import ai.mecka.pal.SystemAccessor
import ai.mecka.services.GenosAccessibilityService
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.lang.ref.WeakReference

/**
 * Android implementation of [SystemAccessor] (docs/PAL_INTERFACES.md §1).
 *
 * Uses [PackageManager] for app launches and permissions, the accessibility
 * service for gestures, [NotificationManagerCompat] for notifications and the
 * system services for device state.
 */
class AndroidSystemAccessor(
    private val context: Context
) : SystemAccessor {

    private var accessibilityService: WeakReference<GenosAccessibilityService>? = null
    private var activity: WeakReference<Activity>? = null

    private val batteryManager: BatteryManager? by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    }

    private val powerManager: PowerManager by lazy {
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    }

    private val connectivityManager: ConnectivityManager? by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    /** Registers the live accessibility service used for gestures. */
    fun attachAccessibilityService(service: GenosAccessibilityService?) {
        accessibilityService = service?.let { WeakReference(it) }
    }

    /** Registers the foreground activity so permission dialogs can be shown. */
    fun attachActivity(activity: Activity?) {
        this.activity = activity?.let { WeakReference(it) }
    }

    override fun openApp(packageName: String): Boolean {
        if (packageName.isBlank()) return false

        accessibilityService?.get()?.let { service ->
            if (service.launchApp(packageName)) return true
        }

        val launchIntent = try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (e: Exception) {
            Timber.e(e, "Unable to resolve launch intent for $packageName")
            null
        } ?: run {
            Timber.w("No launchable activity for $packageName")
            return false
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launchIntent)
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to launch $packageName")
            false
        }
    }

    override fun executeGesture(gesture: GestureType): Boolean {
        val service = accessibilityService?.get()
        if (service == null) {
            Timber.w("Gesture ${gesture.name} requires the accessibility service")
            return false
        }
        val metrics = context.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val centerX = width / 2
        val centerY = height / 2
        val quarter = (height / 4).coerceAtLeast(1)
        val quarterW = (width / 4).coerceAtLeast(1)

        return when (gesture) {
            GestureType.TAP -> service.performTap(centerX, centerY)
            GestureType.DOUBLE_TAP -> service.performTap(centerX, centerY) &&
                service.wait(80) &&
                service.performTap(centerX, centerY)
            GestureType.LONG_PRESS -> service.performLongPress(centerX, centerY)
            GestureType.SWIPE_UP, GestureType.SCROLL_DOWN ->
                service.performSwipe(centerX, centerY + quarter, centerX, centerY - quarter, 300)
            GestureType.SWIPE_DOWN, GestureType.SCROLL_UP ->
                service.performSwipe(centerX, centerY - quarter, centerX, centerY + quarter, 300)
            GestureType.SWIPE_LEFT ->
                service.performSwipe(centerX + quarterW, centerY, centerX - quarterW, centerY, 300)
            GestureType.SWIPE_RIGHT ->
                service.performSwipe(centerX - quarterW, centerY, centerX + quarterW, centerY, 300)
            GestureType.PINCH_IN -> service.performPinch(centerX, centerY, true)
            GestureType.PINCH_OUT -> service.performPinch(centerX, centerY, false)
            GestureType.CUSTOM -> false
        }
    }

    override fun getNotifications(): List<Notification> {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return emptyList()

        val systemManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        return systemManager?.activeNotifications.orEmpty().map { sbn ->
            val extras = sbn.notification.extras
            Notification(
                id = sbn.key ?: sbn.id.toString(),
                packageName = sbn.packageName ?: "",
                title = extras.getCharSequence("android.title")?.toString().orEmpty(),
                text = extras.getCharSequence("android.text")?.toString().orEmpty(),
                timestamp = sbn.postTime,
                priority = sbn.notification.priority,
                actions = sbn.notification.actions?.mapIndexed { index, action ->
                    NotificationAction(
                        id = index.toString(),
                        title = action.title?.toString().orEmpty()
                    )
                }.orEmpty()
            )
        }
    }

    override fun getDeviceState(): DeviceState {
        val batteryLevel = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = batteryManager?.isCharging ?: false

        val capabilities = connectivityManager?.let { cm ->
            cm.getNetworkCapabilities(cm.activeNetwork)
        }
        val networkType = when {
            capabilities == null -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            else -> "unknown"
        }
        val networkStrength = capabilities?.let {
            if (it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) 100 else 0
        } ?: 0

        val storage = StatFs(Environment.getDataDirectory().absolutePath)
        val storageAvailable = storage.availableBytes

        val memoryInfo = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)
            ?.getMemoryInfo(memoryInfo)

        return DeviceState(
            batteryLevel = batteryLevel,
            isCharging = charging,
            isScreenOn = powerManager.isInteractive,
            networkType = networkType,
            networkStrength = networkStrength,
            storageAvailable = storageAvailable,
            memoryAvailable = memoryInfo.availMem
        )
    }

    override fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    override fun requestPermission(permission: String, callback: (Boolean) -> Unit) {
        if (hasPermission(permission)) {
            callback(true)
            return
        }
        val host = activity?.get()
        if (host == null) {
            Timber.w("No activity attached; cannot request $permission")
            callback(false)
            return
        }
        ActivityCompat.requestPermissions(host, arrayOf(permission), REQUEST_CODE_PERMISSION)
        // The result arrives in the activity's onRequestPermissionsResult; poll
        // once so the callback still resolves for fire-and-forget callers.
        android.os.Handler(host.mainLooper).postDelayed({
            callback(hasPermission(permission))
        }, PERMISSION_POLL_DELAY_MS)
    }

    /** Whether the accessibility service is currently running. */
    fun isAccessibilityServiceEnabled(): Boolean {
        val expected = "${context.packageName}/${GenosAccessibilityService.SERVICE_ID}"
        val enabled = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    /** Whether the notification listener is currently enabled. */
    fun isNotificationListenerEnabled(): Boolean {
        val enabled = android.provider.Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { it.contains(context.packageName) }
    }

    companion object {
        const val REQUEST_CODE_PERMISSION = 1003
        private const val PERMISSION_POLL_DELAY_MS = 500L
    }
}
