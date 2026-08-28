package se.petersson.hasper

internal data class YamlWidgetSpec(
    val x: Int? = null,
    val y: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val align: Int? = null,
    val fontSize: Int? = null,
    val textColor: Int? = null,
    val backgroundColor: Int? = null,
    val radius: Int? = null,
    val textAlign: Int? = null,
    val text: String? = null,
    val absoluteX: Int = 0,
    val absoluteY: Int = 0,
    val parent: YamlBoxSpec? = null,
    val childLabels: List<YamlWidgetSpec> = emptyList(),
)

internal data class YamlBoxSpec(
    val x: Int,
    val y: Int,
    val width: Int?,
    val height: Int?,
    val radius: Int? = null,
    val backgroundColor: Int? = null,
)

internal class YamlVisualSpec private constructor(
    private val widgets: Map<String, YamlWidgetSpec>,
) {
    fun widget(id: String): YamlWidgetSpec? = widgets[id]
    fun label(text: String): YamlWidgetSpec? = widgets["@text:$text"]

    companion object {
        private val alignments = mapOf(
            "DEFAULT" to 0,
            "TOP_LEFT" to 1,
            "TOP_MID" to 2,
            "TOP_RIGHT" to 3,
            "BOTTOM_LEFT" to 4,
            "BOTTOM_MID" to 5,
            "BOTTOM_RIGHT" to 6,
            "LEFT_MID" to 7,
            "RIGHT_MID" to 8,
            "CENTER" to 9,
        )

        val EMPTY = YamlVisualSpec(emptyMap())

        fun from(root: Map<String, Any>, fontSizes: Map<String, Int>): YamlVisualSpec {
            val lvgl = root["lvgl"] as? Map<*, *> ?: return EMPTY
            val styles = parseStyles(lvgl["style_definitions"])
            val widgets = mutableMapOf<String, YamlWidgetSpec>()
            walk(lvgl["pages"], styles, fontSizes, widgets, null)
            return YamlVisualSpec(widgets)
        }

        private fun parseStyles(value: Any?): Map<String, Map<*, *>> =
            (value as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                ?.mapNotNull { style -> style["id"]?.toString()?.let { it to style } }
                ?.toMap()
                ?: emptyMap()

        private fun walk(
            value: Any?,
            styles: Map<String, Map<*, *>>,
            fontSizes: Map<String, Int>,
            output: MutableMap<String, YamlWidgetSpec>,
            parent: YamlBoxSpec?,
        ) {
            when (value) {
                is List<*> -> value.forEach { walk(it, styles, fontSizes, output, parent) }
                is Map<*, *> -> {
                    val wrapped = when {
                        value["obj"] is Map<*, *> -> value["obj"] as Map<*, *>
                        value["label"] is Map<*, *> -> value["label"] as Map<*, *>
                        else -> value
                    }
                    val resolved = resolveStyles(wrapped, styles)
                    val absoluteX = (parent?.x ?: 0) + (int(resolved["x"]) ?: 0)
                    val absoluteY = (parent?.y ?: 0) + (int(resolved["y"]) ?: 0)
                    val spec = parseWidget(resolved, styles, fontSizes, absoluteX, absoluteY, parent)
                    resolved["id"]?.toString()?.let { id ->
                        output[id] = spec
                    }
                    spec.text?.let { output.putIfAbsent("@text:$it", spec) }
                    val box = YamlBoxSpec(
                        absoluteX,
                        absoluteY,
                        spec.width,
                        spec.height,
                        spec.radius,
                        spec.backgroundColor,
                    )
                    walk(resolved["widgets"], styles, fontSizes, output, box)
                }
            }
        }

        private fun parseWidget(
            value: Map<*, *>,
            styles: Map<String, Map<*, *>>,
            fontSizes: Map<String, Int>,
            absoluteX: Int,
            absoluteY: Int,
            parent: YamlBoxSpec?,
        ): YamlWidgetSpec {
            val children = (value["widgets"] as? List<*>)
                ?.mapNotNull { child ->
                    val wrapper = child as? Map<*, *> ?: return@mapNotNull null
                    val label = wrapper["label"] as? Map<*, *> ?: return@mapNotNull null
                    val resolved = resolveStyles(label, styles)
                    parseWidget(
                        resolved,
                        styles,
                        fontSizes,
                        absoluteX + (int(resolved["x"]) ?: 0),
                        absoluteY + (int(resolved["y"]) ?: 0),
                        YamlBoxSpec(
                            absoluteX,
                            absoluteY,
                            int(value["width"]),
                            int(value["height"]),
                            int(value["radius"]),
                            color(value["bg_color"]),
                        ),
                    )
                }
                ?: emptyList()
            return YamlWidgetSpec(
                x = int(value["x"]),
                y = int(value["y"]),
                width = int(value["width"]),
                height = int(value["height"]),
                align = alignment(value["align"]),
                fontSize = value["text_font"]?.toString()?.let(fontSizes::get),
                textColor = color(value["text_color"]),
                backgroundColor = color(value["bg_color"]),
                radius = int(value["radius"]),
                textAlign = textAlignment(value["text_align"]),
                text = value["text"]?.toString(),
                absoluteX = absoluteX,
                absoluteY = absoluteY,
                parent = parent,
                childLabels = children,
            )
        }

        private fun resolveStyles(value: Map<*, *>, styles: Map<String, Map<*, *>>): Map<*, *> {
            val names = when (val style = value["styles"]) {
                is List<*> -> style.mapNotNull { it?.toString() }
                null -> emptyList()
                else -> listOf(style.toString())
            }
            if (names.isEmpty()) return value
            val merged = mutableMapOf<Any?, Any?>()
            names.forEach { name -> styles[name]?.let(merged::putAll) }
            merged.putAll(value)
            return merged
        }

        private fun int(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }

        private fun color(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.removePrefix("0x").toLongOrNull(16)?.toInt()
            else -> null
        }

        private fun alignment(value: Any?): Int? =
            value?.toString()?.uppercase()?.let(alignments::get)

        private fun textAlignment(value: Any?): Int? = when (value?.toString()?.uppercase()) {
            "LEFT" -> 1
            "CENTER" -> 2
            "RIGHT" -> 3
            else -> null
        }
    }
}
