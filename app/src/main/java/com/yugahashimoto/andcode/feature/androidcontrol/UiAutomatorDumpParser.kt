package com.yugahashimoto.andcode.feature.androidcontrol

/**
 * Reads the XML that `uiautomator dump` writes into [UiNodeSnapshot] trees, so the ADB UI dump goes
 * through the same [AndroidUiTreeSerializer] (password redaction, blocked packages, node cap) as
 * the Accessibility snapshot.
 *
 * The dump's format is fixed (`<hierarchy>` holding nested `<node attr="..." ...>` elements with
 * XML-escaped values), so a small tokenizer reads it instead of an XML library: no DOCTYPE or
 * entity expansion to guard against, and the same code runs on the device and in JVM unit tests.
 */
object UiAutomatorDumpParser {
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private val TAG = Regex("<(/?)(node|hierarchy)\\b((?:[^>\"]|\"[^\"]*\")*?)(/?)>")
    private val ATTRIBUTE = Regex("([A-Za-z_:][-A-Za-z0-9_:.]*)=\"([^\"]*)\"")
    private val BOUNDS = Regex("\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]")
    private val ENTITY = Regex("&(#x[0-9A-Fa-f]+|#\\d+|amp|lt|gt|quot|apos);")
    private val EDITABLE_CLASSES = listOf("EditText", "AutoCompleteTextView", "SearchAutoComplete")

    private class Builder(
        val attributes: Map<String, String>,
    ) {
        val children = mutableListOf<Builder>()

        fun build(): UiNodeSnapshot {
            val bounds = BOUNDS.find(attributes["bounds"].orEmpty())?.destructured?.toList()?.map(String::toInt)
            val className = attributes["class"]?.ifBlank { null }
            return UiNodeSnapshot(
                className = className,
                packageName = attributes["package"]?.ifBlank { null },
                text = attributes["text"],
                contentDescription = attributes["content-desc"],
                resourceId = attributes["resource-id"],
                left = bounds?.get(0) ?: 0,
                top = bounds?.get(1) ?: 0,
                right = bounds?.get(2) ?: 0,
                bottom = bounds?.get(3) ?: 0,
                clickable = flag("clickable") || flag("long-clickable"),
                editable = className != null && EDITABLE_CLASSES.any { className.endsWith(it) },
                scrollable = flag("scrollable"),
                checked = flag("checked"),
                focused = flag("focused"),
                isPassword = flag("password"),
                children = children.map(Builder::build),
            )
        }

        private fun flag(name: String) = attributes[name] == "true"
    }

    /** The top-level window nodes of [xml]; throws when it holds no `<node>` at all. */
    fun parse(xml: String): List<UiNodeSnapshot> {
        val roots = mutableListOf<Builder>()
        val stack = ArrayDeque<Builder>()
        for (match in TAG.findAll(xml)) {
            val groups = match.groupValues
            when {
                groups[2] != "node" -> Unit
                groups[1].isNotEmpty() -> stack.removeLastOrNull()
                else -> {
                    val attributes = ATTRIBUTE.findAll(groups[3]).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
                    val node = Builder(attributes)
                    (stack.lastOrNull()?.children ?: roots) += node
                    if (groups[4].isEmpty()) stack.addLast(node)
                }
            }
        }
        require(roots.isNotEmpty()) { "uiautomator returned no UI nodes" }
        return roots.map(Builder::build)
    }

    /**
     * One root to hand to [AndroidUiTreeSerializer.serialize]: the windows of [packageName] when one
     * is given, otherwise every window except the status and navigation bars. The root takes the
     * package that owns most of the kept windows, so a blocked app is refused as a whole.
     */
    fun rootFor(
        windows: List<UiNodeSnapshot>,
        packageName: String?,
    ): UiNodeSnapshot {
        val kept =
            if (packageName != null) {
                windows.filter { it.packageName == packageName }
            } else {
                windows.filter { it.packageName != SYSTEM_UI_PACKAGE }.ifEmpty { windows }
            }
        require(kept.isNotEmpty()) {
            "$packageName is not on screen. Visible: ${windows.mapNotNull { it.packageName }.distinct().joinToString()}"
        }
        if (kept.size == 1) return kept.single()
        val owner = kept.mapNotNull { it.packageName }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        return UiNodeSnapshot(
            className = null,
            packageName = owner,
            text = null,
            contentDescription = null,
            resourceId = null,
            left = kept.minOf { it.left },
            top = kept.minOf { it.top },
            right = kept.maxOf { it.right },
            bottom = kept.maxOf { it.bottom },
            clickable = false,
            editable = false,
            scrollable = false,
            checked = false,
            focused = false,
            isPassword = false,
            children = kept,
        )
    }

    private fun unescape(value: String): String =
        if ('&' !in value) {
            value
        } else {
            ENTITY.replace(value) { match ->
                when (val entity = match.groupValues[1]) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    else -> {
                        val code = if (entity.startsWith("#x")) entity.drop(2).toIntOrNull(16) else entity.drop(1).toIntOrNull()
                        code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: match.value
                    }
                }
            }
        }
}
