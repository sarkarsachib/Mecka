package ai.mecka.agents

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.MessagePriority
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import timber.log.Timber

class ContextAgent(
    private val context: Context,
    stateManager: StateManager,
    securityManager: SecurityManager,
    hardwareManager: HardwareManager,
    agentRegistry: AgentRegistry? = null
) : AgentBase(
    agentId = "context_agent",
    agentName = "Context Agent",
    agentDescription = "Tracks device state, app context, and publishes state changes",
    stateManager = stateManager,
    securityManager = securityManager,
    hardwareManager = hardwareManager,
    agentRegistry = agentRegistry,
    category = AgentCategory.CONTEXT
) {

    private val batteryManager: BatteryManager? by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    }

    private val powerManager: PowerManager by lazy {
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    }

    private val connectivityManager: ConnectivityManager? by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private var lastNetworkType: String = "unknown"

    override fun initialize(): Boolean {
        super.initialize()
        updateDeviceState()
        Timber.d("ContextAgent initialized")
        return true
    }

    override fun start(): Boolean {
        super.start()

        launch {
            while (getCurrentState() == ai.mecka.runtime.AgentState.RUNNING) {
                updateDeviceState()
                kotlinx.coroutines.delay(CONTEXT_UPDATE_INTERVAL)
            }
        }

        Timber.d("ContextAgent started")
        return true
    }

    override fun onMessage(message: AgentMessage): Boolean {
        super.onMessage(message)

        when (message.intent) {
            "WINDOW_CHANGED" -> handleWindowChanged(message)
            "CONTENT_CHANGED" -> handleContentChanged(message)
            "VIEW_CLICKED" -> handleViewClicked(message)
            "WAKE_WORD_DETECTED" -> handleWakeWordDetected()
            "ACTION_EXECUTED" -> handleActionExecuted(message)
            "NOTIFICATION_RECEIVED" -> handleNotificationReceived(message)
        }

        return true
    }

    private fun handleWindowChanged(message: AgentMessage) {
        val packageName = message.payload["package"] as? String ?: "unknown"
        val activity = message.payload["activity"] as? String ?: "unknown"

        Timber.d("Window changed to: $packageName/$activity")

        stateManager.setState("current_app_package", packageName)
        stateManager.setState("current_app_activity", activity)

        broadcastContextChange(
            "APP_CHANGED",
            mapOf("package" to packageName, "activity" to activity)
        )
    }

    private fun handleContentChanged(message: AgentMessage) {
        val packageName = message.payload["package"] as? String ?: "unknown"
        val nodeCount = message.payload["node_count"] as? Int ?: 0
        stateManager.setState("content_node_count", nodeCount)
        broadcastContextChange(
            "CONTENT_CHANGED",
            mapOf("package" to packageName, "node_count" to nodeCount)
        )
    }

    private fun handleViewClicked(message: AgentMessage) {
        val viewId = message.payload["view_id"] as? String ?: ""
        val label = message.payload["label"] as? String ?: ""
        stateManager.setState("last_click_view_id", viewId)
        stateManager.setState("last_click_label", label)
        broadcastContextChange(
            "VIEW_CLICKED",
            mapOf("view_id" to viewId, "label" to label)
        )
    }

    private fun handleWakeWordDetected() {
        Timber.d("Wake word detected - updating context")
        stateManager.setState("last_wake_word_time", System.currentTimeMillis())
        broadcastContextChange(
            "WAKE_WORD_DETECTED",
            mapOf("timestamp" to System.currentTimeMillis())
        )
    }

    private fun handleActionExecuted(message: AgentMessage) {
        val status = message.payload["status"] as? String ?: "unknown"
        val success = message.payload["success"] as? Boolean ?: false

        Timber.d("Action executed: $status (success: $success)")

        stateManager.setState("last_action_status", status)
        stateManager.setState("last_action_success", success)

        broadcastContextChange(
            "ACTION_EXECUTED",
            mapOf(
                "status" to status,
                "success" to success,
                "timestamp" to System.currentTimeMillis()
            )
        )
    }

    private fun handleNotificationReceived(message: AgentMessage) {
        val packageName = message.payload["package"] as? String ?: "unknown"
        val title = message.payload["title"] as? String ?: ""
        val text = message.payload["text"] as? String ?: ""

        Timber.d("Notification received: $packageName - $title: $text")

        stateManager.setState("last_notification_package", packageName)
        stateManager.setState("last_notification_time", System.currentTimeMillis())

        broadcastContextChange(
            "NOTIFICATION_RECEIVED",
            mapOf("package" to packageName, "title" to title, "text" to text)
        )
    }

    private fun updateDeviceState() {
        val batteryLevel = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val isCharging = batteryManager?.isCharging ?: false
        val isScreenOn = powerManager.isInteractive

        val networkType = detectNetworkType()
        val networkStrength = detectNetworkStrength()

        stateManager.setState("battery_level", batteryLevel)
        stateManager.setState("is_charging", isCharging)
        stateManager.setState("is_screen_on", isScreenOn)
        stateManager.setState("network_type", networkType)
        stateManager.setState("network_strength", networkStrength)

        if (networkType != lastNetworkType) {
            Timber.d("Network changed: $lastNetworkType -> $networkType")
            broadcastContextChange(
                "NETWORK_CHANGED",
                mapOf("from" to lastNetworkType, "to" to networkType)
            )
            lastNetworkType = networkType
        }

        Timber.d("Device state updated: battery=$batteryLevel%, charging=$isCharging, screenOn=$isScreenOn, network=$networkType")
    }

    /** Reports the transport of the active network (spec §4.1 capabilities). */
    private fun detectNetworkType(): String {
        val cm = connectivityManager ?: return "unavailable"
        return try {
            val network = cm.activeNetwork ?: return "none"
            val caps = cm.getNetworkCapabilities(network) ?: return "none"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                else -> "unknown"
            }
        } catch (e: SecurityException) {
            Timber.w("Missing ACCESS_NETWORK_STATE permission")
            "denied"
        } catch (e: Exception) {
            Timber.e(e, "Network state detection failed")
            "error"
        }
    }

    /**
     * Coarse signal quality: 100 when the network has validated internet
     * access, 50 when it is connected but unvalidated, 0 when offline.
     */
    private fun detectNetworkStrength(): Int {
        val cm = connectivityManager ?: return 0
        return try {
            val network = cm.activeNetwork ?: return 0
            val caps = cm.getNetworkCapabilities(network) ?: return 0
            when {
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 100
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> 50
                else -> 25
            }
        } catch (e: Exception) {
            0
        }
    }

    private fun broadcastContextChange(changeType: String, details: Map<String, Any>) {
        sendMessage(
            AgentMessage(
                messageId = "context_change_${System.currentTimeMillis()}",
                sourceAgentId = agentId,
                targetAgentId = "*",
                intent = "CONTEXT_CHANGED",
                priority = MessagePriority.NORMAL,
                payload = mapOf(
                    "change_type" to changeType,
                    "details" to details,
                    "timestamp" to System.currentTimeMillis()
                )
            )
        )
    }

    companion object {
        const val CONTEXT_UPDATE_INTERVAL = 5000L // 5 seconds
    }
}
