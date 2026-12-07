package ai.mecka.pal

/** Cross-platform gesture types (docs/PAL_INTERFACES.md). */
enum class GestureType {
    TAP,
    DOUBLE_TAP,
    SWIPE_UP,
    SWIPE_DOWN,
    SWIPE_LEFT,
    SWIPE_RIGHT,
    LONG_PRESS,
    PINCH_IN,
    PINCH_OUT,
    SCROLL_UP,
    SCROLL_DOWN,
    CUSTOM
}

data class Point(val x: Int, val y: Int)

data class Gesture(
    val type: GestureType,
    val x: Int = 0,
    val y: Int = 0,
    val x2: Int = 0,
    val y2: Int = 0,
    val duration: Long = 0,
    val customPath: List<Point>? = null
)

data class NotificationAction(
    val id: String,
    val title: String,
    val intent: String? = null
)

data class Notification(
    val id: String,
    val packageName: String,
    val title: String,
    val text: String,
    val timestamp: Long,
    val priority: Int,
    val actions: List<NotificationAction> = emptyList()
)

data class DeviceState(
    val batteryLevel: Int,
    val isCharging: Boolean,
    val isScreenOn: Boolean,
    val networkType: String,
    val networkStrength: Int,
    val storageAvailable: Long,
    val memoryAvailable: Long
)

data class BluetoothDevice(
    val id: String,
    val name: String,
    val macAddress: String,
    val deviceType: String,
    val isConnected: Boolean,
    val batteryLevel: Int? = null
)

data class AudioDevice(
    val id: String,
    val name: String,
    val type: String,
    val isConnected: Boolean
)

/** Consistent PAL failure model (docs/PAL_INTERFACES.md). */
sealed class PalError : Exception() {
    data class PermissionDenied(val permission: String) : PalError() {
        override val message: String get() = "Permission denied: $permission"
    }

    data class DeviceNotAvailable(val deviceId: String) : PalError() {
        override val message: String get() = "Device not available: $deviceId"
    }

    data class OperationFailed(val operation: String, override val cause: Throwable?) : PalError() {
        override val message: String get() = "Operation failed: $operation"
    }

    data class NotSupported(val feature: String) : PalError() {
        override val message: String get() = "Not supported: $feature"
    }

    data object Timeout : PalError() {
        override val message: String get() = "Operation timed out"
    }
}

/** Result wrapper used by PAL implementations that do not throw. */
sealed class PalResult<out T> {
    data class Success<T>(val value: T) : PalResult<T>()
    data class Failure(val error: PalError) : PalResult<Nothing>()

    fun getOrNull(): T? = (this as? Success)?.value
    fun errorOrNull(): PalError? = (this as? Failure)?.error
    val isSuccess: Boolean get() = this is Success
}
