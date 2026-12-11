package app.muse.devicebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessibility service: the gesture / UI-automation engine.
 *
 * All public methods are synchronous (they block the calling thread with a
 * latch) so the HTTP server can call them from its worker threads.
 * The service instance is reachable via [instance]; null when the service
 * is not enabled.
 */
class TestBridgeService : AccessibilityService() {

    companion object {
        private const val TAG = "TestBridgeService"

        @Volatile
        var instance: TestBridgeService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "service connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        Log.i(TAG, "service unbound")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We only act on demand (HTTP / script calls); no passive listening.
    }

    override fun onInterrupt() {
        Log.i(TAG, "service interrupted")
    }

    // ------------------------------------------------------------------
    // Gestures
    // ------------------------------------------------------------------

    data class GestureResult(val ok: Boolean, val note: String)

    private fun dispatchGestureSync(path: Path, durationMs: Long, timeoutMs: Long = 5000): GestureResult {
        val latch = CountDownLatch(1)
        val result = AtomicReference<GestureResult>(GestureResult(false, "timeout"))
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                result.set(GestureResult(true, "completed"))
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                result.set(GestureResult(false, "cancelled"))
                latch.countDown()
            }
        }, null)
        if (!dispatched) return GestureResult(false, "dispatchGesture rejected")
        val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return if (done) result.get() else GestureResult(false, "timeout after ${timeoutMs}ms")
    }

    fun tap(x: Float, y: Float): GestureResult {
        val path = Path().apply { moveTo(x, y) }
        return dispatchGestureSync(path, 60)
    }

    fun longPress(x: Float, y: Float): GestureResult {
        val path = Path().apply { moveTo(x, y) }
        return dispatchGestureSync(path, 900)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): GestureResult {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatchGestureSync(path, durationMs.coerceIn(50, 5000))
    }

    fun scrollForward(): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findScrollable(root) ?: return false
        return scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    fun scrollBackward(): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findScrollable(root) ?: return false
        return scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findScrollable(child)
            if (found != null) return found
        }
        return null
    }

    fun keyBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun keyHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun keyRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun inputText(text: String): Boolean {
        val focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: rootInActiveWindow
        val target = focus ?: return false
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        // Fall back to the first editable node in the tree.
        val editable = findEditable(target)
        if (editable != null) {
            return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        return false
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditable(child)
            if (found != null) return found
        }
        return null
    }

    // ------------------------------------------------------------------
    // UI hierarchy dump
    // ------------------------------------------------------------------

    data class DumpOptions(val maxDepth: Int = 12, val maxNodes: Int = 2000)

    fun dumpUi(options: DumpOptions = DumpOptions()): JSONObject {
        val root = rootInActiveWindow
        val out = JSONObject()
        out.put("package", root?.packageName?.toString() ?: JSONObject.NULL)
        out.put("timestamp", System.currentTimeMillis())
        if (root == null) {
            out.put("nodes", JSONArray())
            out.put("error", "no active window")
            return out
        }
        val nodes = JSONArray()
        val counter = intArrayOf(0)
        walkNode(root, 0, options, counter, nodes)
        out.put("nodes", nodes)
        out.put("nodeCount", counter[0])
        return out
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        options: DumpOptions,
        counter: IntArray,
        out: JSONArray,
    ) {
        if (depth > options.maxDepth || counter[0] >= options.maxNodes) return
        counter[0]++
        val obj = JSONObject()
        obj.put("class", node.className?.toString() ?: JSONObject.NULL)
        obj.put("text", node.text?.toString() ?: JSONObject.NULL)
        obj.put("contentDescription", node.contentDescription?.toString() ?: JSONObject.NULL)
        obj.put("resourceId", node.viewIdResourceName ?: JSONObject.NULL)
        obj.put("package", node.packageName?.toString() ?: JSONObject.NULL)
        obj.put("clickable", node.isClickable)
        obj.put("enabled", node.isEnabled)
        obj.put("checkable", node.isCheckable)
        obj.put("checked", node.isChecked)
        obj.put("scrollable", node.isScrollable)
        obj.put("editable", node.isEditable)
        obj.put("focused", node.isFocused)
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val b = JSONObject()
        b.put("left", bounds.left)
        b.put("top", bounds.top)
        b.put("right", bounds.right)
        b.put("bottom", bounds.bottom)
        b.put("centerX", bounds.centerX())
        b.put("centerY", bounds.centerY())
        obj.put("bounds", b)
        val children = JSONArray()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walkNode(child, depth + 1, options, counter, children)
        }
        obj.put("children", children)
        out.put(obj)
    }

    /** Flattened text of the whole UI (for assertText). */
    fun allText(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        collectText(root, sb, 0)
        return sb.toString()
    }

    private fun collectText(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 15) return
        node.text?.let { if (it.isNotEmpty()) sb.append(it).append('\n') }
        node.contentDescription?.let { if (it.isNotEmpty()) sb.append(it).append('\n') }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectText(it, sb, depth + 1) }
        }
    }

    // ------------------------------------------------------------------
    // Find + tap
    // ------------------------------------------------------------------

    data class FindResult(val found: Boolean, val tapped: Boolean, val note: String)

    fun findAndTap(
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): FindResult {
        val root = rootInActiveWindow ?: return FindResult(false, false, "no active window")
        val node = findNode(root, text, contentDescription, resourceId, 0)
            ?: return FindResult(false, false, "not found")
        // Tap the node itself if clickable, else its nearest clickable ancestor.
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) {
            target = target.parent
        }
        if (target == null) {
            // Last resort: tap the node's center via gesture.
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val r = tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            return FindResult(true, r.ok, "tapped by gesture: ${r.note}")
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return FindResult(true, ok, if (ok) "clicked" else "click action failed")
    }

    private fun findNode(
        node: AccessibilityNodeInfo,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
        depth: Int,
    ): AccessibilityNodeInfo? {
        if (depth > 15) return null
        val textMatch = text != null && node.text?.toString()?.contains(text, ignoreCase = true) == true
        val descMatch = contentDescription != null &&
            node.contentDescription?.toString()?.contains(contentDescription, ignoreCase = true) == true
        val idMatch = resourceId != null && node.viewIdResourceName == resourceId
        if (textMatch || descMatch || idMatch) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNode(child, text, contentDescription, resourceId, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /** Current foreground package, best effort. */
    fun foregroundPackage(): String? {
        return rootInActiveWindow?.packageName?.toString()
    }
}
