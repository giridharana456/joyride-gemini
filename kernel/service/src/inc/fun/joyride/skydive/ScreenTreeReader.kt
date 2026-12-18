package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

/**
 * Reads the focused Android window into a compact numbered element list with normalized
 * 0..1000 coordinates so Gemini can target elements accurately by `[index]` or `(x, y)`.
 */
internal object ScreenTreeReader {
    private const val MAX_ELEMENTS = 80
    private const val MAX_LABEL_LEN = 64
    private const val MAX_DEPTH = 28

    data class Element(
        val index: Int,
        val normX: Int,
        val normY: Int,
        val label: String,
        val editable: Boolean,
        val scrollable: Boolean,
        val line: String,
    )

    data class Snapshot(
        val app: String?,
        val text: String,
        val elements: Map<Int, Element>,
        val fingerprint: Int = text.hashCode(),
    )

    fun capture(ax: SkydiveWindows): Snapshot {
        val target = runCatching { ax.target() }.getOrNull()
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val w = bounds.width().coerceAtLeast(1)
        val h = bounds.height().coerceAtLeast(1)
        val focused = ax.windows.firstOrNull { it.isFocused }
        val root = focused?.root
        if (target == null || root == null) {
            return Snapshot(app = target?.app, text = "", elements = emptyMap())
        }

        val collected = ArrayList<Element>(MAX_ELEMENTS)
        val rect = Rect()
        walk(root, 0, bounds, w, h, rect, collected)

        val sb = StringBuilder()
        sb.append("app: ").append(target.app)
        if (target.keyboard != null) sb.append(" | keyboard open")
        val map = LinkedHashMap<Int, Element>(collected.size)
        for (el in collected) {
            map[el.index] = el
            sb.append('\n').append(el.line)
        }
        return Snapshot(app = target.app, text = sb.toString(), elements = map)
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        depth: Int,
        screen: Rect,
        w: Int,
        h: Int,
        rect: Rect,
        out: MutableList<Element>,
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_ELEMENTS || !node.isVisibleToUser) return
        node.getBoundsInScreen(rect)
        val visible = !rect.isEmpty && Rect.intersects(rect, screen)
        if (visible) {
            val label = ownLabel(node)
            val actionable = node.isClickable || node.isLongClickable || node.isEditable || node.isScrollable || node.isCheckable
            if (actionable || !label.isNullOrBlank()) {
                val effectiveLabel = label ?: gatherChildLabels(node)
                if (actionable || effectiveLabel.isNotBlank()) {
                    val cx = rect.centerX().coerceIn(0, w - 1)
                    val cy = rect.centerY().coerceIn(0, h - 1)
                    val nx = ((cx.toDouble() / (w - 1).coerceAtLeast(1)) * 1000.0).roundToInt().coerceIn(0, 1000)
                    val ny = ((cy.toDouble() / (h - 1).coerceAtLeast(1)) * 1000.0).roundToInt().coerceIn(0, 1000)
                    val idx = out.size + 1
                    val cls = node.className?.toString()?.substringAfterLast('.')?.ifEmpty { null } ?: "View"
                    val line = buildString {
                        append('[').append(idx).append("] ").append(cls)
                        if (effectiveLabel.isNotEmpty()) append(" \"").append(effectiveLabel).append('"')
                        if (node.isClickable) append(" clickable")
                        if (node.isEditable) append(" editable")
                        if (node.isScrollable) append(" scrollable")
                        if (node.isCheckable) append(if (node.isChecked) " checked" else " unchecked")
                        if (!node.isEnabled) append(" disabled")
                        if (node.isFocused) append(" focused")
                        append(" (").append(nx).append(',').append(ny).append(')')
                    }
                    out.add(Element(idx, nx, ny, effectiveLabel, node.isEditable, node.isScrollable, line))
                }
            }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_ELEMENTS) break
            val child = node.getChild(i) ?: continue
            walk(child, depth + 1, screen, w, h, rect, out)
        }
    }

    private fun ownLabel(node: AccessibilityNodeInfo): String? {
        val raw = node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: node.hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: return null
        return normalize(raw)
    }

    private fun gatherChildLabels(node: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(4)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (!child.isClickable && !child.isEditable) {
                ownLabel(child)?.let { parts.add(it) }
            }
            if (parts.size >= 4) break
        }
        return normalize(parts.joinToString(" "))
    }

    internal fun normalize(raw: String): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        return if (clean.length <= MAX_LABEL_LEN) clean else clean.take(MAX_LABEL_LEN - 1) + "…"
    }
}
