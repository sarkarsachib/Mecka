package ai.mecka.agents

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.MessagePriority
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import ai.mecka.services.GenosAccessibilityService
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Executes commands produced by the listener agent.
 *
 * Every command is checked against [commandPolicy] before anything happens.
 * Commands that need the accessibility service fail cleanly when it is not
 * connected instead of pretending to succeed.
 */
class ExecutorAgent(
    private val context: Context,
    stateManager: StateManager,
    securityManager: SecurityManager,
    hardwareManager: HardwareManager,
    agentRegistry: AgentRegistry? = null
) : AgentBase(
    agentId = "executor_agent",
    agentName = "Executor Agent",
    agentDescription = "Executes commands via Accessibility Service and reports results",
    stateManager = stateManager,
    securityManager = securityManager,
    hardwareManager = hardwareManager,
    agentRegistry = agentRegistry,
    category = AgentCategory.EXECUTOR
) {

    private var accessibilityService: WeakReference<GenosAccessibilityService>? = null

    /** Minimum confidence a detected command needs before it is executed. */
    @Volatile
    var minimumConfidence: Float = DEFAULT_MIN_CONFIDENCE

    /**
     * Commands that are allowed to run, mapped to the Android permission they
     * require (or null when the command needs no runtime permission).
     */
    private val commandPolicy: MutableMap<String, String?> = ConcurrentHashMap(
        mapOf(
            COMMAND_OPEN_CAMERA to null,
            COMMAND_OPEN_SETTINGS to null,
            COMMAND_GO_BACK to null,
            COMMAND_GO_HOME to null,
            COMMAND_OPEN_APP to null,
            COMMAND_SCROLL to null,
            COMMAND_TYPE_TEXT to null,
            COMMAND_LISTEN to Manifest.permission.RECORD_AUDIO
        )
    )

    /** Commands that must never run, regardless of who asks. */
    private val deniedCommands: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(listOf("factory reset", "wipe data", "uninstall mecka", "disable accessibility"))
    }

    override fun initialize(): Boolean {
        super.initialize()
        Timber.d("ExecutorAgent initialized with ${commandPolicy.size} permitted commands")
        return true
    }

    override fun start(): Boolean {
        super.start()
        Timber.d("ExecutorAgent started")
        return true
    }

    override fun onMessage(message: AgentMessage): Boolean {
        super.onMessage(message)

        when (message.intent) {
            "COMMAND_DETECTED" -> handleCommandDetected(message)
            "ACCESSIBILITY_SERVICE_READY" -> Timber.d("Accessibility service ready")
            "ACCESSIBILITY_SERVICE_LOST" -> accessibilityService = null
        }

        return true
    }

    private fun handleCommandDetected(message: AgentMessage) {
        val command = message.payload["command"] as? String ?: return
        val confidence = message.payload["confidence"] as? Float ?: 0.0f

        Timber.d("Received command: $command (confidence: $confidence)")

        if (confidence < minimumConfidence) {
            Timber.w("Command '$command' rejected: confidence $confidence < $minimumConfidence")
            sendExecutionResult("LOW_CONFIDENCE", "Confidence below threshold", false)
            return
        }

        val denial = permissionDenial(command)
        if (denial != null) {
            Timber.w("Command '$command' not permitted: $denial")
            sendExecutionResult("PERMISSION_DENIED", denial, false)
            return
        }

        when (command) {
            COMMAND_OPEN_CAMERA -> executeOpenCamera()
            COMMAND_OPEN_SETTINGS -> executeOpenSettings()
            COMMAND_GO_BACK -> executeGoBack()
            COMMAND_GO_HOME -> executeGoHome()
            COMMAND_OPEN_APP -> {
                val pkg = message.payload["package"] as? String
                if (pkg.isNullOrBlank()) {
                    sendExecutionResult("INVALID_COMMAND", "Missing package name", false)
                } else {
                    executeOpenApp(pkg)
                }
            }
            COMMAND_SCROLL -> {
                val direction = message.payload["direction"] as? String ?: "down"
                executeScroll(direction)
            }
            COMMAND_TYPE_TEXT -> {
                val text = message.payload["text"] as? String
                if (text.isNullOrEmpty()) {
                    sendExecutionResult("INVALID_COMMAND", "Missing text", false)
                } else {
                    executeTypeText(text)
                }
            }
            else -> {
                Timber.w("Unknown command: $command")
                sendExecutionResult("UNKNOWN_COMMAND", "Command not recognized", false)
            }
        }
    }

    /**
     * Returns null when [command] may run, otherwise the reason it may not.
     *
     * Checks, in order: explicit deny list, command policy, required runtime
     * permission, and accessibility availability for automation commands.
     */
    private fun permissionDenial(command: String): String? {
        if (deniedCommands.contains(command.lowercase())) {
            return "Command is permanently denied by policy"
        }
        if (!commandPolicy.containsKey(command)) {
            return "Command '$command' is not in the permitted command set"
        }

        commandPolicy[command]?.let { permission ->
            if (ContextCompat.checkSelfPermission(context, permission) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return "Missing permission: $permission"
            }
        }

        if (command in automationCommands && accessibilityService?.get() == null) {
            return "Accessibility service is not connected"
        }

        return null
    }

    fun isCommandPermitted(command: String): Boolean = permissionDenial(command) == null

    fun addPermittedCommand(command: String, permission: String? = null) {
        commandPolicy[command] = permission
    }

    fun removePermittedCommand(command: String) {
        commandPolicy.remove(command)
    }

    fun getPermittedCommands(): Set<String> = commandPolicy.keys.toSet()

    private fun executeOpenCamera() {
        launch {
            try {
                val intent = context.packageManager.getLaunchIntentForPackage(CAMERA_PACKAGE)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    sendExecutionResult("SUCCESS", "Camera opened", true)
                } else {
                    val service = accessibilityService?.get()
                    if (service != null && service.launchApp(CAMERA_PACKAGE)) {
                        sendExecutionResult("SUCCESS", "Camera opened via accessibility", true)
                    } else {
                        sendExecutionResult(
                            "FAILURE",
                            "No camera app found and no accessibility service",
                            false
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to open camera")
                sendExecutionResult("FAILURE", "Failed to open camera: ${e.message}", false)
            }
        }
    }

    private fun executeOpenSettings() {
        launch {
            try {
                val intent = Intent(android.provider.Settings.ACTION_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                sendExecutionResult("SUCCESS", "Settings opened", true)
            } catch (e: Exception) {
                Timber.e(e, "Failed to open settings")
                sendExecutionResult("FAILURE", "Failed to open settings: ${e.message}", false)
            }
        }
    }

    private fun executeGoBack() {
        launch {
            val service = accessibilityService?.get()
            if (service == null) {
                sendExecutionResult("FAILURE", "No accessibility service available", false)
                return@launch
            }
            val performed = service.performGlobalBack()
            if (performed) {
                sendExecutionResult("SUCCESS", "Back navigation performed", true)
            } else {
                sendExecutionResult("FAILURE", "Back navigation was rejected", false)
            }
        }
    }

    private fun executeGoHome() {
        launch {
            val service = accessibilityService?.get()
            val performed = service?.performGlobalHome() ?: false
            if (performed) {
                sendExecutionResult("SUCCESS", "Home navigation performed", true)
                return@launch
            }
            try {
                val intent = Intent(Intent.ACTION_MAIN)
                intent.addCategory(Intent.CATEGORY_HOME)
                intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                context.startActivity(intent)
                sendExecutionResult("SUCCESS", "Go home executed", true)
            } catch (e: Exception) {
                Timber.e(e, "Failed to execute go home")
                sendExecutionResult("FAILURE", "Failed to execute go home: ${e.message}", false)
            }
        }
    }

    private fun executeOpenApp(packageName: String) {
        launch {
            val service = accessibilityService?.get()
            if (service != null && service.launchApp(packageName)) {
                sendExecutionResult("SUCCESS", "Launched $packageName", true)
                return@launch
            }
            try {
                val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                if (intent == null) {
                    sendExecutionResult("FAILURE", "No launchable activity for $packageName", false)
                    return@launch
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                sendExecutionResult("SUCCESS", "Launched $packageName", true)
            } catch (e: Exception) {
                Timber.e(e, "Failed to launch $packageName")
                sendExecutionResult("FAILURE", "Failed to launch $packageName: ${e.message}", false)
            }
        }
    }

    private fun executeScroll(direction: String) {
        launch {
            val service = accessibilityService?.get()
            if (service == null) {
                sendExecutionResult("FAILURE", "No accessibility service available", false)
                return@launch
            }
            val performed = service.performScroll(direction, DEFAULT_SCROLL_AMOUNT)
            sendExecutionResult(
                if (performed) "SUCCESS" else "FAILURE",
                if (performed) "Scrolled $direction" else "Nothing to scroll $direction",
                performed
            )
        }
    }

    private fun executeTypeText(text: String) {
        launch {
            val service = accessibilityService?.get()
            if (service == null) {
                sendExecutionResult("FAILURE", "No accessibility service available", false)
                return@launch
            }
            val performed = service.typeText(text)
            sendExecutionResult(
                if (performed) "SUCCESS" else "FAILURE",
                if (performed) "Text entered" else "No editable field focused",
                performed
            )
        }
    }

    private fun sendExecutionResult(status: String, message: String, success: Boolean) {
        sendMessage(
            AgentMessage(
                messageId = "execution_result_${System.currentTimeMillis()}",
                sourceAgentId = agentId,
                targetAgentId = "context_agent",
                intent = "ACTION_EXECUTED",
                priority = MessagePriority.NORMAL,
                payload = mapOf(
                    "status" to status,
                    "message" to message,
                    "success" to success,
                    "timestamp" to System.currentTimeMillis()
                )
            )
        )
    }

    fun setAccessibilityService(service: GenosAccessibilityService) {
        this.accessibilityService = WeakReference(service)
    }

    fun clearAccessibilityService() {
        this.accessibilityService = null
    }

    companion object {
        const val COMMAND_OPEN_CAMERA = "open camera"
        const val COMMAND_OPEN_SETTINGS = "open settings"
        const val COMMAND_GO_BACK = "go back"
        const val COMMAND_GO_HOME = "go home"
        const val COMMAND_OPEN_APP = "open app"
        const val COMMAND_SCROLL = "scroll"
        const val COMMAND_TYPE_TEXT = "type text"
        const val COMMAND_LISTEN = "listen"

        private const val CAMERA_PACKAGE = "com.android.camera"
        private const val DEFAULT_MIN_CONFIDENCE = 0.6f
        private const val DEFAULT_SCROLL_AMOUNT = 1

        /** Commands that require a connected accessibility service. */
        val automationCommands: Set<String> = setOf(
            COMMAND_GO_BACK,
            COMMAND_GO_HOME,
            COMMAND_OPEN_APP,
            COMMAND_SCROLL,
            COMMAND_TYPE_TEXT
        )
    }
}
