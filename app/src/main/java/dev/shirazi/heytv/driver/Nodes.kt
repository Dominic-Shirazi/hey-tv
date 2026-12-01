// Small helpers over AccessibilityNodeInfo used by CinemaDriver: text/desc accessors, tree
// flattening, clickable-ancestor lookup and a compact one-line-per-node screen summary
// (same shape as the uiautomator summaries used while mapping CinemaHQ).

package dev.shirazi.heytv.driver

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

val AccessibilityNodeInfo.txt: String get() = text?.toString().orEmpty()
val AccessibilityNodeInfo.desc: String get() = contentDescription?.toString().orEmpty()
val AccessibilityNodeInfo.cls: String get() = className?.toString()?.substringAfterLast('.').orEmpty()
val AccessibilityNodeInfo.rect: Rect get() = Rect().also { getBoundsInScreen(it) }

fun AccessibilityNodeInfo.children(): List<AccessibilityNodeInfo> =
    (0 until childCount).mapNotNull { runCatching { getChild(it) }.getOrNull() }

/** Depth-first, document order (top-to-bottom, left-to-right as CinemaHQ lays things out). */
fun AccessibilityNodeInfo.flatten(): List<AccessibilityNodeInfo> {
    val out = ArrayList<AccessibilityNodeInfo>(256)
    fun walk(n: AccessibilityNodeInfo, depth: Int) {
        if (depth > 60) return
        out += n
        n.children().forEach { walk(it, depth + 1) }
    }
    walk(this, 0)
    return out
}

fun AccessibilityNodeInfo.descendants(): List<AccessibilityNodeInfo> = flatten().drop(1)

fun AccessibilityNodeInfo.clickableAncestor(maxUp: Int = 6): AccessibilityNodeInfo? {
    var n: AccessibilityNodeInfo? = this
    var i = 0
    while (n != null && i <= maxUp) {
        if (n.isClickable) return n
        n = n.parent
        i++
    }
    return null
}

/** All non-empty texts and content descriptions under (and including) this node, in order. */
fun AccessibilityNodeInfo.labels(): List<String> =
    flatten().flatMap { listOf(it.txt, it.desc) }.map { it.trim() }.filter { it.isNotEmpty() }

fun AccessibilityNodeInfo.summary(maxLines: Int = 250): String {
    val sb = StringBuilder()
    var lines = 0
    fun walk(n: AccessibilityNodeInfo, depth: Int) {
        if (lines >= maxLines) return
        val flags = buildString {
            if (n.isClickable) append('C')
            if (n.isFocusable) append('F')
            if (n.isFocused) append('*')
            if (n.isScrollable) append('S')
            if (n.isCheckable) append(if (n.isChecked) "[x]" else "[ ]")
            if (n.isEditable) append('E')
        }
        if (n.txt.isNotEmpty() || n.desc.isNotEmpty() || flags.isNotEmpty() || !n.viewIdResourceName.isNullOrEmpty()) {
            val r = n.rect
            sb.append("  ".repeat(minOf(depth, 10)))
                .append(n.cls)
            if (n.txt.isNotEmpty()) sb.append(" t=\"").append(n.txt.take(80).replace('\n', ' ')).append('"')
            if (n.desc.isNotEmpty()) sb.append(" d=\"").append(n.desc.take(80)).append('"')
            n.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { sb.append(" id=").append(it) }
            if (flags.isNotEmpty()) sb.append(" [").append(flags).append(']')
            sb.append(" [${r.left},${r.top}][${r.right},${r.bottom}]\n")
            lines++
        }
        n.children().forEach { walk(it, depth + 1) }
    }
    walk(this, 0)
    return sb.toString()
}
