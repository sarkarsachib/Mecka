package ai.mecka.runtime

import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Priority-based arbitration between agent intents (spec §3).
 *
 * Resolves resource and priority conflicts deterministically:
 *  1. EMERGENCY intents always win.
 *  2. Otherwise the higher-priority [AgentCategory] wins.
 *  3. Within the same category, explicit `priority` then age (FIFO) decide.
 *  4. Losers are deferred when they asked for [ConflictStrategy.SCHEDULE] or
 *     [ConflictStrategy.NEGOTIATE], and rejected when they asked for
 *     [ConflictStrategy.IMMEDIATE] but lost.
 *
 * Every decision is written to the [AuditTrail] with its reasoning, so the
 * outcome can be explained later (spec §3.5).
 */
class ArbitrationManager(
    val auditTrail: AuditTrail = AuditTrail()
) {

    /** Resources currently held, mapped to the intent holding them. */
    private val heldResources = ConcurrentHashMap<String, Intent>()

    /**
     * Arbitrates a set of competing intents and returns the decision.
     *
     * Intents that can all run (no shared resources) are all granted.
     */
    fun arbitrate(intents: List<Intent>): ArbitrationDecision {
        if (intents.isEmpty()) {
            return ArbitrationDecision(
                granted = emptyList(),
                deferred = emptyList(),
                rejected = emptyList(),
                conflicts = emptyList(),
                reasoning = "No intents to arbitrate",
                confidence = 1f
            )
        }

        val ordered = intents.sortedWith(intentComparator)
        val granted = mutableListOf<Intent>()
        val deferred = mutableListOf<Intent>()
        val rejected = mutableListOf<Intent>()
        val conflicts = mutableListOf<Conflict>()
        val claimed = mutableMapOf<String, Intent>()

        for (intent in ordered) {
            // Resources held by intents granted in this round or in earlier rounds.
            val blockers = intent.resources.mapNotNull { claimed[it] ?: heldResources[it] }
                .distinctBy { it.id }

            if (blockers.isEmpty()) {
                granted.add(intent)
                intent.resources.forEach { claimed[it] = intent }
                continue
            }

            val conflict = Conflict(
                type = ConflictType.RESOURCE,
                participants = (listOf(intent) + blockers).map { it.agentId }.distinct(),
                severity = severityOf(intent, blockers),
                resolution = resolutionFor(intent, blockers),
                reason = buildConflictReason(intent, blockers),
                resources = intent.resources.filter { claimed.containsKey(it) || heldResources.containsKey(it) }
            )
            conflicts.add(conflict)
            auditTrail.log(
                type = AuditEventType.CONFLICT,
                participants = conflict.participants,
                reasoning = conflict.reason,
                confidence = 1f,
                impact = "resources=${conflict.resources}"
            )

            when (conflict.resolution) {
                ResolutionAction.IMMEDIATE_OVERRIDE -> {
                    // Preempt the lower-priority holders.
                    blockers.forEach { holder ->
                        granted.remove(holder)
                        deferred.add(holder)
                        holder.resources.forEach { resource ->
                            claimed.remove(resource)
                            heldResources.remove(resource, holder)
                        }
                        auditTrail.log(
                            type = AuditEventType.OVERRIDE,
                            participants = listOf(intent.agentId, holder.agentId),
                            reasoning = "${intent.agentId} (${intent.category}) preempted ${holder.agentId} (${holder.category})",
                            confidence = 0.9f,
                            impact = "resources=${holder.resources}"
                        )
                    }
                    granted.add(intent)
                    intent.resources.forEach { claimed[it] = intent }
                }

                ResolutionAction.USER_DECISION,
                ResolutionAction.NEGOTIATION,
                ResolutionAction.QUEUE_PRIORITY,
                ResolutionAction.COOPERATIVE_SHARING -> {
                    if (intent.conflictResolution == ConflictStrategy.IMMEDIATE) {
                        rejected.add(intent)
                    } else {
                        deferred.add(intent)
                    }
                }
            }
        }

        val decision = ArbitrationDecision(
            granted = granted,
            deferred = deferred,
            rejected = rejected,
            conflicts = conflicts,
            reasoning = buildReasoning(granted, deferred, rejected, conflicts),
            confidence = confidenceOf(conflicts)
        )

        auditTrail.recordDecision(decision)
        Timber.d("Arbitration: ${decision.reasoning}")
        return decision
    }

    /** Records that a granted intent has started using its resources. */
    fun acquire(intent: Intent): Boolean {
        val ownedByOther = intent.resources.firstOrNull { resource ->
            heldResources[resource]?.let { it.id != intent.id } == true
        }
        if (ownedByOther != null) {
            Timber.w("${intent.agentId} blocked on $ownedByOther held by ${heldResources[ownedByOther]?.agentId}")
            return false
        }
        intent.resources.forEach { heldResources[it] = intent }
        return true
    }

    /** Releases every resource held by [agentId]. */
    fun release(agentId: String) {
        heldResources.entries.removeIf { it.value.agentId == agentId }
    }

    fun heldResourceCount(): Int = heldResources.size

    /**
     * Severity grows with the priority distance between the requester and the
     * most important blocker: same-category contention is routine, a wide gap
     * means a decisive override or a long wait.
     */
    private fun severityOf(intent: Intent, blockers: List<Intent>): Severity {
        if (intent.isEmergency || blockers.any { it.isEmergency }) return Severity.CRITICAL
        val gap = abs(blockers.minOf { it.category.ordinal } - intent.category.ordinal)
        return when {
            gap == 0 -> Severity.LOW
            gap <= 2 -> Severity.MEDIUM
            else -> Severity.HIGH
        }
    }

    private fun resolutionFor(intent: Intent, blockers: List<Intent>): ResolutionAction {
        // An EMERGENCY holder is never preempted, whatever the requester's
        // category (rule 1 in the class docs).
        if (blockers.any { it.isEmergency }) return ResolutionAction.QUEUE_PRIORITY
        if (intent.isEmergency) return ResolutionAction.IMMEDIATE_OVERRIDE
        if (intent.conflictResolution == ConflictStrategy.USER_APPROVE) return ResolutionAction.USER_DECISION
        if (intent.conflictResolution == ConflictStrategy.NEGOTIATE) return ResolutionAction.NEGOTIATION

        val betterThanAll = blockers.all { intent.category.outranks(it.category) }
        if (betterThanAll) return ResolutionAction.IMMEDIATE_OVERRIDE
        return ResolutionAction.QUEUE_PRIORITY
    }

    private fun buildConflictReason(intent: Intent, blockers: List<Intent>): String {
        val names = blockers.joinToString { "${it.agentId}(${it.category})" }
        val resources = intent.resources.joinToString()
        return "${intent.agentId}(${intent.category}) requested [$resources] held by $names"
    }

    private fun buildReasoning(
        granted: List<Intent>,
        deferred: List<Intent>,
        rejected: List<Intent>,
        conflicts: List<Conflict>
    ): String = buildString {
        append("granted=${granted.size} deferred=${deferred.size} rejected=${rejected.size}")
        if (conflicts.isNotEmpty()) {
            append("; conflicts=")
            append(conflicts.joinToString { "${it.type}/${it.severity}" })
        }
    }

    private fun confidenceOf(conflicts: List<Conflict>): Float {
        if (conflicts.isEmpty()) return 1f
        val avg = conflicts.map { AuditTrail.severityWeight(it.severity) }.average().toFloat()
        return (1f - avg * 0.3f).coerceIn(0f, 1f)
    }

    companion object {
        /** Orders intents by importance; the first element wins conflicts. */
        val intentComparator: Comparator<Intent> = Comparator { a, b ->
            val emergency = b.isEmergency.compareTo(a.isEmergency)
            if (emergency != 0) return@Comparator emergency

            val category = a.category.ordinal.compareTo(b.category.ordinal)
            if (category != 0) return@Comparator category

            val priority = a.priority.compareTo(b.priority)
            if (priority != 0) return@Comparator priority

            a.createdAt.compareTo(b.createdAt)
        }
    }
}
