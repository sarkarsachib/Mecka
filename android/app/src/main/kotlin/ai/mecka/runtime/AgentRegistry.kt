package ai.mecka.runtime

import ai.mecka.agents.AgentBase
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Central registry and message bus for all agents (spec §2).
 *
 * Owns the [MessageRouter], the [ArbitrationManager] and the shared
 * [AuditTrail] so conflict decisions made anywhere in the app are recorded in
 * one place.
 */
class AgentRegistry(
    private val context: Context,
    private val stateManager: StateManager,
    private val securityManager: SecurityManager,
    private val hardwareManager: HardwareManager
) {

    private val agents = ConcurrentHashMap<String, AgentBase>()
    private val messageRouter = MessageRouter()

    /** Priority arbitration for resource conflicts (spec §3). */
    val arbitration = ArbitrationManager()

    /** Shared, bounded audit trail (spec §3.5). */
    val auditTrail: AuditTrail get() = arbitration.auditTrail

    private val registryScope = CoroutineScope(Dispatchers.Default + Job())

    fun registerAgent(agent: AgentBase): Boolean {
        if (agents.containsKey(agent.agentId)) {
            Timber.w("Agent ${agent.agentId} already registered")
            return false
        }

        agents[agent.agentId] = agent
        stateManager.setState("agent_count", agents.size)
        Timber.d("Registered agent: ${agent.agentId} (${agent.category})")
        return true
    }

    fun unregisterAgent(agentId: String): Boolean {
        val agent = agents.remove(agentId)
        if (agent != null) {
            agent.shutdown()
            stateManager.setState("agent_count", agents.size)
            Timber.d("Unregistered agent: $agentId")
            return true
        }
        return false
    }

    fun getAgent(agentId: String): AgentBase? = agents[agentId]

    fun startAgent(agentId: String): Boolean {
        val agent = agents[agentId] ?: return false
        return agent.start()
    }

    fun stopAgent(agentId: String): Boolean {
        val agent = agents[agentId] ?: return false
        return agent.shutdown()
    }

    fun sendMessage(message: AgentMessage) {
        registryScope.launch {
            messageRouter.routeMessage(message, agents)
        }
    }

    fun broadcastMessage(message: AgentMessage) {
        registryScope.launch {
            messageRouter.broadcastMessage(message, agents)
        }
    }

    fun initializeAllAgents() {
        agents.values.forEach { agent ->
            agent.initialize()
        }
    }

    fun startAllAgents() {
        agents.values.forEach { agent ->
            agent.start()
        }
    }

    fun shutdownAllAgents() {
        agents.values.forEach { agent ->
            agent.shutdown()
        }
        agents.clear()
        stateManager.setState("agent_count", 0)
    }

    fun getAgentCount(): Int = agents.size

    fun getAllAgentIds(): List<String> = agents.keys.toList()

    fun getAgents(): List<AgentBase> = agents.values.toList()

    fun isHealthy(): Boolean =
        agents.isNotEmpty() && agents.values.all { it.getCurrentState() == AgentState.RUNNING }

    /** Submits competing intents for arbitration and records the decision. */
    fun arbitrate(intents: List<Intent>): ArbitrationDecision {
        val decision = arbitration.arbitrate(intents)
        stateManager.setState("last_arbitration", decision.reasoning)
        return decision
    }

    fun getMessageStats(): Map<String, Long> = mapOf(
        "delivered" to messageRouter.deliveredCount(),
        "dropped" to messageRouter.droppedCount()
    )

    companion object {
        private var instance: AgentRegistry? = null

        fun getInstance(
            context: Context,
            stateManager: StateManager,
            securityManager: SecurityManager,
            hardwareManager: HardwareManager
        ): AgentRegistry {
            return instance ?: synchronized(this) {
                instance ?: AgentRegistry(context, stateManager, securityManager, hardwareManager).also {
                    instance = it
                }
            }
        }
    }
}
