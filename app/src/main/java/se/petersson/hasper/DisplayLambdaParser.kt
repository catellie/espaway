package se.petersson.hasper

import android.util.Log
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import kotlin.math.roundToInt

/**
 * Best-effort parser for ESPHome display: lambda YAML files.
 * Converts C++ pixel-drawing lambdas into LVGL pages with labels and entity bindings.
 * Declarative display histories are rendered without executing device-side C++.
 */
class DisplayLambdaParser {

    companion object {
        private const val TAG = "ESPAway-DLP"
    }

    // sensor local id → HA entity_id
    private val sensorEntityMap = mutableMapOf<String, String>()
    // font id → size
    private val fontSizeMap = mutableMapOf<String, Int>()
    // color variable name → RGB int
    private val colorMap = mutableMapOf<String, Int>()
    // local value_or_history variable → ESPHome sensor id
    private val valueVariableSensorMap = mutableMapOf<String, String>()

    private var displayWidth = 240
    private var displayHeight = 240
    private var scale = 2.0

    private var widgetCounter = 0
    val timeWidgetIds = mutableListOf<String>()
    private val _warnings = mutableListOf<String>()
    private var historyConfig: DisplayHistoryConfig? = null
    private val historyBindings = mutableMapOf<Int, HistoryBinding>()

    val historyPath: String?
        get() = historyConfig?.path

    private data class HistoryBinding(
        val series: DisplayHistorySeries,
        val graph: Long,
        val trendOutline: Long?,
        val trendColor: Long?,
    )

    fun parse(yamlContent: String): List<String> {
        historyConfig = try {
            DisplayHistoryConfigParser.parse(yamlContent)
        } catch (e: Exception) {
            _warnings += "Display history config error: ${e.message}"
            null
        }
        val cleaned = yamlContent
            .replace(Regex("!lambda\\s+"), "")
            .replace(Regex("!secret\\s+"), "")
            .replace(Regex("!include\\s+"), "")

        val options = LoaderOptions()
        val yaml = Yaml(SafeConstructor(options))
        val root: Map<String, Any>
        try {
            @Suppress("UNCHECKED_CAST")
            root = yaml.load(cleaned) as? Map<String, Any> ?: run {
                Log.e(TAG, "YAML root is not a map")
                return _warnings
            }
        } catch (e: Exception) {
            Log.e(TAG, "YAML parse error: ${e.message}")
            _warnings.add("YAML parse error: ${e.message}")
            return _warnings
        }

        extractSensorMappings(root)
        extractFontSizes(root)
        extractDisplayDimensions(root)
        // No coordinate scaling — LVGL surface matches native display dimensions.
        // Android upscales the bitmap to fill the view.
        scale = 1.0

        val lambda = extractLambda(root)
        if (lambda == null) {
            Log.e(TAG, "No display lambda found")
            _warnings.add("No display lambda found")
            return _warnings
        }

        extractColors(lambda)
        extractValueVariables(lambda)

        val header = extractHeader(lambda)
        val pageBlocks = extractPageBlocks(lambda)

        if (pageBlocks.isEmpty()) {
            // No page structure — treat the whole lambda as a single page
            val allElements = parseElements(lambda)
            buildSinglePage(header, allElements)
        } else {
            buildPages(header, pageBlocks)
        }

        return _warnings
    }

    private fun extractSensorMappings(root: Map<String, Any>) {
        for (section in listOf("sensor", "text_sensor", "binary_sensor")) {
            @Suppress("UNCHECKED_CAST")
            val sensors = root[section] as? List<Map<String, Any>> ?: continue
            for (sensor in sensors) {
                val platform = sensor["platform"]?.toString() ?: continue
                if (platform != "homeassistant") continue
                val id = sensor["id"]?.toString() ?: continue
                val entityId = sensor["entity_id"]?.toString() ?: continue
                sensorEntityMap[id] = entityId
                Log.d(TAG, "Sensor: $id → $entityId")
            }
        }
        Log.i(TAG, "Found ${sensorEntityMap.size} HA sensor mappings")
    }

    private fun extractFontSizes(root: Map<String, Any>) {
        @Suppress("UNCHECKED_CAST")
        val fonts = root["font"] as? List<Map<String, Any>> ?: return
        for (font in fonts) {
            val id = font["id"]?.toString() ?: continue
            val size = (font["size"] as? Number)?.toInt() ?: continue
            fontSizeMap[id] = size
        }
    }

    private fun extractDisplayDimensions(root: Map<String, Any>) {
        @Suppress("UNCHECKED_CAST")
        val displays = root["display"] as? List<Map<String, Any>> ?: return
        val display = displays.firstOrNull() ?: return
        @Suppress("UNCHECKED_CAST")
        val dims = display["dimensions"] as? Map<String, Any> ?: return
        displayWidth = (dims["width"] as? Number)?.toInt() ?: 240
        displayHeight = (dims["height"] as? Number)?.toInt() ?: 240
    }

    private fun extractLambda(root: Map<String, Any>): String? {
        @Suppress("UNCHECKED_CAST")
        val displays = root["display"] as? List<Map<String, Any>> ?: return null
        val display = displays.firstOrNull() ?: return null
        return display["lambda"]?.toString()
    }

    private fun extractColors(lambda: String) {
        // Parse: auto white = Color(255, 255, 255);
        val pattern = Regex("""auto\s+(\w+)\s*=\s*Color\((\d+),\s*(\d+),\s*(\d+)\)""")
        for (match in pattern.findAll(lambda)) {
            val name = match.groupValues[1]
            val r = match.groupValues[2].toInt()
            val g = match.groupValues[3].toInt()
            val b = match.groupValues[4].toInt()
            colorMap[name] = (r shl 16) or (g shl 8) or b
        }
        Log.d(TAG, "Colors: $colorMap")
    }

    private fun extractValueVariables(lambda: String) {
        val pattern = Regex(
            """(?:float|auto)\s+(\w+)\s*=\s*value_or_history\(\d+,\s*id\((\w+)\)\.state\)""",
        )
        for (match in pattern.findAll(lambda)) {
            valueVariableSensorMap[match.groupValues[1]] = match.groupValues[2]
        }
    }

    private fun extractHeader(lambda: String): String {
        // Everything before first "if (page ==" or "} else if (page =="
        val idx = lambda.indexOf("if (page ==")
        return if (idx > 0) lambda.substring(0, idx) else ""
    }

    private fun extractPageBlocks(lambda: String): List<Pair<Int, String>> {
        val pages = mutableListOf<Pair<Int, String>>()
        // Match: if (page == N) { ... } else if (page == M) { ... }
        val pattern = Regex("""(?:if|else if)\s*\(page\s*==\s*(\d+)\)\s*\{""")
        val matches = pattern.findAll(lambda).toList()

        for (i in matches.indices) {
            val pageIdx = matches[i].groupValues[1].toInt()
            val blockStart = matches[i].range.last + 1
            val blockEnd = if (i + 1 < matches.size) {
                // Find the "} else if" before the next match
                val nextStart = matches[i + 1].range.first
                // Walk back to find the closing brace
                lambda.lastIndexOf("}", nextStart)
            } else {
                // Find matching closing brace (handle nested braces)
                findMatchingBrace(lambda, blockStart)
            }

            if (blockEnd > blockStart) {
                pages.add(pageIdx to lambda.substring(blockStart, blockEnd))
            }
        }
        Log.i(TAG, "Found ${pages.size} page blocks")
        return pages
    }

    private fun findMatchingBrace(s: String, startAfterOpen: Int): Int {
        var depth = 1
        for (i in startAfterOpen until s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
        }
        return s.length
    }

    // Parsed element types
    private sealed class Element {
        data class StaticLabel(val x: Int, val y: Int, val fontId: String, val colorName: String, val text: String, val rightAlign: Boolean = false, val centerAlign: Boolean = false) : Element()
        data class SensorLabel(val x: Int, val y: Int, val fontId: String, val colorName: String, val format: String, val sensorId: String, val rightAlign: Boolean = false, val isTimestamp: Boolean = false) : Element()
        data class TimeLine(val x: Int, val y: Int, val fontId: String, val colorName: String, val format: String, val centerAlign: Boolean = false) : Element()
        data class HLine(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val colorName: String) : Element()
    }

    private fun parseElements(block: String): List<Element> {
        val elements = mutableListOf<Element>()

        for (line in block.lines()) {
            val trimmed = line.trim()

            // it.strftime(x, y, id(font), color, [TextAlign::ALIGN,] "format", ...)
            val strftimeMatch = Regex(
                """it\.strftime\((\d+),\s*(\d+),\s*id\((\w+)\),\s*(\w+),\s*(?:TextAlign::(\w+),\s*)?"([^"]+)""""
            ).find(trimmed)
            if (strftimeMatch != null) {
                val (x, y, font, color, align, fmt) = strftimeMatch.destructured
                elements.add(Element.TimeLine(x.toInt(), y.toInt(), font, color, fmt, align == "CENTER" || align == "TOP_CENTER"))
                continue
            }

            // it.printf(x, y, id(font), color, [TextAlign::ALIGN,] "format", id(sensor).state)
            // Also match: ..., fmt_ago(now_utc, id(sensor).state).c_str())
            val printfMatch = Regex(
                """it\.printf\((\d+),\s*(\d+),\s*id\((\w+)\),\s*(\w+),\s*(?:TextAlign::(\w+),\s*)?"([^"]+)",\s*(?:id\((\w+)\)\.state|fmt_ago\(\w+,\s*id\((\w+)\)\.state\)\.c_str\(\))"""
            ).find(trimmed)
            if (printfMatch != null) {
                val x = printfMatch.groupValues[1].toInt()
                val y = printfMatch.groupValues[2].toInt()
                val font = printfMatch.groupValues[3]
                val color = printfMatch.groupValues[4]
                val align = printfMatch.groupValues[5]
                val format = printfMatch.groupValues[6]
                val sensorDirect = printfMatch.groupValues[7]
                val sensorFmtAgo = printfMatch.groupValues[8]
                val isTimestamp = sensorFmtAgo.isNotEmpty()
                val sensorId = sensorDirect.ifEmpty { sensorFmtAgo }
                val rightAlign = align == "TOP_RIGHT"
                if (sensorId.isNotEmpty()) {
                    elements.add(Element.SensorLabel(x, y, font, color, format, sensorId, rightAlign, isTimestamp))
                }
                continue
            }

            // it.printf(..., local_value) where local_value was assigned through
            // value_or_history(series, id(sensor).state).
            val variablePrintfMatch = Regex(
                """it\.printf\((\d+),\s*(\d+),\s*id\((\w+)\),\s*(\w+),\s*(?:TextAlign::(\w+),\s*)?"([^"]+)",\s*(\w+)\)""",
            ).find(trimmed)
            if (variablePrintfMatch != null) {
                val variable = variablePrintfMatch.groupValues[7]
                val sensorId = valueVariableSensorMap[variable]
                if (sensorId != null) {
                    elements += Element.SensorLabel(
                        x = variablePrintfMatch.groupValues[1].toInt(),
                        y = variablePrintfMatch.groupValues[2].toInt(),
                        fontId = variablePrintfMatch.groupValues[3],
                        colorName = variablePrintfMatch.groupValues[4],
                        format = variablePrintfMatch.groupValues[6],
                        sensorId = sensorId,
                        rightAlign = variablePrintfMatch.groupValues[5] == "TOP_RIGHT",
                    )
                    continue
                }
            }

            // it.printf with icon/static text (no sensor reference)
            // e.g. it.printf(120, 185, id(mdi40), gray, TextAlign::TOP_CENTER, "\U000F01EE");
            val iconPrintfMatch = Regex(
                """it\.printf\((\d+),\s*(\d+),\s*id\((\w+)\),\s*(\w+),\s*(?:TextAlign::(\w+),\s*)?"([^"]+)"\)"""
            ).find(trimmed)
            if (iconPrintfMatch != null) {
                val x = iconPrintfMatch.groupValues[1].toInt()
                val y = iconPrintfMatch.groupValues[2].toInt()
                val font = iconPrintfMatch.groupValues[3]
                val color = iconPrintfMatch.groupValues[4]
                val align = iconPrintfMatch.groupValues[5]
                val text = iconPrintfMatch.groupValues[6]
                // Map known MDI codepoints to available glyphs or text substitutes
                val substitute = mapMdiToSubstitute(text)
                if (substitute != null) {
                    elements.add(Element.StaticLabel(
                        x, y, font, color, substitute,
                        centerAlign = align == "CENTER" || align == "TOP_CENTER"
                    ))
                }
                continue
            }

            // it.print(x, y, id(font), color, [TextAlign::ALIGN,] "text")
            val printMatch = Regex(
                """it\.print\((\d+),\s*(\d+),\s*id\((\w+)\),\s*(\w+),\s*(?:TextAlign::(\w+),\s*)?"([^"]+)"\)"""
            ).find(trimmed)
            if (printMatch != null) {
                val (x, y, font, color, align, text) = printMatch.destructured
                elements.add(Element.StaticLabel(
                    x.toInt(), y.toInt(), font, color, text,
                    rightAlign = align == "TOP_RIGHT",
                    centerAlign = align == "CENTER" || align == "TOP_CENTER"
                ))
                continue
            }

            // it.line(x1, y1, x2, y2, color)
            val lineMatch = Regex(
                """it\.line\((\d+),\s*(\d+),\s*(\d+),\s*(\d+),\s*(\w+)\)"""
            ).find(trimmed)
            if (lineMatch != null) {
                val (x1, y1, x2, y2, color) = lineMatch.destructured
                elements.add(Element.HLine(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt(), color))
                continue
            }

            // Warn about unrecognized it.* calls
            if (trimmed.contains("it.")) {
                if (trimmed.startsWith("//") || trimmed.startsWith("it.fill(")) continue
                if (historyConfig != null && trimmed.contains("it.line(")) continue
                if (trimmed.startsWith("it.draw_pixel_at(") ||
                    trimmed.startsWith("it.get_text_bounds(") ||
                    trimmed.startsWith("it.print(")
                ) {
                    Log.d(TAG, "Ignoring dynamic display call: $trimmed")
                    continue
                }
                val call = Regex("""it\.(\w+)\(""").find(trimmed)?.groupValues?.get(1) ?: "?"
                val msg = "Unsupported display call: it.$call — $trimmed"
                _warnings.add(msg)
                Log.w(TAG, msg)
            }
        }

        return elements
    }

    private fun buildSinglePage(header: String, elements: List<Element>) {
        val headerElements = parseElements(header)
        val allElements = headerElements + elements

        NativeBridge.layoutCreatePage("page_0", 0x000000)
        val handle = NativeBridge.layoutGetPageHandle("page_0")
        renderHistory(handle, 0)
        renderElements(handle, allElements, 0)
        NativeBridge.layoutFinalize("page_0")
    }

    private fun buildPages(header: String, pageBlocks: List<Pair<Int, String>>) {
        val headerElements = parseElements(header)
        val numPages = pageBlocks.size

        // Pass 1: create all pages
        for ((idx, _) in pageBlocks) {
            NativeBridge.layoutCreatePage("page_$idx", 0x000000)
        }

        // Pass 2: populate each page
        for ((i, pair) in pageBlocks.withIndex()) {
            val (idx, block) = pair
            val handle = NativeBridge.layoutGetPageHandle("page_$idx")
            if (handle == 0L) continue

            renderHistory(handle, idx)

            // Render header elements on every page
            renderElements(handle, headerElements, idx)

            // Render page-specific elements
            val pageElements = parseElements(block)
            renderElements(handle, pageElements, idx)

            // Make page clickable → navigate to next page
            NativeBridge.layoutSetClickable(handle)
            val nextIdx = pageBlocks[(i + 1) % numPages].first
            NativeBridge.layoutSetPageNav(handle, "page_$nextIdx")
        }

        NativeBridge.layoutFinalize("page_${pageBlocks.first().first}")
    }

    private fun renderHistory(parentHandle: Long, pageIndex: Int) {
        val config = historyConfig ?: return
        for (series in config.series.filter { it.page == pageIndex }) {
            val displayColor = adjustedHistoryColor(series.color)
            val graph = NativeBridge.layoutCreateLine(parentHandle, displayColor, 2)
            val trendOutline = if (series.trendX != null && series.trendY != null && series.deadband != null) {
                NativeBridge.layoutCreateLine(parentHandle, 0xFFFFFF, 3)
            } else null
            val trendColor = if (trendOutline != null) {
                NativeBridge.layoutCreateLine(parentHandle, displayColor, 1)
            } else null
            historyBindings[series.index] = HistoryBinding(series, graph, trendOutline, trendColor)
        }
    }

    private fun adjustedHistoryColor(color: Int): Int {
        val red = color shr 16 and 0xff
        val green = color shr 8 and 0xff
        val blue = color and 0xff
        return if (blue > red * 2 && blue > green * 2 && blue < 0xcc) {
            red shl 16 or (green shl 8) or 0xcc
        } else {
            color
        }
    }

    fun applyHistoryPayload(payload: ByteArray): Boolean {
        val config = historyConfig ?: return false
        if (config.format.lowercase() != "gmh1") return false
        val values = Gmh1HistoryDecoder.decode(payload, config.seriesCount, config.sampleCount)
        for ((seriesIndex, binding) in historyBindings) {
            val samples = values[seriesIndex]
            val xPoints = mutableListOf<Int>()
            val yPoints = mutableListOf<Int>()
            samples.forEachIndexed { sample, value ->
                if (value.isNaN()) return@forEachIndexed
                val normalized = ((value - binding.series.minimum) /
                    (binding.series.maximum - binding.series.minimum)).coerceIn(0f, 1f)
                xPoints += binding.series.x + sample * (binding.series.width - 1) /
                    (samples.size - 1).coerceAtLeast(1)
                yPoints += binding.series.y + binding.series.height - 1 -
                    (normalized * (binding.series.height - 1)).roundToInt()
            }
            NativeBridge.layoutSetLinePoints(binding.graph, xPoints.toIntArray(), yPoints.toIntArray())
            updateTrend(binding, samples)
        }
        return true
    }

    private fun updateTrend(binding: HistoryBinding, samples: FloatArray) {
        val outline = binding.trendOutline ?: return
        val color = binding.trendColor ?: return
        val trendX = binding.series.trendX ?: return
        val trendY = binding.series.trendY ?: return
        val deadband = binding.series.deadband ?: return
        val current = samples.lastOrNull() ?: Float.NaN
        val reference = samples.getOrNull((samples.size - 4).coerceAtLeast(0)) ?: Float.NaN
        if (current.isNaN() || reference.isNaN()) {
            NativeBridge.layoutSetLinePoints(outline, intArrayOf(), intArrayOf())
            NativeBridge.layoutSetLinePoints(color, intArrayOf(), intArrayOf())
            return
        }
        val direction = when {
            current - reference > deadband -> 1
            current - reference < -deadband -> -1
            else -> 0
        }
        val (xs, ys) = trendPoints(trendX, trendY, direction)
        NativeBridge.layoutSetLinePoints(outline, xs, ys)
        NativeBridge.layoutSetLinePoints(color, xs, ys)
    }

    private fun trendPoints(x: Int, y: Int, direction: Int): Pair<IntArray, IntArray> = when (direction) {
        1 -> intArrayOf(x, x, x - 4, x, x + 4) to intArrayOf(y + 6, y - 6, y - 2, y - 6, y - 2)
        -1 -> intArrayOf(x, x, x - 4, x, x + 4) to intArrayOf(y - 6, y + 6, y + 2, y + 6, y + 2)
        else -> intArrayOf(x - 6, x + 6, x + 2, x + 6, x + 2) to intArrayOf(y, y, y - 4, y, y + 4)
    }

    private fun renderElements(parentHandle: Long, elements: List<Element>, pageIndex: Int) {
        for (el in elements) {
            when (el) {
                is Element.TimeLine -> {
                    val sx = s(el.x)
                    val sy = s(el.y)
                    val fontSize = scaledFontSize(el.fontId)
                    val color = resolveColor(el.colorName)
                    val align = if (el.centerAlign) 2 else 0
                    val xPos = if (el.centerAlign) 0 else sx
                    val h = NativeBridge.layoutCreateLabel(parentHandle, "--:--", color, fontSize, align, xPos, sy)
                    // Each page gets its own time widget ID so all pages update
                    NativeBridge.layoutSetWidgetId(h, "lbl_time_$pageIndex")
                    timeWidgetIds.add("lbl_time_$pageIndex")
                }

                is Element.StaticLabel -> {
                    val sx = s(el.x)
                    val sy = s(el.y)
                    val fontSize = scaledFontSize(el.fontId)
                    val color = resolveColor(el.colorName)
                    if (el.rightAlign) {
                        // RIGHT_MID=8 isn't quite right for TOP_RIGHT positioning
                        // Use TOP_RIGHT=3 with offset from right edge
                        val xOff = sx - s(displayWidth)
                        NativeBridge.layoutCreateLabel(parentHandle, el.text, color, fontSize, 3, xOff, sy)
                    } else if (el.centerAlign) {
                        NativeBridge.layoutCreateLabel(parentHandle, el.text, color, fontSize, 2, 0, sy)
                    } else {
                        NativeBridge.layoutCreateLabel(parentHandle, el.text, color, fontSize, 0, sx, sy)
                    }
                }

                is Element.SensorLabel -> {
                    val sx = s(el.x)
                    val sy = s(el.y)
                    val fontSize = scaledFontSize(el.fontId)
                    val color = resolveColor(el.colorName)
                    val wid = nextWidgetId()

                    val entityId = sensorEntityMap[el.sensorId]

                    val h = if (el.rightAlign) {
                        val xOff = sx - s(displayWidth)
                        NativeBridge.layoutCreateLabel(parentHandle, "--", color, fontSize, 3, xOff, sy)
                    } else {
                        NativeBridge.layoutCreateLabel(parentHandle, "--", color, fontSize, 0, sx, sy)
                    }

                    NativeBridge.layoutSetWidgetId(h, wid)
                    if (entityId != null) {
                        NativeBridge.layoutBindEntityLabel(entityId, wid)
                        // Set format hint from the C printf format (keep %% for C++ snprintf)
                        NativeBridge.layoutSetWidgetFormat(wid, el.format)
                        // Infer type hint
                        val typeHint = if (el.isTimestamp) "timestamp"
                            else inferTypeHint(el.format, el.sensorId)
                        if (typeHint != null) {
                            NativeBridge.layoutSetEntityTypeHint(entityId, typeHint)
                        }
                    } else {
                        _warnings.add("No entity mapping for sensor: ${el.sensorId}")
                        Log.w(TAG, "No entity mapping for sensor: ${el.sensorId}")
                    }
                }

                is Element.HLine -> {
                    val x = s(el.x1)
                    val y = s(el.y1)
                    val w = s(el.x2 - el.x1)
                    val color = resolveColor(el.colorName)
                    // Create a thin rectangle as a line separator
                    NativeBridge.layoutCreateObj(
                        parentHandle, x, y, w, 2,
                        color, 255, 0, 0, 0, 0, 0
                    )
                }
            }
        }
    }

    private fun s(v: Int): Int = (v * scale).toInt()

    private fun scaledFontSize(fontId: String): Int {
        val baseSize = fontSizeMap[fontId] ?: 16
        // Snap to available built-in font sizes: 10,12,14,16,18,20,22,24,28,48
        return when {
            baseSize >= 48 -> 48
            baseSize >= 28 -> 28
            baseSize >= 24 -> 24
            baseSize >= 22 -> 22
            baseSize >= 20 -> 20
            baseSize >= 18 -> 18
            baseSize >= 16 -> 16
            baseSize >= 14 -> 14
            baseSize >= 12 -> 12
            else -> 10
        }
    }

    private fun resolveColor(name: String): Int {
        return colorMap[name] ?: when (name) {
            "white" -> 0xFFFFFF
            "gray" -> 0x969696
            "dim" -> 0x505050
            else -> 0xFFFFFF
        }
    }

    private fun inferTypeHint(format: String, sensorId: String): String? {
        return when {
            format.contains("°C") || format.contains("°") -> "temperature"
            format.contains("%%") || format.contains("%\"") -> "humidity"
            format.contains("hPa") -> "pressure"
            sensorId.contains("temp") -> "temperature"
            sensorId.contains("hum") -> "humidity"
            sensorId.contains("pressure") -> "pressure"
            else -> null
        }
    }

    /** Map MDI unicode escapes to Font Awesome glyphs available in hasper fonts */
    private fun mapMdiToSubstitute(text: String): String? {
        Log.d(TAG, "mapMdiToSubstitute: text='$text' len=${text.length} chars=${text.map { String.format("%04X", it.code) }}")
        // Known MDI → FA mappings
        val mdiMap = mapOf(
            "\\U000F01EE" to "\uF0E0",  // mdi:email → FA envelope
            "\\U000F0590" to "\uF015",  // mdi:home → FA home
            "\\U000F04B9" to "\uF023",  // mdi:lock → FA lock
        )
        for ((mdi, fa) in mdiMap) {
            if (text.contains(mdi)) {
                Log.d(TAG, "Matched MDI $mdi → FA ${fa.map { String.format("%04X", it.code) }}")
                return fa
            }
        }
        // Check for unicode escapes (both \U and raw high codepoints from YAML processing)
        if (text.contains("\\U000") || text.contains("\\u000")) return null
        // If text has non-BMP or PUA chars (YAML may have decoded the escape), skip
        if (text.any { it.code > 0xE000 }) return null
        return text
    }

    private fun nextWidgetId(): String = "dlp_${widgetCounter++}"

    /** Push realistic demo values for all mapped sensors so pages look populated */
    fun pushDemoData() {
        if (sensorEntityMap.isEmpty()) return
        Log.i(TAG, "Pushing demo data for ${sensorEntityMap.size} entities")
        for ((_, entityId) in sensorEntityMap) {
            val value = generateDemoValue(entityId)
            NativeBridge.updateEntityState(entityId, value)
        }
    }

    private fun generateDemoValue(entityId: String): String {
        val id = entityId.lowercase()
        return when {
            id.contains("temperature") || id.contains("_temp") -> "21.${(3..8).random()}"
            id.contains("humidity") -> "${(38..65).random()}"
            id.contains("pressure") -> "1013.${(0..9).random()}"
            id.contains("power") || id.contains("watt") -> "${(50..2500).random()}"
            id.contains("energy") || id.contains("kwh") -> "${(1..150).random()}.${(0..9).random()}"
            id.contains("battery") -> "${(40..100).random()}"
            id.contains("illumin") || id.contains("lux") -> "${(50..500).random()}"
            id.contains("last_changed") || id.contains("timestamp") ->
                "${System.currentTimeMillis() / 1000 - (60..7200).random()}"
            id.startsWith("binary_sensor.") -> listOf("on", "off").random()
            else -> "${(15..25).random()}.${(0..9).random()}"
        }
    }
}
