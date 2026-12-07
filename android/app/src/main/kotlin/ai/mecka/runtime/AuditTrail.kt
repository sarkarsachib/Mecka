package ai.mecka.runtime

import java.util.concurrent.atomic.AtomicLong

/** Types of audit events recorded by the arbitration system (spec §3.5). */
enum class AuditEventType { DECISION, OVERRIDE, CONFLICT, RESOLUTION }

enum class AuditOutcome { SUCCESS, FAILURE, PARTIAL, TIMEOUT }

/** One factor that contributed to a decision (spec §3.5). */
data class DecisionFactor(
    val name: String,
    val weight: Float,
    val description: String
)

/** An alternative that was considered but not chosen (spec §3.5). */
data class Alternative(
    val description: String,
    val reasonRejected: String
)

/** A single entry in the decision audit trail (spec §3.5). */
data class AuditEvent(
    val id: String,
    val timestamp: Long,
    val type: AuditEventType,
    val participants: List<String>,
    val reasoning: String,
    val factors: List<DecisionFactor> = emptyList(),
    val confidence: Float = 0f,
    val alternatives: List<Alternative> = emptyList(),
    val result: AuditOutcome = AuditOutcome.SUCCESS,
    val impact: String = "",
    val lessons: List<String> = emptyList()
)

/**
 * Bounded in-memory audit trail for arbitration decisions.
 *
 * Every decision, override, conflict and resolution is recorded so that the
 * reasoning behind an automated action can be reviewed after the fact. The
 * trail keeps the most recent [capacity] events and is safe for concurrent use.
 */
class AuditTrail(private val capacity: Int = DEFAULT_CAPACITY) {

    private val events = ArrayDeque<AuditEvent>()
    private val counter = AtomicLong(0)

    @Synchronized
    fun record(event: AuditEvent): AuditEvent {
        events.addLast(event)
        while (events.size > capacity) {
            events.removeFirst()
        }
        return event
    }

    /** Convenience overload that fills in an id and timestamp. */
    fun log(
        type: AuditEventType,
        participants: List<String>,
        reasoning: String,
        factors: List<DecisionFactor> = emptyList(),
        confidence: Float = 0f,
        alternatives: List<Alternative> = emptyList(),
        result: AuditOutcome = AuditOutcome.SUCCESS,
        impact: String = "",
        lessons: List<String> = emptyList()
    ): AuditEvent = record(
        AuditEvent(
            id = nextId(),
            timestamp = System.currentTimeMillis(),
            type = type,
            participants = participants,
            reasoning = reasoning,
            factors = factors,
            confidence = confidence,
            alternatives = alternatives,
            result = result,
            impact = impact,
            lessons = lessons
        )
    )

    /** Records a decision produced by the [ArbitrationManager]. */
    fun recordDecision(decision: ArbitrationDecision): AuditEvent {
        val participants = (decision.granted + decision.deferred + decision.rejected)
            .map { it.agentId }
            .distinct()
        val outcome = when {
            decision.rejected.isNotEmpty() -> AuditOutcome.PARTIAL
            decision.deferred.isNotEmpty() -> AuditOutcome.PARTIAL
            else -> AuditOutcome.SUCCESS
        }
        return log(
            type = AuditEventType.DECISION,
            participants = participants,
            reasoning = decision.reasoning,
            factors = decision.conflicts.map {
                DecisionFactor(
                    name = it.type.name.lowercase(),
                    weight = severityWeight(it.severity),
                    description = it.reason
                )
            },
            confidence = decision.confidence,
            result = outcome,
            impact = buildString {
                append("granted=${decision.granted.size}")
                append(" deferred=${decision.deferred.size}")
                append(" rejected=${decision.rejected.size}")
            },
            lessons = decision.conflicts.map { "${it.type}: ${it.reason}" }.distinct()
        )
    }

    @Synchronized
    fun getAll(): List<AuditEvent> = events.toList()

    @Synchronized
    fun getRecent(count: Int): List<AuditEvent> =
        events.toList().takeLast(count.coerceAtLeast(0))

    @Synchronized
    fun size(): Int = events.size

    @Synchronized
    fun clear() = events.clear()

    private fun nextId(): String = "audit_${System.currentTimeMillis()}_${counter.incrementAndGet()}"

    companion object {
        const val DEFAULT_CAPACITY = 500

        fun severityWeight(severity: Severity): Float = when (severity) {
            Severity.LOW -> 0.25f
            Severity.MEDIUM -> 0.5f
            Severity.HIGH -> 0.75f
            Severity.CRITICAL -> 1f
        }
    }
}
