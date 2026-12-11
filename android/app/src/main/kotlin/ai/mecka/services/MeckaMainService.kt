package ai.mecka.services

import ai.mecka.MeckaApplication
import ai.mecka.agents.ContextAgent
import ai.mecka.agents.ExecutorAgent
import ai.mecka.agents.ListenerAgent
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.StateManager
import ai.mecka.security.SecurityManager
import ai.mecka.hardware.HardwareManager
import ai.mecka.pal.PalProvider
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import timber.log.Timber

class MeckaMainService : Service() {

    private lateinit var agentRegistry: AgentRegistry
    private lateinit var stateManager: StateManager
    private lateinit var securityManager: SecurityManager
    private lateinit var hardwareManager: HardwareManager

    private var isServiceStarted = false

    override fun onCreate() {
        super.onCreate()
        Timber.d("MeckaMainService created")

        stateManager = StateManager.getInstance(this)
        securityManager = SecurityManager.getInstance(this)
        hardwareManager = HardwareManager.getInstance(this)
        agentRegistry = AgentRegistry.getInstance(this, stateManager, securityManager, hardwareManager)

        hardwareManager.initialize()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.d("MeckaMainService starting")

        if (!isServiceStarted) {
            startForegroundService()
            initializeAgents()
            isServiceStarted = true
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        Timber.d("MeckaMainService destroying")
        shutdownAgents()
        hardwareManager.shutdown()
        isServiceStarted = false
        super.onDestroy()
    }

    private fun startForegroundService() {
        startForeground(NOTIFICATION_ID, createNotification())
        stateManager.setState("main_service_status", "running")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Mecka Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mecka background service"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }

            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mecka")
                .setContentText("Agentic intelligence running")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(Notification.PRIORITY_LOW)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Mecka")
                .setContentText("Agentic intelligence running")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(Notification.PRIORITY_LOW)
                .build()
        }
    }

    private fun initializeAgents() {
        Timber.d("Initializing agents")

        // Agents are registered by MeckaApplication.onCreate; this only starts
        // them so the service and the process share one agent set.
        val app = application as? MeckaApplication
        if (app != null) {
            app.startAgents()
        } else {
            registerFallbackAgents()
            agentRegistry.initializeAllAgents()
            agentRegistry.startAllAgents()
        }

        Timber.d("All agents initialized and started")
    }

    private fun registerFallbackAgents() {
        if (agentRegistry.getAgentCount() > 0) return

        val pal = PalProvider.getInstance(this, hardwareManager, securityManager)
        pal.initialize()

        agentRegistry.registerAgent(
            ListenerAgent(
                context = this,
                stateManager = stateManager,
                securityManager = securityManager,
                hardwareManager = hardwareManager,
                audioApi = pal.audio,
                bluetoothApi = pal.bluetooth,
                agentRegistry = agentRegistry
            )
        )
        agentRegistry.registerAgent(
            ExecutorAgent(
                context = this,
                stateManager = stateManager,
                securityManager = securityManager,
                hardwareManager = hardwareManager,
                systemAccessor = pal.system,
                adbBridge = ai.mecka.devtools.MeckaADBBridge(),
                agentRegistry = agentRegistry
            )
        )
        agentRegistry.registerAgent(
            ContextAgent(
                stateManager = stateManager,
                securityManager = securityManager,
                hardwareManager = hardwareManager,
                systemAccessor = pal.system,
                agentRegistry = agentRegistry
            )
        )
    }

    private fun shutdownAgents() {
        Timber.d("Shutting down agents")
        (application as? MeckaApplication)?.stopAgents() ?: agentRegistry.shutdownAllAgents()
        Timber.d("All agents shut down")
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "mecka_service_channel"

        fun start(context: android.content.Context) {
            val intent = Intent(context, MeckaMainService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
