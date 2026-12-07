package ai.mecka.services

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ai.mecka.MeckaApplication
import ai.mecka.runtime.AgentState
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Periodic background health check for the agent runtime (spec §9.4 Phase 4).
 *
 * The foreground service keeps the agents alive; this worker only verifies the
 * runtime is still healthy while the app is in the background and restarts
 * agents that died, so a killed capture thread does not silently disable Mecka.
 */
class AgentHealthWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? MeckaApplication ?: return Result.failure()
        val registry = app.agentRegistry

        if (registry.getAgentCount() == 0) {
            Timber.w("Health check: no agents registered")
            return Result.success()
        }

        val stalled = registry.getAgents().filter { agent ->
            agent.getCurrentState() !in setOf(AgentState.RUNNING, AgentState.PAUSED)
        }

        stalled.forEach { agent ->
            Timber.w("Health check: restarting ${agent.agentId} (${agent.getCurrentState()})")
            agent.initialize()
            agent.start()
        }

        app.stateManager.setState("health_check_stalled_agents", stalled.size)
        app.stateManager.setState("health_check_time", System.currentTimeMillis())
        app.stateManager.setState("agents_healthy", registry.isHealthy())

        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "mecka_agent_health"
        private const val INTERVAL_MINUTES = 15L

        /** Schedules (or refreshes) the periodic health check. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AgentHealthWorker>(
                INTERVAL_MINUTES,
                TimeUnit.MINUTES
            ).setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .build()
            ).build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
