package ai.mecka.agents

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.AgentState
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Base class for every Mecka agent.
 *
 * Implements the lifecycle contract described in the architecture specification
 * (§2 Agent Lifecycle) and exposes the agent's [category] so that the
 * [ai.mecka.runtime.ArbitrationManager] can resolve conflicts by priority.
 */
abstract class AgentBase(
    val agentId: String,
    val agentName: String,
    val agentDescription: String,
    protected val stateManager: StateManager,
    protected val securityManager: SecurityManager,
    protected val hardwareManager: HardwareManager,
    protected val agentRegistry: AgentRegistry? = null,
    /** Priority category from specification §3.1 (lower ordinal == higher priority). */
    val category: AgentCategory = AgentCategory.CONTEXT
) {

    protected val agentScope = CoroutineScope(Dispatchers.Default + Job())

    @Volatile
    private var agentState: AgentState = AgentState.IDLE

    /** Number of messages this agent has processed, used for metrics/debug overlay. */
    @Volatile
    var processedMessageCount: Long = 0L
        private set

    // Agent lifecycle methods
    open fun initialize(): Boolean {
        Timber.d("$agentName initializing")
        agentState = AgentState.INITIALIZING
        stateManager.setState("${agentId}_state", AgentState.INITIALIZING.name)
        return true
    }

    open fun start(): Boolean {
        Timber.d("$agentName starting")
        agentState = AgentState.RUNNING
        stateManager.setState("${agentId}_state", AgentState.RUNNING.name)
        return true
    }

    open fun pause(): Boolean {
        Timber.d("$agentName pausing")
        agentState = AgentState.PAUSED
        stateManager.setState("${agentId}_state", AgentState.PAUSED.name)
        return true
    }

    open fun resume(): Boolean {
        Timber.d("$agentName resuming")
        agentState = AgentState.RUNNING
        stateManager.setState("${agentId}_state", AgentState.RUNNING.name)
        return true
    }

    open fun shutdown(): Boolean {
        Timber.d("$agentName shutting down")
        agentState = AgentState.SHUTDOWN
        stateManager.setState("${agentId}_state", AgentState.SHUTDOWN.name)
        agentScope.coroutineContext.cancelChildren()
        return true
    }

    // Message handling
    open fun onMessage(message: AgentMessage): Boolean {
        Timber.d("$agentName received message: ${message.intent}")
        processedMessageCount++
        return true
    }

    // Error handling
    open fun onError(error: Exception): Boolean {
        Timber.e(error, "$agentName encountered error")
        stateManager.setState("${agentId}_last_error", error.message ?: error.javaClass.simpleName)
        return true
    }

    // State management
    open fun onStateChanged(stateName: String, newValue: Any) {
        // Can be overridden by subclasses
    }

    // Helper methods
    protected fun sendMessage(message: AgentMessage) {
        agentRegistry?.sendMessage(message) ?: Timber.w("No agentRegistry available for $agentId")
    }

    fun getCurrentState(): AgentState {
        return agentState
    }

    /** Convenience for subclasses that need a fire-and-forget coroutine. */
    protected fun launch(block: suspend CoroutineScope.() -> Unit): Job = agentScope.launch(block = block)

    companion object {
        const val AGENT_PREFIX = "agent_"
    }
}
