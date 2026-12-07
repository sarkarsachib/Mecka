package ai.mecka

import android.app.Application
import ai.mecka.agents.ContextAgent
import ai.mecka.agents.ExecutorAgent
import ai.mecka.agents.ListenerAgent
import ai.mecka.hardware.HardwareManager
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.services.AgentHealthWorker
import timber.log.Timber

class MeckaApplication : Application() {

    lateinit var agentRegistry: AgentRegistry
    lateinit var stateManager: StateManager
    lateinit var securityManager: SecurityManager
    lateinit var hardwareManager: HardwareManager

    @Volatile
    private var agentsStarted = false

    override fun onCreate() {
        super.onCreate()
        instance = this

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        stateManager = StateManager.getInstance(this)
        securityManager = SecurityManager.getInstance(this)
        hardwareManager = HardwareManager.getInstance(this)
        agentRegistry = AgentRegistry.getInstance(this, stateManager, securityManager, hardwareManager)

        securityManager.initialize()
        hardwareManager.initialize()

        registerAgents()
        AgentHealthWorker.schedule(this)
        stateManager.setState("app_initialized", true)

        Timber.d("MeckaApplication initialized with ${agentRegistry.getAgentCount()} agents")
    }

    /**
     * Creates and registers the baseline agent set (spec §9.4 Phase 2).
     *
     * Agents are registered here but only started by [startAgents], which the
     * foreground service calls once the user has granted the required
     * permissions.
     */
    private fun registerAgents() {
        if (agentRegistry.getAgentCount() > 0) return

        agentRegistry.registerAgent(
            ContextAgent(this, stateManager, securityManager, hardwareManager, agentRegistry)
        )
        agentRegistry.registerAgent(
            ExecutorAgent(this, stateManager, securityManager, hardwareManager, agentRegistry)
        )
        agentRegistry.registerAgent(
            ListenerAgent(this, stateManager, securityManager, hardwareManager, agentRegistry)
        )

        agentRegistry.initializeAllAgents()
    }

    /** Initializes and starts every registered agent. Safe to call twice. */
    fun startAgents() {
        if (agentsStarted) return
        synchronized(this) {
            if (agentsStarted) return
            agentRegistry.initializeAllAgents()
            agentRegistry.startAllAgents()
            agentsStarted = true
            stateManager.setState("agents_started", true)
            Timber.d("All agents started")
        }
    }

    fun stopAgents() {
        synchronized(this) {
            agentRegistry.shutdownAllAgents()
            agentsStarted = false
            stateManager.setState("agents_started", false)
            Timber.d("All agents stopped")
        }
    }

    companion object {
        lateinit var instance: MeckaApplication
            private set
    }
}
