package ai.mecka.ui

import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ai.mecka.MeckaApplication
import ai.mecka.R
import ai.mecka.runtime.AuditEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live diagnostics overlay (spec §9.4 Phase 3): agent lifecycle states, the
 * StateManager dump and the arbitration audit trail.
 */
class DebugOverlayActivity : AppCompatActivity() {

    private lateinit var agentsAdapter: TextListAdapter
    private lateinit var stateAdapter: TextListAdapter
    private lateinit var logsAdapter: TextListAdapter

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debug_overlay)

        agentsAdapter = TextListAdapter()
        stateAdapter = TextListAdapter()
        logsAdapter = TextListAdapter()

        findViewById<RecyclerView>(R.id.agentsRecyclerView).apply {
            layoutManager = LinearLayoutManager(this@DebugOverlayActivity)
            adapter = agentsAdapter
        }
        findViewById<RecyclerView>(R.id.stateRecyclerView).apply {
            layoutManager = LinearLayoutManager(this@DebugOverlayActivity)
            adapter = stateAdapter
        }
        findViewById<RecyclerView>(R.id.logsRecyclerView).apply {
            layoutManager = LinearLayoutManager(this@DebugOverlayActivity)
            adapter = logsAdapter
        }

        setupDebugUI()
    }

    override fun onResume() {
        super.onResume()
        setupDebugUI()
    }

    private fun setupDebugUI() {
        val app = application as? MeckaApplication ?: return
        val registry = app.agentRegistry
        val showAgents = intent?.getBooleanExtra(EXTRA_SHOW_AGENTS, true) ?: true
        val showState = intent?.getBooleanExtra(EXTRA_SHOW_STATE, true) ?: true
        val showLogs = intent?.getBooleanExtra(EXTRA_SHOW_LOGS, true) ?: true

        agentsAdapter.submit(
            if (showAgents) {
                registry.getAgents().map { agent ->
                    val state = agent.getCurrentState().name
                    "${agent.agentId}  [${agent.category}]  $state  msgs=${agent.processedMessageCount}"
                }
            } else {
                emptyList()
            }
        )

        stateAdapter.submit(
            if (showState) {
                val stats = registry.getMessageStats()
                buildList {
                    add("router: delivered=${stats["delivered"]} dropped=${stats["dropped"]}")
                    add("arbitration: held=${registry.arbitration.heldResourceCount()}")
                    add("audit events: ${registry.auditTrail.size()}")
                    app.stateManager.snapshot().toSortedMap().forEach { (key, value) ->
                        add("$key = $value")
                    }
                }
            } else {
                emptyList()
            }
        )

        logsAdapter.submit(
            if (showLogs) {
                registry.auditTrail.getRecent(MAX_LOG_ENTRIES).asReversed().map { it.render() }
            } else {
                emptyList()
            }
        )
    }

    private fun AuditEvent.render(): String {
        val participants = participants.joinToString(",").ifEmpty { "-" }
        val confidence = (confidence * 100).toInt()
        return "${timeFormat.format(Date(timestamp))} $type/$result [$participants] $confidence% — $reasoning"
    }

    /** Minimal monospace list adapter; the overlay is diagnostic only. */
    private class TextListAdapter : RecyclerView.Adapter<TextListAdapter.Holder>() {

        private val items = mutableListOf<String>()

        fun submit(newItems: List<String>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val text = TextView(parent.context).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(8, 4, 8, 4)
            }
            return Holder(text)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.text.text = items[position]
        }

        override fun getItemCount(): Int = items.size

        class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
    }

    companion object {
        const val EXTRA_SHOW_LOGS = "show_logs"
        const val EXTRA_SHOW_AGENTS = "show_agents"
        const val EXTRA_SHOW_STATE = "show_state"
        private const val MAX_LOG_ENTRIES = 100
    }
}
