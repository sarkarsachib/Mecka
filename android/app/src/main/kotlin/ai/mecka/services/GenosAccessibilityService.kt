package ai.mecka.services

import ai.mecka.agents.ExecutorAgent
import ai.mecka.pal.PalProvider
import ai.mecka.runtime.AgentMessage
import ai.mecka.runtime.AgentRegistry
import ai.mecka.runtime.MessagePriority
import ai.mecka.runtime.StateManager
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import timber.log.Timber

/**
 * Accessibility service that backs Mecka's automation and observation.
 *
 * Observation: window changes, content changes and clicks are published on the
 * message bus for the context agent. Automation: gestures, scrolling, app
 * launching and text entry are exposed as synchronous helpers.
 */
class GenosAccessibilityService : AccessibilityService() {

    private lateinit var agentRegistry: AgentRegistry
    private lateinit var stateManager: StateManager

    private var pal: PalProvider? = null

    @Volatile
    private var lastContentChangePackage: String? = null

    override fun onCreate() {
        super.onCreate()
        Timber.d("GenosAccessibilityService created")

        agentRegistry = AgentRegistry.getInstance(
            this,
            StateManager.getInstance(this),
            ai.mecka.security.SecurityManager.getInstance(this),
            ai.mecka.hardware.HardwareManager.getInstance(this)
        )
        stateManager = StateManager.getInstance(this)
    }

    override fun onServiceConnected() {
        Timber.d("GenosAccessibilityService connected")
        stateManager.setState("accessibility_service_status", "connected")

        // Route PAL device control and the executor agent through this service
        // so automation commands can run while it is connected.
        val palProvider = PalProvider.getInstance(
            this,
            ai.mecka.hardware.HardwareManager.getInstance(this),
            ai.mecka.security.SecurityManager.getInstance(this)
        )
        pal = palProvider
        palProvider.system.attachAccessibilityService(this)
        (agentRegistry.getAgent(ExecutorAgent.AGENT_ID) as? ExecutorAgent)
            ?.setAccessibilityService(this)

        // Ask for the events this service actually consumes.
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100
        }

        // Notify agents that accessibility service is ready
        agentRegistry.broadcastMessage(
            AgentMessage(
                messageId = "accessibility_ready_${System.currentTimeMillis()}",
                sourceAgentId = "system",
                targetAgentId = "*",
                intent = "ACCESSIBILITY_SERVICE_READY",
                priority = MessagePriority.HIGH
            )
        )
    }

    override fun onInterrupt() {
        Timber.w("GenosAccessibilityService interrupted")
        stateManager.setState("accessibility_service_status", "interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.d("GenosAccessibilityService unbound")
        releasePal()
        stateManager.setState("accessibility_service_status", "disconnected")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Timber.d("GenosAccessibilityService destroyed")
        releasePal()
        stateManager.setState("accessibility_service_status", "destroyed")
        super.onDestroy()
    }

    /** Detaches this service from PAL and the executor agent. */
    private fun releasePal() {
        pal?.system?.attachAccessibilityService(null)
        pal = null
        (agentRegistry.getAgent(ExecutorAgent.AGENT_ID) as? ExecutorAgent)
            ?.clearAccessibilityService()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> handleWindowStateChanged(event)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> handleWindowContentChanged(event)
            AccessibilityEvent.TYPE_VIEW_CLICKED -> handleViewClicked(event)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> handleViewScrolled(event)
        }
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: "unknown"
        val className = event.className?.toString() ?: "unknown"

        Timber.d("Window state changed: $packageName/$className")
        stateManager.setState("current_app_package", packageName)
        stateManager.setState("current_app_activity", className)

        agentRegistry.sendMessage(
            AgentMessage(
                messageId = "window_change_${System.currentTimeMillis()}",
                sourceAgentId = "accessibility_service",
                targetAgentId = "context_agent",
                intent = "WINDOW_CHANGED",
                priority = MessagePriority.NORMAL,
                payload = mapOf(
                    "package" to packageName,
                    "activity" to className
                )
            )
        )
    }

    /**
     * Content changes are noisy, so only the transition into a new package is
     * published; this keeps the bus free of per-frame updates while still
     * telling the context agent that the visible screen changed.
     */
    private fun handleWindowContentChanged(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        val nodeCount = rootInActiveWindow?.let { countNodes(it, 0) } ?: 0
        stateManager.setState("content_node_count", nodeCount)

        if (lastContentChangePackage == packageName) return
        lastContentChangePackage = packageName

        val text = event.text?.joinToString(" ")?.take(200).orEmpty()
        Timber.d("Content changed in $packageName (nodes=$nodeCount)")

        agentRegistry.sendMessage(
            AgentMessage(
                messageId = "content_change_${System.currentTimeMillis()}",
                sourceAgentId = "accessibility_service",
                targetAgentId = "context_agent",
                intent = "CONTENT_CHANGED",
                priority = MessagePriority.LOW,
                payload = mapOf(
                    "package" to packageName,
                    "text" to text,
                    "node_count" to nodeCount
                )
            )
        )
    }

    private fun handleViewClicked(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: "unknown"
        val source = event.source
        val viewId = source?.viewIdResourceName
        val label = source?.text?.toString()?.take(100)
            ?: source?.contentDescription?.toString()?.take(100)
            ?: ""

        Timber.d("View clicked in $packageName: id=$viewId label=$label")
        stateManager.setState("last_click_package", packageName)
        stateManager.setState("last_click_view_id", viewId ?: "")

        agentRegistry.sendMessage(
            AgentMessage(
                messageId = "view_clicked_${System.currentTimeMillis()}",
                sourceAgentId = "accessibility_service",
                targetAgentId = "context_agent",
                intent = "VIEW_CLICKED",
                priority = MessagePriority.LOW,
                payload = mapOf(
                    "package" to packageName,
                    "view_id" to (viewId ?: ""),
                    "label" to label
                )
            )
        )
    }

    private fun handleViewScrolled(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        stateManager.setState("last_scroll_package", packageName)
        stateManager.setState("last_scroll_time", System.currentTimeMillis())
    }

    // ------------------------------------------------------------- gestures

    fun performTap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchStroke(path, TAP_DURATION_MS)
    }

    fun performLongPress(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchStroke(path, LONG_PRESS_DURATION_MS)
    }

    fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int, duration: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatchStroke(path, duration.coerceIn(MIN_STROKE_MS, MAX_STROKE_MS))
    }

    /**
     * Two-finger pinch. [pinchIn] moves both pointers towards the centre,
     * otherwise away from it.
     */
    fun performPinch(centerX: Int, centerY: Int, pinchIn: Boolean, spread: Int = 250): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val offset = if (pinchIn) spread else -spread
        val left = Path().apply {
            moveTo((centerX - spread).toFloat(), centerY.toFloat())
            lineTo((centerX - offset).toFloat(), centerY.toFloat())
        }
        val right = Path().apply {
            moveTo((centerX + spread).toFloat(), centerY.toFloat())
            lineTo((centerX + offset).toFloat(), centerY.toFloat())
        }
        return try {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(left, 0, PINCH_DURATION_MS))
                .addStroke(GestureDescription.StrokeDescription(right, 0, PINCH_DURATION_MS))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Timber.e(e, "Pinch gesture failed")
            false
        }
    }

    private fun dispatchStroke(path: Path, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            Timber.w("Gesture dispatch requires API 24+")
            return false
        }
        return try {
            val gesture = GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path,
                        0,
                        durationMs.coerceIn(MIN_STROKE_MS, MAX_STROKE_MS)
                    )
                )
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Timber.e(e, "Gesture dispatch failed")
            false
        }
    }

    // ------------------------------------------------------------ automation

    /** Scrolls the focused scrollable container in [direction]. */
    fun performScroll(direction: String, amount: Int): Boolean {
        val node = rootInActiveWindow ?: run {
            Timber.w("performScroll: no active window")
            return false
        }
        val scrollable = findScrollableNode(node) ?: run {
            Timber.w("performScroll: no scrollable node")
            return false
        }
        val forward = direction.lowercase() in setOf("down", "forward", "scroll_down", "up_scroll")
        return try {
            scrollable.performAction(
                if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            )
        } catch (e: Exception) {
            Timber.e(e, "performScroll failed")
            false
        }
    }

    fun launchApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: run {
            Timber.w("launchApp: no launch intent for $packageName")
            return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (e: Exception) {
            Timber.e(e, "launchApp failed for $packageName")
            false
        }
    }

    /**
     * Types [text] into the focused editable field.
     *
     * Sets the field's text directly (works for most inputs) and falls back to
     * ACTION_PASTE when the node rejects ACTION_SET_TEXT.
     */
    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: run {
            Timber.w("typeText: no active window")
            return false
        }
        val editable = findEditableNode(root)
        if (editable == null) {
            Timber.w("typeText: no editable node focused")
            return false
        }

        if (editable.isFocused) {
            // Fast path: focus is already correct.
        } else {
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val set = try {
            editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        } catch (e: Exception) {
            Timber.e(e, "ACTION_SET_TEXT failed")
            false
        }
        if (set) return true

        return try {
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editable.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            Timber.e(e, "ACTION_PASTE fallback failed")
            false
        }
    }

    /** Clicks the first node whose text or description matches [label]. */
    fun clickByText(label: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findByText(root, label) ?: run {
            Timber.w("clickByText: no node matching '$label'")
            return false
        }
        val clickable = findClickableAncestor(node) ?: node
        return try {
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Timber.e(e, "clickByText failed")
            false
        }
    }

    /** Presses the global back button. */
    fun performGlobalBack(): Boolean =
        performGlobalAction(GLOBAL_ACTION_BACK)

    fun performGlobalHome(): Boolean =
        performGlobalAction(GLOBAL_ACTION_HOME)

    fun performGlobalRecents(): Boolean =
        performGlobalAction(GLOBAL_ACTION_RECENTS)

    /**
     * Blocks the calling (background) thread for [duration] milliseconds.
     *
     * Returns false for negative durations; the wait is capped so a stray call
     * cannot stall an agent thread indefinitely.
     */
    fun wait(duration: Long): Boolean {
        if (duration < 0) return false
        return try {
            Thread.sleep(duration.coerceAtMost(MAX_WAIT_MS))
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // --------------------------------------------------------------- helpers

    private fun findScrollableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findScrollableNode(child)?.let { return it }
        }
        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditableNode(child)?.let { return it }
        }
        return null
    }

    private fun findByText(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        if (text.equals(label, ignoreCase = true) || description.equals(label, ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findByText(child, label)?.let { return it }
        }
        return null
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return null
    }

    private fun countNodes(node: AccessibilityNodeInfo, depth: Int): Int {
        if (depth > MAX_TREE_DEPTH) return 0
        var count = 1
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            count += countNodes(child, depth + 1)
        }
        return count
    }

    companion object {
        const val SERVICE_ID = "ai.mecka.services.GenosAccessibilityService"

        private const val TAP_DURATION_MS = 50L
        private const val LONG_PRESS_DURATION_MS = 700L
        private const val PINCH_DURATION_MS = 300L
        private const val MIN_STROKE_MS = 1L
        private const val MAX_STROKE_MS = 5_000L
        private const val MAX_WAIT_MS = 10_000L
        private const val MAX_TREE_DEPTH = 40
    }
}
