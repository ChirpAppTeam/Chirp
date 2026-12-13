package cn.youzifeile.chirp.ui

import android.content.Context
import android.graphics.Rect
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import cn.youzifeile.chirp.R
import java.io.File
import java.lang.reflect.Modifier

/**
 * Find a screenshot by its Android labels, including icon-only actions. Only
 * store matching resource names, never field contents, notification text or
 * dynamically formatted values. Read the foremost app window, not the views
 * behind a sheet or dialog. The bounds file also covers unlabelled actions
 * and dynamic rows. It contains no user text. A match is a review aid, not a
 * click assertion.
 */
internal class VisualLabelIndex(private val context: Context) {
    private val labels = R.string::class.java.fields.asSequence()
        .filter { it.type == Int::class.javaPrimitiveType && Modifier.isStatic(it.modifiers) }
        .groupBy({ context.getString(it.getInt(null)) }, { it.name })

    // Many statuses are separate parts of a single accessibility label, for
    // example a transfer phase followed by its progress. Only match whole parts.
    private fun keys(text: CharSequence?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val label = text.toString()
        return labels[label] ?: label.split(" · ", "\n").flatMap { labels[it.trim()].orEmpty() }
    }

    fun write(directory: File, name: String, root: AccessibilityNodeInfo, insets: WindowInsets?, width: Int, height: Int) {
        val matches = sortedMapOf<String, String>()
        val controls = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo, owner: MutableSet<String>?) {
            if (node.packageName != context.packageName) return
            val kind = when {
                node.isEditable -> "field"
                node.isCheckable -> "check"
                node.rangeInfo != null && node.isFocusable -> "range"
                node.isLongClickable && node.isClickable -> "both"
                node.isLongClickable -> "hold"
                node.isClickable -> "tap"
                else -> null
            }
            val action = if (kind != null) sortedSetOf<String>() else null
            val group = action ?: owner
            val visible = node.isVisibleToUser
            // Include only geometry for password fields. Their reveal buttons are
            // independently labelled actions and still need to be reviewed.
            if (visible && !node.isPassword) {
                val texts = listOf(node.text, node.contentDescription, node.hintText, node.stateDescription)
                val gestures = node.actionList.filter {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK || it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
                }.mapNotNull { it.label }
                for (text in texts + gestures) {
                    for (key in keys(text)) {
                        if (group == null) matches.putIfAbsent(key, "text") else {
                            group.add(key)
                            matches[key] = "control"
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, group) }
            if (visible && action != null) {
                val area = Rect().also(node::getBoundsInScreen)
                if (!area.isEmpty) controls += listOf(kind, area.left, area.top, area.right, area.bottom,
                    node.isEnabled, action.joinToString(",").ifEmpty { "-" }).joinToString("\t")
            }
        }
        walk(root, null)
        val folder = File(directory, "labels").apply { mkdirs() }
        File(folder, "$name.tsv").printWriter().use { out ->
            for ((key, type) in matches) out.println("$key\t$type")
        }
        val edges = insets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
            or WindowInsets.Type.displayCutout()) ?: android.graphics.Insets.NONE
        val bounds = File(directory, "controls").apply { mkdirs() }
        File(bounds, "$name.tsv").printWriter().use { out ->
            out.println(listOf("window", edges.left, edges.top, width - edges.right, height - edges.bottom,
                context.resources.displayMetrics.density, insets?.isVisible(WindowInsets.Type.ime()) == true).joinToString("\t"))
            for (control in controls) out.println(control)
        }
    }
}
