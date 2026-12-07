package ai.mecka

import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.ArbitrationManager
import ai.mecka.runtime.AuditEventType
import ai.mecka.runtime.ConflictStrategy
import ai.mecka.runtime.ConflictType
import ai.mecka.runtime.Intent
import ai.mecka.runtime.IntentType
import ai.mecka.runtime.ResolutionAction
import ai.mecka.runtime.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArbitrationManagerTest {

    private fun intent(
        id: String,
        agentId: String = id,
        category: AgentCategory = AgentCategory.CONTEXT,
        type: IntentType = IntentType.AUTOMATED,
        resources: List<String> = emptyList(),
        priority: Int = category.ordinal,
        strategy: ConflictStrategy = ConflictStrategy.SCHEDULE,
        createdAt: Long = 0L
    ) = Intent(
        id = id,
        agentId = agentId,
        category = category,
        type = type,
        priority = priority,
        resources = resources,
        conflictResolution = strategy,
        createdAt = createdAt
    )

    @Test
    fun testEmptyInputIsGrantedTrivially() {
        val manager = ArbitrationManager()

        val decision = manager.arbitrate(emptyList())

        assertTrue(decision.granted.isEmpty())
        assertTrue(decision.deferred.isEmpty())
        assertTrue(decision.rejected.isEmpty())
        assertTrue(decision.conflicts.isEmpty())
        assertEquals(1f, decision.confidence, 0.0001f)
    }

    @Test
    fun testNonConflictingIntentsAreAllGranted() {
        val manager = ArbitrationManager()

        val decision = manager.arbitrate(
            listOf(
                intent("i1", resources = listOf("screen")),
                intent("i2", resources = listOf("mic")),
                intent("i3")
            )
        )

        assertEquals(3, decision.granted.size)
        assertTrue(decision.conflicts.isEmpty())
        assertEquals(1f, decision.confidence, 0.0001f)
    }

    @Test
    fun testHigherCategoryWinsSharedResource() {
        val manager = ArbitrationManager()
        val winner = intent(
            "high",
            agentId = "security_agent",
            category = AgentCategory.SECURITY,
            resources = listOf("camera")
        )
        val loser = intent(
            "low",
            agentId = "analytics_agent",
            category = AgentCategory.ANALYTICS,
            resources = listOf("camera")
        )

        val decision = manager.arbitrate(listOf(loser, winner))

        assertTrue(decision.isGranted("high"))
        assertTrue(decision.isDeferred("low"))
        assertTrue(decision.isRejected("low").not())
        assertEquals(1, decision.conflicts.size)
        assertEquals(ConflictType.RESOURCE, decision.conflicts[0].type)
        assertEquals(ResolutionAction.QUEUE_PRIORITY, decision.conflicts[0].resolution)
        // SECURITY (0) vs ANALYTICS (5): a wide priority gap is the most severe.
        assertEquals(Severity.HIGH, decision.conflicts[0].severity)
    }

    @Test
    fun testImmediateStrategyRejectsLoser() {
        val manager = ArbitrationManager()
        val winner = intent(
            "winner",
            category = AgentCategory.SECURITY,
            resources = listOf("screen"),
            strategy = ConflictStrategy.IMMEDIATE
        )
        val loser = intent(
            "loser",
            category = AgentCategory.ANALYTICS,
            resources = listOf("screen"),
            strategy = ConflictStrategy.IMMEDIATE
        )

        val decision = manager.arbitrate(listOf(winner, loser))

        assertTrue(decision.isGranted("winner"))
        assertTrue(decision.isRejected("loser"))
        assertTrue(decision.deferred.isEmpty())
    }

    @Test
    fun testEmergencyIntentPreemptsExistingHolder() {
        val manager = ArbitrationManager()
        val holder = intent(
            "holder",
            agentId = "executor_agent",
            category = AgentCategory.EXECUTOR,
            resources = listOf("microphone")
        )
        assertTrue(manager.acquire(holder))

        val emergency = intent(
            "emergency",
            agentId = "safety_agent",
            category = AgentCategory.UI,
            type = IntentType.EMERGENCY,
            resources = listOf("microphone")
        )

        val decision = manager.arbitrate(listOf(emergency))

        assertTrue(decision.isGranted("emergency"))
        assertTrue(decision.isDeferred("holder"))
        assertEquals(ResolutionAction.IMMEDIATE_OVERRIDE, decision.conflicts.single().resolution)
        assertEquals(Severity.CRITICAL, decision.conflicts.single().severity)
        // The preempted holder no longer holds the resource.
        assertEquals(0, manager.heldResourceCount())
        // The override is recorded separately from the conflict.
        val overrides = manager.auditTrail.getAll().filter { it.type == AuditEventType.OVERRIDE }
        assertEquals(1, overrides.size)
        assertEquals(listOf("safety_agent", "executor_agent"), overrides.single().participants)
    }

    @Test
    fun testEmergencyHolderIsNeverPreempted() {
        val manager = ArbitrationManager()
        val emergency = intent(
            "emergency",
            agentId = "safety_agent",
            category = AgentCategory.UI,
            type = IntentType.EMERGENCY,
            resources = listOf("microphone")
        )
        // EXECUTOR outranks UI, but must not override an EMERGENCY holder.
        val executor = intent(
            "executor",
            agentId = "executor_agent",
            category = AgentCategory.EXECUTOR,
            resources = listOf("microphone")
        )

        val decision = manager.arbitrate(listOf(executor, emergency))

        assertTrue(decision.isGranted("emergency"))
        assertTrue(decision.isDeferred("executor"))
        assertEquals(ResolutionAction.QUEUE_PRIORITY, decision.conflicts.single().resolution)
        assertEquals(Severity.CRITICAL, decision.conflicts.single().severity)
        assertTrue(manager.auditTrail.getAll().none { it.type == AuditEventType.OVERRIDE })
    }

    @Test
    fun testUserApproveStrategyRequiresUserDecision() {
        val manager = ArbitrationManager()
        val holder = intent(
            "holder",
            category = AgentCategory.SECURITY,
            resources = listOf("screen")
        )
        val asker = intent(
            "asker",
            category = AgentCategory.ANALYTICS,
            resources = listOf("screen"),
            strategy = ConflictStrategy.USER_APPROVE
        )

        val decision = manager.arbitrate(listOf(holder, asker))

        assertEquals(ResolutionAction.USER_DECISION, decision.conflicts.single().resolution)
        assertTrue(decision.isDeferred("asker"))
    }

    @Test
    fun testNegotiateStrategyUsesNegotiation() {
        val manager = ArbitrationManager()
        val holder = intent("holder", category = AgentCategory.SECURITY, resources = listOf("screen"))
        val asker = intent(
            "asker",
            category = AgentCategory.ANALYTICS,
            resources = listOf("screen"),
            strategy = ConflictStrategy.NEGOTIATE
        )

        val decision = manager.arbitrate(listOf(holder, asker))

        assertEquals(ResolutionAction.NEGOTIATION, decision.conflicts.single().resolution)
        assertTrue(decision.isDeferred("asker"))
    }

    @Test
    fun testResourcesHeldByEarlierRoundBlockLaterIntents() {
        val manager = ArbitrationManager()
        manager.acquire(intent("i1", agentId = "agent_a", resources = listOf("screen")))

        val decision = manager.arbitrate(
            listOf(intent("i2", agentId = "agent_b", resources = listOf("screen")))
        )

        assertTrue(decision.granted.isEmpty())
        assertTrue(decision.isDeferred("i2"))
        assertEquals(1, decision.conflicts.size)
    }

    @Test
    fun testComparatorOrdering() {
        val comparator = ArbitrationManager.intentComparator
        val emergency = intent("emergency", type = IntentType.EMERGENCY, category = AgentCategory.ANALYTICS)
        val security = intent("security", category = AgentCategory.SECURITY)
        val executorHigh = intent("executor_high", category = AgentCategory.EXECUTOR, priority = 0)
        val executorLow = intent("executor_low", category = AgentCategory.EXECUTOR, priority = 9)
        val older = intent("older", category = AgentCategory.CONTEXT, createdAt = 1L)
        val newer = intent("newer", category = AgentCategory.CONTEXT, createdAt = 2L)

        val ordered = listOf(newer, executorLow, security, emergency, older, executorHigh)
            .sortedWith(comparator)
            .map { it.id }

        assertEquals(
            listOf("emergency", "security", "executor_high", "executor_low", "older", "newer"),
            ordered
        )
    }

    @Test
    fun testAcquireFailsWhileAnotherAgentHoldsResource() {
        val manager = ArbitrationManager()
        val first = intent("i1", agentId = "agent_a", resources = listOf("screen"))

        assertTrue(manager.acquire(first))
        assertEquals(1, manager.heldResourceCount())

        val second = intent("i2", agentId = "agent_b", resources = listOf("screen"))
        assertFalse(manager.acquire(second))
        assertEquals(1, manager.heldResourceCount())

        // Re-acquiring the same intent is idempotent.
        assertTrue(manager.acquire(first))
        assertEquals(1, manager.heldResourceCount())
    }

    @Test
    fun testAcquireAllowsDisjointResources() {
        val manager = ArbitrationManager()

        assertTrue(manager.acquire(intent("i1", agentId = "agent_a", resources = listOf("screen"))))
        assertTrue(manager.acquire(intent("i2", agentId = "agent_b", resources = listOf("mic"))))

        assertEquals(2, manager.heldResourceCount())
    }

    @Test
    fun testReleaseFreesResources() {
        val manager = ArbitrationManager()
        manager.acquire(intent("i1", agentId = "agent_a", resources = listOf("screen", "mic")))
        assertEquals(2, manager.heldResourceCount())

        manager.release("agent_a")

        assertEquals(0, manager.heldResourceCount())
        assertTrue(manager.acquire(intent("i2", agentId = "agent_b", resources = listOf("screen"))))
    }

    @Test
    fun testReleaseIgnoresUnknownAgent() {
        val manager = ArbitrationManager()
        manager.acquire(intent("i1", agentId = "agent_a", resources = listOf("screen")))

        manager.release("nobody")

        assertEquals(1, manager.heldResourceCount())
    }

    @Test
    fun testArbitrationWritesAuditEvents() {
        val manager = ArbitrationManager()
        val decision = manager.arbitrate(
            listOf(
                intent("winner", category = AgentCategory.SECURITY, resources = listOf("screen")),
                intent("loser", category = AgentCategory.ANALYTICS, resources = listOf("screen"))
            )
        )

        val types = manager.auditTrail.getAll().map { it.type }
        assertTrue(types.contains(AuditEventType.CONFLICT))
        assertTrue(types.contains(AuditEventType.DECISION))
        assertEquals(1, decision.conflicts.size)

        val decisionEvent = manager.auditTrail.getAll().last { it.type == AuditEventType.DECISION }
        assertEquals(listOf("winner", "loser").sorted(), decisionEvent.participants.sorted())
    }

    @Test
    fun testConfidenceDropsWithSeverity() {
        val manager = ArbitrationManager()
        val lowSeverity = manager.arbitrate(
            listOf(
                intent("a", category = AgentCategory.CONTEXT, resources = listOf("screen")),
                intent("b", category = AgentCategory.CONTEXT, resources = listOf("screen"))
            )
        )
        val highSeverity = ArbitrationManager().arbitrate(
            listOf(
                intent("a", category = AgentCategory.SECURITY, resources = listOf("screen")),
                intent("b", category = AgentCategory.ANALYTICS, resources = listOf("screen"))
            )
        )

        assertEquals(Severity.LOW, lowSeverity.conflicts.single().severity)
        assertEquals(Severity.HIGH, highSeverity.conflicts.single().severity)
        assertTrue(lowSeverity.confidence > highSeverity.confidence)
    }
}
