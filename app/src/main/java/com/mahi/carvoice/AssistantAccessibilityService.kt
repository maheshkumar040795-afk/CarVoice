package com.mahi.carvoice

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The "hands" of the assistant: reads the screen and taps things.
 * Also: while this service is on, Android lets the app open other apps from the background,
 * and the system starts it again automatically every time the head unit boots.
 */
class AssistantAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AssistantAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        instance = this
        // A microphone service must be started while something of ours is on screen,
        // so bounce through MainActivity, which starts VoiceService and hides itself.
        if (VoiceServiceState.running) return
        try { startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) } catch (e: Exception) { android.util.Log.w("CarVoiceA11y", "autostart failed", e) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ---------- reading the screen ----------

    /** Visible text on screen, sent to Claude so "play the first one" etc. works. */
    fun visibleTexts(limit: Int = 60): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = LinkedHashSet<String>()
        walk(root) { n ->
            val t = (n.text?.toString() ?: n.contentDescription?.toString())?.trim()
            if (!t.isNullOrEmpty() && n.isVisibleToUser) out.add(t.take(80))
            out.size < limit
        }
        return out.toList()
    }

    // ---------- acting on the screen ----------

    fun clickText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        root.findAccessibilityNodeInfosByText(target)
            ?.firstOrNull { it.isVisibleToUser }
            ?.let { if (clickNode(it)) return true }
        val t = target.lowercase()
        var found: AccessibilityNodeInfo? = null
        walk(root) { n ->
            val label = (n.text ?: n.contentDescription)?.toString()?.lowercase()
            if (label != null && n.isVisibleToUser && label.contains(t)) found = n
            found == null
        }
        return found?.let { clickNode(it) } ?: false
    }

    fun currentPackage(): String? = rootInActiveWindow?.packageName?.toString()

    /** Clicks the first visible element whose text/description is exactly one of [labels]. */
    fun clickExact(labels: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val wanted = labels.map { it.lowercase() }
        for (label in wanted) {
            var hit: AccessibilityNodeInfo? = null
            walk(root) { n ->
                val t = n.text?.toString()?.trim()?.lowercase()
                val d = n.contentDescription?.toString()?.trim()?.lowercase()
                if (n.isVisibleToUser && (t == label || d == label)) hit = n
                hit == null
            }
            if (hit != null && clickNode(hit!!)) return true
        }
        return false
    }

    /** YouTube result cards have a content description ending in "play video". */
    fun clickYouTubeFirstResult(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != ActionExecutor.YOUTUBE) return false
        var card: AccessibilityNodeInfo? = null
        walk(root) { n ->
            val d = n.contentDescription?.toString()?.lowercase() ?: ""
            if (n.isVisibleToUser && d.contains("play video")) card = n
            card == null
        }
        return card?.let { clickNode(it) } ?: false
    }

    /** Fallback for Spotify / YT Music when search opened but nothing started. */
    fun clickFirstPlayable(): Boolean {
        val root = rootInActiveWindow ?: return false
        var btn: AccessibilityNodeInfo? = null
        walk(root) { n ->
            val d = (n.contentDescription ?: n.text)?.toString()?.lowercase() ?: ""
            if (n.isVisibleToUser && (d == "play" || d.startsWith("play "))) btn = n
            btn == null
        }
        return btn?.let { clickNode(it) } ?: false
    }

    fun doGlobal(cmd: String) {
        when (cmd) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "scroll_down" -> scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "scroll_up" -> scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        }
    }

    private fun scroll(action: Int) {
        val root = rootInActiveWindow ?: return
        var scrollable: AccessibilityNodeInfo? = null
        walk(root) { n ->
            if (n.isScrollable && n.isVisibleToUser) scrollable = n
            scrollable == null
        }
        scrollable?.performAction(action)
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        return n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    /** Depth-first walk; [visit] returns false to stop. */
    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (!visit(node)) return false
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (!walk(c, visit)) return false
        }
        return true
    }
}
