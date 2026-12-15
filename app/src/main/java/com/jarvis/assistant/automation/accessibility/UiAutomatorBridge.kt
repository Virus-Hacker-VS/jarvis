package com.jarvis.assistant.automation.accessibility

import android.util.Log
import com.jarvis.assistant.privilege.PrivilegeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class PrivilegedUiNode(
    val text: String,
    val contentDesc: String,
    val resourceId: String,
    val className: String,
    val boundsLeft: Int,
    val boundsTop: Int,
    val boundsRight: Int,
    val boundsBottom: Int,
    val clickable: Boolean,
    val enabled: Boolean
) {
    val centerX: Int get() = (boundsLeft + boundsRight) / 2
    val centerY: Int get() = (boundsTop + boundsBottom) / 2
    val primaryLabel: String
        get() = text.ifBlank { contentDesc }.ifBlank { resourceId.substringAfterLast("/") }
}

/**
 * Bridges AndroidX UIAutomator 2.4 (`androidx.test.uiautomator` + `uiautomator-shell`)
 * with LibSU/Shizuku privileged shell when standard AccessibilityNodeInfo is restricted
 * (e.g., FLAG_SECURE overlays, system dialogs, or cross-user views).
 */
object UiAutomatorBridge {

    private const val TAG = "UiAutomatorBridge"
    private const val DUMP_PATH = "/data/local/tmp/jarvis_ui_dump.xml"

    fun sdkVersionSummary(): String {
        val hasUiAutomator = try {
            Class.forName("androidx.test.uiautomator.UiDevice")
            true
        } catch (_: Throwable) {
            false
        }
        val hasShell = try {
            Class.forName("androidx.test.shell.Shell")
            true
        } catch (_: Throwable) {
            false
        }
        return "UIAutomator2.4=${hasUiAutomator}, UiAutomatorShell=${hasShell}"
    }

    /**
     * Captures live window hierarchy via `uiautomator dump` over Root/Shizuku when active.
     */
    suspend fun dumpPrivilegedHierarchy(): List<PrivilegedUiNode> = withContext(Dispatchers.IO) {
        if (PrivilegeManager.currentMode() == PrivilegeManager.Mode.LOCAL) {
            return@withContext emptyList()
        }
        val cmd = "uiautomator dump --compressed $DUMP_PATH >/dev/null 2>&1 && cat $DUMP_PATH"
        val res = PrivilegeManager.runShell(cmd, timeoutMs = 8_000)
        if (!res.success || res.output.isBlank()) {
            Log.d(TAG, "Privileged UI dump returned empty: ${res.error}")
            return@withContext emptyList()
        }
        parseUiAutomatorXml(res.output)
    }

    suspend fun tapCoordinatesPrivileged(x: Int, y: Int): Boolean {
        if (PrivilegeManager.currentMode() == PrivilegeManager.Mode.LOCAL) return false
        val res = PrivilegeManager.runShell("input tap $x $y", timeoutMs = 4_000)
        return res.success
    }

    suspend fun swipePrivileged(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 320): Boolean {
        if (PrivilegeManager.currentMode() == PrivilegeManager.Mode.LOCAL) return false
        val res = PrivilegeManager.runShell("input swipe $x1 $y1 $x2 $y2 $durationMs", timeoutMs = 5_000)
        return res.success
    }

    suspend fun keyEventPrivileged(keyCode: Int): Boolean {
        if (PrivilegeManager.currentMode() == PrivilegeManager.Mode.LOCAL) return false
        val res = PrivilegeManager.runShell("input keyevent $keyCode", timeoutMs = 4_000)
        return res.success
    }

    suspend fun scrollPrivileged(direction: String, screenW: Int = 1080, screenH: Int = 2400): Boolean {
        val cx = screenW / 2
        return when (direction.lowercase(Locale.ROOT).trim()) {
            "down" -> swipePrivileged(cx, (screenH * 0.72f).toInt(), cx, (screenH * 0.28f).toInt(), 300)
            "up" -> swipePrivileged(cx, (screenH * 0.30f).toInt(), cx, (screenH * 0.76f).toInt(), 300)
            "left" -> swipePrivileged((screenW * 0.20f).toInt(), screenH / 2, (screenW * 0.80f).toInt(), screenH / 2, 260)
            "right" -> swipePrivileged((screenW * 0.80f).toInt(), screenH / 2, (screenW * 0.20f).toInt(), screenH / 2, 260)
            else -> false
        }
    }

    fun parseUiAutomatorXml(xml: String): List<PrivilegedUiNode> {
        val out = mutableListOf<PrivilegedUiNode>()
        val nodeRegex = Regex("""<node\s+([^>]+?)/?>""")
        val attrRegex = Regex("""(\S+?)="([^"]*)"""")
        val boundsRegex = Regex("""\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")

        for (match in nodeRegex.findAll(xml)) {
            val rawAttrs = match.groupValues[1]
            val attrs = mutableMapOf<String, String>()
            for (a in attrRegex.findAll(rawAttrs)) {
                attrs[a.groupValues[1]] = a.groupValues[2]
            }
            val boundsStr = attrs["bounds"].orEmpty()
            val bm = boundsRegex.find(boundsStr) ?: continue
            val l = bm.groupValues[1].toIntOrNull() ?: continue
            val t = bm.groupValues[2].toIntOrNull() ?: continue
            val r = bm.groupValues[3].toIntOrNull() ?: continue
            val b = bm.groupValues[4].toIntOrNull() ?: continue
            val text = attrs["text"].orEmpty().trim()
            val desc = attrs["content-desc"].orEmpty().trim()
            val rid = attrs["resource-id"].orEmpty().trim()
            val clickable = attrs["clickable"] == "true"
            val enabled = attrs["enabled"] != "false"
            if (r > l && b > t && (clickable || text.isNotBlank() || desc.isNotBlank())) {
                out += PrivilegedUiNode(
                    text = text,
                    contentDesc = desc,
                    resourceId = rid,
                    className = attrs["class"].orEmpty(),
                    boundsLeft = l,
                    boundsTop = t,
                    boundsRight = r,
                    boundsBottom = b,
                    clickable = clickable,
                    enabled = enabled
                )
            }
        }
        return out
    }

    fun findBestPrivilegedNode(nodes: List<PrivilegedUiNode>, query: String): PrivilegedUiNode? {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return null
        return nodes.firstOrNull { it.primaryLabel.equals(clean, ignoreCase = true) }
            ?: nodes.firstOrNull { it.primaryLabel.lowercase(Locale.ROOT).contains(clean) }
    }
}
