package ai.mecka.runtime

import java.util.UUID

data class AgentMessage(
    val messageId: String,
    val sourceAgentId: String,
    val targetAgentId: String,
    val intent: String,
    val priority: MessagePriority,
    val payload: Map<String, Any> = emptyMap(),
    val timestamp: Long = System.currentTimeMillis(),
    /** Correlates a response with the request that produced it. */
    val correlationId: String? = null,
    /** Set on responses: the messageId of the request being answered. */
    val replyTo: String? = null,
    /** Absolute time after which the message must be discarded (0 == never). */
    val expiresAt: Long = 0L
) {
    /** True when this message answers an earlier request. */
    val isResponse: Boolean get() = replyTo != null

    fun isExpired(now: Long = System.currentTimeMillis()): Boolean =
        expiresAt in 1..now

    /** Builds a response message addressed back to this message's sender. */
    fun reply(
        intent: String = "${this.intent}_RESULT",
        priority: MessagePriority = this.priority,
        payload: Map<String, Any> = emptyMap()
    ): AgentMessage = AgentMessage(
        messageId = newMessageId(),
        sourceAgentId = targetAgentId,
        targetAgentId = sourceAgentId,
        intent = intent,
        priority = priority,
        payload = payload,
        correlationId = correlationId ?: messageId,
        replyTo = messageId
    )

    companion object {
        fun newMessageId(): String = "msg_${UUID.randomUUID()}"
    }
}

enum class MessagePriority {
    CRITICAL,
    HIGH,
    NORMAL,
    LOW
}

enum class AgentState {
    INITIALIZING,
    IDLE,
    RUNNING,
    PAUSED,
    SHUTDOWN
}
