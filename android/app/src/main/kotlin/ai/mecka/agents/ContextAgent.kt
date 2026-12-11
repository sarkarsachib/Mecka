package ai.mecka.agents

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.MessagePriority
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import ai.mecka.pal.SystemAccessor
import timber.log.Timber

class ContextAgent(
    stateManager: StateManager,
    securityManager: SecurityManager,
    hardwareManager: HardwareManager,
    private val systemAccessor: SystemAccessor,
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

    /** Reads the device snapshot through the platform abstraction layer. */
    private fun updateDeviceState() {
        val deviceState = try {
            systemAccessor.getDeviceState()
        } catch (e: Exception) {
            Timber.e(e, "Device state unavailable")
            return
        }

        stateManager.setState("battery_level", deviceState.batteryLevel)
        stateManager.setState("is_charging", deviceState.isCharging)
        stateManager.setState("is_screen_on", deviceState.isScreenOn)
        stateManager.setState("network_type", deviceState.networkType)
        stateManager.setState("network_strength", deviceState.networkStrength)
        stateManager.setState("storage_available", deviceState.storageAvailable)
        stateManager.setState("memory_available", deviceState.memoryAvailable)

        if (deviceState.networkType != lastNetworkType) {
            Timber.d("Network changed: $lastNetworkType -> ${deviceState.networkType}")
            broadcastContextChange(
                "NETWORK_CHANGED",
                mapOf("from" to lastNetworkType, "to" to deviceState.networkType)
            )
            lastNetworkType = deviceState.networkType
        }

        Timber.d(
            "Device state updated: battery=${deviceState.batteryLevel}%, " +
                "charging=${deviceState.isCharging}, screenOn=${deviceState.isScreenOn}, " +
                "network=${deviceState.networkType}"
        )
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
