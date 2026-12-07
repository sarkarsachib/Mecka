package ai.mecka.runtime

/**
 * Agent priority categories from the architecture specification §3.1.
 *
 * Enum ordinals are the priority order: SECURITY (0) is the highest priority,
 * ANALYTICS (5) the lowest. `AgentBase.category` carries this value so the
 * [ArbitrationManager] can resolve conflicts between agents.
 */
enum class AgentCategory {
    SECURITY,
    EXECUTOR,
    LISTENER,
    CONTEXT,
    UI,
    ANALYTICS;

    /** True when this category outranks [other]. */
    fun outranks(other: AgentCategory): Boolean = ordinal < other.ordinal
}

/** How a conflict between two intents is settled (spec §3.1). */
enum class ResolutionAction {
    IMMEDIATE_OVERRIDE,
    COOPERATIVE_SHARING,
    QUEUE_PRIORITY,
    NEGOTIATION,
    USER_DECISION
}

/** Classification of the intent that requested a resource (spec §3.3). */
enum class IntentType {
    SYSTEM,
    USER,
    AUTOMATED,
    EMERGENCY
}

/** Strategy the requesting agent asks for when a conflict occurs (spec §3.3). */
enum class ConflictStrategy {
    IMMEDIATE,
    SCHEDULE,
    NEGOTIATE,
    USER_APPROVE
}

/** A declared intention to use a set of resources (spec §3.3). */
data class Intent(
    val id: String,
    val agentId: String,
    val category: AgentCategory,
    val type: IntentType,
    /** Numeric priority; lower value means more important. */
    val priority: Int = category.ordinal,
    val resources: List<String> = emptyList(),
    /** Estimated duration in milliseconds. */
    val duration: Long = 0L,
    val conflictResolution: ConflictStrategy = ConflictStrategy.SCHEDULE,
    val userConfirmation: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
) {
    val isEmergency: Boolean get() = type == IntentType.EMERGENCY
    val isCritical: Boolean get() = type == IntentType.SYSTEM || type == IntentType.EMERGENCY
}

/** A detected conflict between intents (spec §3.4). */
data class Conflict(
    val type: ConflictType,
    val participants: List<String>,
    val severity: Severity,
    val resolution: ResolutionAction,
    val reason: String,
    val resources: List<String> = emptyList()
)

enum class ConflictType { RESOURCE, PRIORITY, TEMPORAL, SEMANTIC }

enum class Severity { LOW, MEDIUM, HIGH, CRITICAL }

/** Outcome of an arbitration round. */
data class ArbitrationDecision(
    val granted: List<Intent>,
    val deferred: List<Intent>,
    val rejected: List<Intent>,
    val conflicts: List<Conflict>,
    val reasoning: String,
    val confidence: Float
) {
    fun isGranted(intentId: String): Boolean = granted.any { it.id == intentId }
    fun isDeferred(intentId: String): Boolean = deferred.any { it.id == intentId }
    fun isRejected(intentId: String): Boolean = rejected.any { it.id == intentId }
}
