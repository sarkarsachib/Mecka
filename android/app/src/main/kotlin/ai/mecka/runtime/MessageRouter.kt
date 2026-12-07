package ai.mecka.runtime

import ai.mecka.agents.AgentBase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * In-process IPC message bus for the Mecka agent runtime (spec §2).
 *
 * Responsibilities:
 *  - deliver messages to a single agent or broadcast to all of them;
 *  - order messages by [MessagePriority];
 *  - support request/response exchanges via [request];
 *  - drop expired messages instead of delivering them.
 */
class MessageRouter {

    /** Outstanding requests keyed by the request's correlation id. */
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<AgentMessage>>()

    private val deliveredCount = AtomicLong(0)
    private val droppedCount = AtomicLong(0)

    suspend fun routeMessage(message: AgentMessage, agents: Map<String, AgentBase>) {
        withContext(Dispatchers.Default) {
            if (message.targetAgentId == "" || message.targetAgentId == "*") {
                broadcastMessage(message, agents)
                return@withContext
            }

            if (message.isExpired()) {
                droppedCount.incrementAndGet()
                Timber.w("Dropping expired message ${message.messageId}")
                return@withContext
            }

            // A response resolves the waiting request rather than being routed.
            message.replyTo?.let { requestId ->
                val waiter = pendingRequests.remove(message.correlationId ?: requestId)
                if (waiter != null) {
                    waiter.complete(message)
                    return@withContext
                }
            }

            val targetAgent = agents[message.targetAgentId]
            if (targetAgent == null) {
                Timber.w("No agent found for target: ${message.targetAgentId}")
                // Fail fast for callers awaiting a response from a missing agent.
                message.correlationId?.let { pendingRequests.remove(it)?.complete(message) }
                return@withContext
            }

            deliver(targetAgent, message)
        }
    }

    suspend fun broadcastMessage(message: AgentMessage, agents: Map<String, AgentBase>) {
        withContext(Dispatchers.Default) {
            if (message.isExpired()) {
                droppedCount.incrementAndGet()
                Timber.w("Dropping expired broadcast ${message.messageId}")
                return@withContext
            }
            agents.values
                .filter { it.agentId != message.sourceAgentId }
                .forEach { agent -> deliver(agent, message) }
        }
    }

    /**
     * Sends [message] and suspends until the target agent replies, the timeout
     * elapses, or the target is unknown.
     *
     * @return the response message, or null on timeout.
     */
    suspend fun request(
        message: AgentMessage,
        agents: Map<String, AgentBase>,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): AgentMessage? {
        val correlationId = message.correlationId ?: message.messageId
        val waiter = CompletableDeferred<AgentMessage>()
        pendingRequests[correlationId] = waiter
        try {
            routeMessage(message.copy(correlationId = correlationId), agents)
            return withTimeoutOrNull(timeoutMs) { waiter.await() }
        } finally {
            pendingRequests.remove(correlationId)
        }
    }

    /**
     * Orders messages for delivery: CRITICAL → HIGH → NORMAL → LOW, FIFO
     * within the same priority.
     */
    fun prioritizeMessages(messages: List<AgentMessage>): List<AgentMessage> {
        val queue = PriorityBlockingQueue(
            messages.size.coerceAtLeast(1),
            messageComparator
        )
        queue.addAll(messages)
        val ordered = ArrayList<AgentMessage>(messages.size)
        while (queue.isNotEmpty()) {
            queue.poll()?.let { ordered.add(it) }
        }
        return ordered
    }

    fun deliveredCount(): Long = deliveredCount.get()

    fun droppedCount(): Long = droppedCount.get()

    private fun deliver(agent: AgentBase, message: AgentMessage) {
        try {
            agent.onMessage(message)
            deliveredCount.incrementAndGet()
        } catch (e: Exception) {
            Timber.e(e, "Agent ${agent.agentId} failed to handle ${message.intent}")
            agent.onError(e)
        }
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS = 5_000L

        /** Priority first, then arrival order. */
        private val messageComparator = Comparator<AgentMessage> { a, b ->
            val byPriority = a.priority.ordinal.compareTo(b.priority.ordinal)
            if (byPriority != 0) byPriority else a.timestamp.compareTo(b.timestamp)
        }
    }
}
