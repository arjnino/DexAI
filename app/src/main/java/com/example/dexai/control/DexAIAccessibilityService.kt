package com.example.dexai.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.Executors

/**
 * Tier 1 AccessibilityService providing displayId-aware UI tree reading,
 * gesture dispatch (tap/swipe), text input, global actions, screenshots (API 30+),
 * and triple-Volume-Down hardware kill switch.
 */
class DexAIAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val volDownTimestamps = ArrayDeque<Long>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events consumed on demand via readScreenTree(displayId) to minimize battery & CPU overhead.
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (volumeKillEnabledProvider()) {
                val now = System.currentTimeMillis()
                volDownTimestamps.addLast(now)
                while (volDownTimestamps.isNotEmpty() && now - volDownTimestamps.first() > 1200L) {
                    volDownTimestamps.removeFirst()
                }
                if (volDownTimestamps.size >= 3) {
                    volDownTimestamps.clear()
                    onKillSwitchTriggered()
                    return true
                }
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
            _connected.value = false
        }
        screenshotExecutor.shutdownNow()
    }

    fun readScreenTree(displayId: Int, maxNodes: Int = 180): String {
        val sb = StringBuilder()
        val roots = rootsForDisplay(displayId)
        if (roots.isEmpty()) {
            return "No accessible window content on displayId=$displayId."
        }
        var count = 0
        for (root in roots) {
            dumpNode(root, 0, sb) {
                count++
                count <= maxNodes
            }
            if (count > maxNodes) {
                sb.append("... [truncated at $maxNodes nodes]\n")
                break
            }
        }
        return sb.toString().ifBlank { "Screen tree empty on displayId=$displayId." }
    }

    private fun rootsForDisplay(displayId: Int): List<AccessibilityNodeInfo> {
        val windows = windowsOnAllDisplays?.get(displayId)
        return if (windows != null && windows.size > 0) {
            (0 until windows.size).mapNotNull { windows.get(it).root }
        } else {
            listOfNotNull(rootInActiveWindow)
        }
    }

    private fun dumpNode(node: AccessibilityNodeInfo?, depth: Int, sb: StringBuilder, takeSlot: () -> Boolean) {
        if (node == null || !takeSlot()) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.take(80)?.replace("\n", " ")
        val desc = node.contentDescription?.toString()?.take(60)?.replace("\n", " ")
        val resId = node.viewIdResourceName?.substringAfterLast("/")
        val flags = buildList {
            if (node.isClickable) add("click")
            if (node.isEditable) add("edit")
            if (node.isScrollable) add("scroll")
            if (node.isFocused) add("focus")
            if (node.isChecked) add("checked")
        }.joinToString(",")

        val hasSignal = !text.isNullOrBlank() || !desc.isNullOrBlank() || node.isClickable || node.isEditable
        if (hasSignal || depth <= 2) {
            val indent = "  ".repeat(depth.coerceAtMost(8))
            sb.append(indent)
            sb.append(node.className?.toString()?.substringAfterLast('.') ?: "View")
            if (!resId.isNullOrBlank()) sb.append("#").append(resId)
            if (!text.isNullOrBlank()) sb.append(" text=\"").append(text).append("\"")
            if (!desc.isNullOrBlank()) sb.append(" desc=\"").append(desc).append("\"")
            sb.append(" [").append(rect.left).append(",").append(rect.top)
                .append(",").append(rect.right).append(",").append(rect.bottom).append("]")
            if (node.isClickable || node.isEditable) {
                sb.append(" @(").append(rect.centerX()).append(",").append(rect.centerY()).append(")")
            }
            if (flags.isNotEmpty()) sb.append(" {").append(flags).append("}")
            sb.append("\n")
        }
        for (i in 0 until node.childCount) {
            dumpNode(node.getChild(i), depth + 1, sb, takeSlot)
        }
    }

    suspend fun clickNode(displayId: Int, query: String): Result<String> {
        val needle = query.trim()
        if (needle.isEmpty()) return Result.failure(IllegalArgumentException("Missing query"))
        val roots = rootsForDisplay(displayId)
        if (roots.isEmpty()) return Result.success("No accessible window content on displayId=$displayId.")

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        roots.forEach { collectNodes(it, candidates) }
        val match = candidates.firstOrNull { exactMatch(it, needle) }
            ?: candidates.firstOrNull { partialMatch(it, needle) }
            ?: return Result.success("No UI element matching '$needle' found on displayId=$displayId.")

        var clickable: AccessibilityNodeInfo? = match
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        val target = clickable ?: match
        val rect = Rect().also { target.getBoundsInScreen(it) }
        val label = target.text?.toString()?.ifBlank { null }
            ?: target.contentDescription?.toString()?.ifBlank { null }
            ?: match.text?.toString()?.ifBlank { null }
            ?: needle
        if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return Result.success("Clicked '$label' via ACTION_CLICK at (${rect.centerX()},${rect.centerY()}) on displayId=$displayId")
        }
        if (rect.width() > 0 && rect.height() > 0) {
            val tapped = tap(displayId, rect.centerX().toFloat(), rect.centerY().toFloat())
            if (tapped) {
                return Result.success("Clicked '$label' via gesture tap at (${rect.centerX()},${rect.centerY()}) on displayId=$displayId")
            }
        }
        return Result.success("Matched '$label' at $rect, but click action was rejected by target window.")
    }

    suspend fun scrollScreen(displayId: Int, direction: String): String {
        val dir = direction.trim().lowercase()
        val roots = rootsForDisplay(displayId)
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        roots.forEach { collectNodes(it, nodes) }
        val scrollable = nodes.firstOrNull { it.isScrollable }
        if (scrollable != null) {
            val action = when (dir) {
                "up", "backward", "prev" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                "down", "forward", "next", "" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else -> 0
            }
            if (action != 0 && scrollable.performAction(action)) {
                return "Scrolled $dir via ACTION_SCROLL on displayId=$displayId"
            }
        }
        val bounds = Rect()
        roots.firstOrNull()?.getBoundsInScreen(bounds)
        val cx = if (bounds.width() > 0) bounds.centerX().toFloat() else 540f
        val cy = if (bounds.height() > 0) bounds.centerY().toFloat() else 900f
        val dx = (bounds.width().takeIf { it > 0 } ?: 1080) * 0.3f
        val dy = (bounds.height().takeIf { it > 0 } ?: 1920) * 0.3f
        val ok = when (dir) {
            "up", "backward" -> swipe(displayId, cx, cy - dy, cx, cy + dy, 320)
            "left" -> swipe(displayId, cx + dx, cy, cx - dx, cy, 320)
            "right" -> swipe(displayId, cx - dx, cy, cx + dx, cy, 320)
            else -> swipe(displayId, cx, cy + dy, cx, cy - dy, 320)
        }
        return if (ok) "Scrolled $dir via swipe on displayId=$displayId" else "Scroll failed on displayId=$displayId"
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || out.size >= 400) return
        out += node
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out)
        }
    }

    private fun exactMatch(node: AccessibilityNodeInfo, needle: String): Boolean {
        val t = node.text?.toString()?.trim()
        val d = node.contentDescription?.toString()?.trim()
        val id = node.viewIdResourceName?.substringAfterLast("/")?.trim()
        return needle.equals(t, ignoreCase = true) ||
            needle.equals(d, ignoreCase = true) ||
            needle.equals(id, ignoreCase = true)
    }

    private fun partialMatch(node: AccessibilityNodeInfo, needle: String): Boolean {
        val t = node.text?.toString().orEmpty()
        val d = node.contentDescription?.toString().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        return t.contains(needle, ignoreCase = true) ||
            d.contains(needle, ignoreCase = true) ||
            id.contains(needle, ignoreCase = true)
    }

    suspend fun tap(displayId: Int, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        val gesture = GestureDescription.Builder()
            .setDisplayId(displayId)
            .addStroke(stroke)
            .build()
        return dispatchGestureAwait(gesture)
    }

    suspend fun swipe(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(80, 2000))
        val gesture = GestureDescription.Builder()
            .setDisplayId(displayId)
            .addStroke(stroke)
            .build()
        return dispatchGestureAwait(gesture)
    }

    fun typeTextIntoFocused(displayId: Int, text: String): Boolean {
        val windows = windowsOnAllDisplays?.get(displayId)
        val roots = if (windows != null && windows.size > 0) {
            (0 until windows.size).mapNotNull { windows.get(it).root }
        } else {
            listOfNotNull(rootInActiveWindow)
        }
        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditable(root)
            if (focused != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
        return false
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocusable) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun performGlobal(actionName: String): Boolean {
        val code = when (actionName.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            else -> return false
        }
        return performGlobalAction(code)
    }

    suspend fun captureScreenshotMeta(displayId: Int): Result<String> {
        val deferred = CompletableDeferred<Result<String>>()
        takeScreenshot(
            displayId,
            screenshotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    runCatching {
                        val hwBuf = screenshot.hardwareBuffer
                        val bmp = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                        hwBuf.close()
                        if (bmp == null) {
                            deferred.complete(Result.failure(IllegalStateException("Null bitmap")))
                            return
                        }
                        val sw = bmp.copy(Bitmap.Config.ARGB_8888, false)
                        if (sw == null) {
                            bmp.recycle()
                            deferred.complete(Result.failure(IllegalStateException("Software bitmap copy returned null")))
                            return
                        }
                        val out = ByteArrayOutputStream()
                        sw.compress(Bitmap.CompressFormat.JPEG, 70, out)
                        val bytes = out.toByteArray()
                        val shotDir = java.io.File(cacheDir, "screenshots").apply { mkdirs() }
                        val shotFile = java.io.File(shotDir, "display_${displayId}_latest.jpg")
                        shotFile.writeBytes(bytes)
                        val b64Len = Base64.getEncoder().encodeToString(bytes).length
                        val info = "Screenshot captured on displayId=$displayId (${sw.width}x${sw.height}, ${bytes.size} bytes JPEG, base64 len=$b64Len, path=${shotFile.absolutePath})"
                        sw.recycle()
                        bmp.recycle()
                        deferred.complete(Result.success(info))
                    }.onFailure {
                        deferred.complete(Result.failure(it))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    deferred.complete(Result.failure(IllegalStateException("takeScreenshot error code=$errorCode")))
                }
            }
        )
        return withTimeoutOrNull(6000L) { deferred.await() }
            ?: Result.failure(IllegalStateException("Screenshot timed out"))
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = Handler(Looper.getMainLooper()).post {
            val ok = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null
            )
            if (!ok) deferred.complete(false)
        }
        if (!dispatched) return false
        return withTimeoutOrNull(5000L) { deferred.await() } ?: false
    }

    companion object {
        @Volatile
        var instance: DexAIAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        @Volatile
        var volumeKillEnabledProvider: () -> Boolean = { true }

        @Volatile
        var onKillSwitchTriggered: () -> Unit = {}
    }
}
