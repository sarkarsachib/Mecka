package ai.mecka

import ai.mecka.runtime.AuditEvent
import ai.mecka.runtime.AuditEventType
import ai.mecka.runtime.AuditOutcome
import ai.mecka.runtime.AuditTrail
import ai.mecka.runtime.ArbitrationDecision
import ai.mecka.runtime.Conflict
import ai.mecka.runtime.ConflictType
import ai.mecka.runtime.DecisionFactor
import ai.mecka.runtime.Intent
import ai.mecka.runtime.IntentType
import ai.mecka.runtime.AgentCategory
import ai.mecka.runtime.ResolutionAction
import ai.mecka.runtime.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditTrailTest {

    private fun intent(id: String, agentId: String) = Intent(
        id = id,
        agentId = agentId,
        category = AgentCategory.CONTEXT,
        type = IntentType.AUTOMATED
    )

    @Test
    fun testLogFillsIdAndTimestamp() {
        val trail = AuditTrail()
        val before = System.currentTimeMillis()

        val event = trail.log(
            type = AuditEventType.DECISION,
            participants = listOf("agent_a"),
            reasoning = "test"
        )

        assertTrue(event.id.startsWith("audit_"))
        assertTrue(event.timestamp >= before)
        assertEquals(AuditEventType.DECISION, event.type)
        assertEquals(listOf("agent_a"), event.participants)
        assertEquals("test", event.reasoning)
    }

    @Test
    fun testLogGeneratesUniqueIds() {
        val trail = AuditTrail()

        val first = trail.log(AuditEventType.DECISION, emptyList(), "one")
        val second = trail.log(AuditEventType.DECISION, emptyList(), "two")

        assertNotEquals(first.id, second.id)
    }

    @Test
    fun testRecordReturnsEvent() {
        val trail = AuditTrail()
        val event = AuditEvent(
            id = "audit_fixed",
            timestamp = 1L,
            type = AuditEventType.CONFLICT,
            participants = listOf("agent_a"),
            reasoning = "conflict"
        )

        val returned = trail.record(event)

        assertEquals(event, returned)
        assertEquals(1, trail.size())
    }

    @Test
    fun testCapacityEvictsOldestEvents() {
        val trail = AuditTrail(capacity = 2)

        trail.log(AuditEventType.DECISION, emptyList(), "first")
        trail.log(AuditEventType.DECISION, emptyList(), "second")
        trail.log(AuditEventType.DECISION, emptyList(), "third")

        assertEquals(2, trail.size())
        assertEquals(
            listOf("second", "third"),
            trail.getAll().map { it.reasoning }
        )
    }

    @Test
    fun testGetRecentReturnsNewestLast() {
        val trail = AuditTrail()
        trail.log(AuditEventType.DECISION, emptyList(), "a")
        trail.log(AuditEventType.DECISION, emptyList(), "b")
        trail.log(AuditEventType.DECISION, emptyList(), "c")

        assertEquals(listOf("c"), trail.getRecent(1).map { it.reasoning })
        assertEquals(listOf("b", "c"), trail.getRecent(2).map { it.reasoning })
        assertEquals(3, trail.getRecent(10).size)
        assertEquals(0, trail.getRecent(0).size)
        assertEquals(0, trail.getRecent(-5).size)
    }

    @Test
    fun testClearRemovesAllEvents() {
        val trail = AuditTrail()
        trail.log(AuditEventType.DECISION, emptyList(), "a")
        trail.log(AuditEventType.OVERRIDE, emptyList(), "b")

        trail.clear()

        assertEquals(0, trail.size())
        assertTrue(trail.getAll().isEmpty())
    }

    @Test
    fun testRecordDecisionWithNoConflictsSucceeds() {
        val trail = AuditTrail()
        val decision = ArbitrationDecision(
            granted = listOf(intent("i1", "agent_a")),
            deferred = emptyList(),
            rejected = emptyList(),
            conflicts = emptyList(),
            reasoning = "all granted",
            confidence = 1f
        )

        val event = trail.recordDecision(decision)

        assertEquals(AuditEventType.DECISION, event.type)
        assertEquals(AuditOutcome.SUCCESS, event.result)
        assertEquals(listOf("agent_a"), event.participants)
        assertEquals("all granted", event.reasoning)
        assertEquals(1f, event.confidence, 0.0001f)
        assertEquals("granted=1 deferred=0 rejected=0", event.impact)
        assertTrue(event.factors.isEmpty())
        assertTrue(event.lessons.isEmpty())
    }

    @Test
    fun testRecordDecisionWithDeferredIsPartial() {
        val trail = AuditTrail()
        val decision = ArbitrationDecision(
            granted = listOf(intent("i1", "agent_a")),
            deferred = listOf(intent("i2", "agent_b")),
            rejected = emptyList(),
            conflicts = listOf(
                Conflict(
                    type = ConflictType.RESOURCE,
                    participants = listOf("agent_a", "agent_b"),
                    severity = Severity.HIGH,
                    resolution = ResolutionAction.QUEUE_PRIORITY,
                    reason = "screen already held",
                    resources = listOf("screen")
                )
            ),
            reasoning = "one deferred",
            confidence = 0.8f
        )

        val event = trail.recordDecision(decision)

        assertEquals(AuditOutcome.PARTIAL, event.result)
        assertEquals(listOf("agent_a", "agent_b"), event.participants)
        assertEquals("granted=1 deferred=1 rejected=0", event.impact)
        assertEquals(1, event.factors.size)
        assertEquals("resource", event.factors[0].name)
        assertEquals(0.75f, event.factors[0].weight, 0.0001f)
        assertEquals("screen already held", event.factors[0].description)
        assertEquals(listOf("RESOURCE: screen already held"), event.lessons)
    }

    @Test
    fun testRecordDecisionWithRejectedIsPartial() {
        val trail = AuditTrail()
        val decision = ArbitrationDecision(
            granted = emptyList(),
            deferred = emptyList(),
            rejected = listOf(intent("i1", "agent_a")),
            conflicts = emptyList(),
            reasoning = "rejected",
            confidence = 0.5f
        )

        assertEquals(AuditOutcome.PARTIAL, trail.recordDecision(decision).result)
    }

    @Test
    fun testSeverityWeights() {
        assertEquals(0.25f, AuditTrail.severityWeight(Severity.LOW), 0.0001f)
        assertEquals(0.5f, AuditTrail.severityWeight(Severity.MEDIUM), 0.0001f)
        assertEquals(0.75f, AuditTrail.severityWeight(Severity.HIGH), 0.0001f)
        assertEquals(1f, AuditTrail.severityWeight(Severity.CRITICAL), 0.0001f)
    }

    @Test
    fun testDefaultCapacityIsBounded() {
        val trail = AuditTrail()
        repeat(AuditTrail.DEFAULT_CAPACITY + 25) { index ->
            trail.log(AuditEventType.DECISION, emptyList(), "event_$index")
        }

        assertEquals(AuditTrail.DEFAULT_CAPACITY, trail.size())
        assertEquals("event_25", trail.getAll().first().reasoning)
    }

    @Test
    fun testLogCarriesFactorsAndAlternatives() {
        val trail = AuditTrail()
        val factor = DecisionFactor("priority", 0.9f, "higher category")

        val event = trail.log(
            type = AuditEventType.DECISION,
            participants = listOf("agent_a"),
            reasoning = "chosen",
            factors = listOf(factor),
            confidence = 0.9f,
            impact = "screen",
            lessons = listOf("prefer earlier intents")
        )

        assertEquals(listOf(factor), event.factors)
        assertEquals("screen", event.impact)
        assertEquals(listOf("prefer earlier intents"), event.lessons)
    }
}
