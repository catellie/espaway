package se.petersson.hasper

import android.util.Log
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class YamlLayoutParser {

    companion object {
        private const val TAG = "ESPAway-YAML"

        // LVGL align values (match lv_align_t enum)
        private val ALIGN_MAP = mapOf(
            "DEFAULT" to 0, "TOP_LEFT" to 1, "TOP_MID" to 2, "TOP_RIGHT" to 3,
            "BOTTOM_LEFT" to 4, "BOTTOM_MID" to 5, "BOTTOM_RIGHT" to 6,
            "LEFT_MID" to 7, "RIGHT_MID" to 8, "CENTER" to 9
        )

        // LVGL flex flow values (bit flags: _LV_FLEX_COLUMN=1, _LV_FLEX_WRAP=4, _LV_FLEX_REVERSE=8)
        private val FLEX_FLOW_MAP = mapOf(
            "ROW" to 0, "COLUMN" to 1, "ROW_WRAP" to 4, "ROW_REVERSE" to 8,
            "ROW_WRAP_REVERSE" to 12, "COLUMN_WRAP" to 5, "COLUMN_REVERSE" to 9,
            "COLUMN_WRAP_REVERSE" to 13
        )
    }

    // Maps ESPHome internal sensor ID → HA entity_id
    private val sensorEntityMap = mutableMapOf<String, String>()

    // Font name → size mapping extracted from font: section
    private val fontSizeMap = mutableMapOf<String, Int>()
    // Default text font size (derived from first non-icon font in font: section, or 14)
    private var defaultFontSize = 14

    // Maps widget ID → list of entity_ids (for label text bindings, supports multi-entity)
    private val widgetEntityBindings = mutableMapOf<String, MutableList<String>>()

    // Maps icon widget ID → list of entity_ids (for icon color bindings)
    private val iconEntityBindings = mutableMapOf<String, MutableList<String>>()

    // Maps dot widget ID → list of entity_ids (for media/presence dot bindings)
    private val dotEntityBindings = mutableMapOf<String, MutableList<String>>()

    // Maps widget ID → format string extracted from lambda (e.g. "%.1f°", "Lucka: %s")
    private val widgetFormatHints = mutableMapOf<String, String>()

    // Style definitions from YAML
    private val styleDefinitions = mutableMapOf<String, Map<*, *>>()

    // Widget IDs that should auto-show when entity state arrives
    // (referenced by lvgl.widget.show in sensor on_value sections)
    private val autoShowWidgetIds = mutableSetOf<String>()

    // Track objects with hidden: true so we can hide non-bound ones after parsing
    private val hiddenHandles = mutableListOf<Long>()

    // Clock/time widget IDs detected during parsing
    private val _timeWidgetIds = mutableListOf<String>()
    val timeWidgetIds: List<String> get() = _timeWidgetIds

    // When true, force all obj containers to transparent background
    private var forceTransparentObjs = false

    // Warnings for unparsed or partially parsed lambdas
    private val _warnings = mutableListOf<String>()

    // ESPAway config parsed from YAML comment block (# hasper: ...)
    private val _hasperConfig = mutableMapOf<String, Any>()
    val hasperConfig: Map<String, Any> get() = _hasperConfig

    /** Get a config string from hasper config (dot-separated path, e.g. "display_strings.unavailable") */
    fun configString(path: String, default: String = ""): String {
        val parts = path.split(".")
        var current: Any? = _hasperConfig
        for (part in parts) {
            current = (current as? Map<*, *>)?.get(part) ?: return default
        }
        return current?.toString() ?: default
    }

    /** Get a config map section (e.g. "light_dialog") */
    fun configMap(section: String): Map<String, String> {
        val map = _hasperConfig[section] as? Map<*, *> ?: return emptyMap()
        return map.entries.associate { (k, v) -> k.toString() to v.toString() }
    }

    fun parse(yamlContent: String): List<String> {
        // Parse ESPAway config from YAML comment block (before any other processing)
        extractHasperConfig(yamlContent)

        // Apply locale overrides to substitutions before resolving
        val localized = applyLocaleOverrides(yamlContent)
        applySemanticSubstitutions(localized)

        val semanticResult = HasperSchemaV2Parser.parse(_hasperConfig)
        _warnings.addAll(semanticResult.warnings)

        // Preprocess: resolve ESPHome substitutions
        val resolved = resolveSubstitutions(localized)

        // Extract font definitions before stripping (font: section has id/size pairs)
        extractFontDefinitions(resolved)

        val cleaned = stripNonUiSections(resolved)
            .replace(Regex("!lambda\\s+"), "")
            .replace(Regex("!secret\\s+"), "")
            .replace(Regex("!include\\s+"), "")

        val options = LoaderOptions()
        val yaml = Yaml(SafeConstructor(options))
        val root: Map<String, Any>
        try {
            root = yaml.load(cleaned) as? Map<String, Any> ?: run {
                Log.e(TAG, "YAML root is not a map")
                return _warnings
            }
        } catch (e: Exception) {
            Log.e(TAG, "YAML parse error: ${e.message}")
            _warnings.add("YAML parse error: ${e.message}")
            return _warnings
        }

        // Extract sensor → entity_id mappings
        extractSensorMappings(root)

        // Extract style definitions
        extractStyles(root)

        val forceYamlRenderer = _hasperConfig["layout_source"]?.toString() == "yaml"
        if (!forceYamlRenderer) semanticResult.schema?.let { schema ->
            pushConfigToNative()
            _allEntityIds.clear()
            val visualSpec = YamlVisualSpec.from(root, fontSizeMap)
            _allEntityIds.addAll(SemanticLayoutRenderer().render(schema, visualSpec))
            Log.i(TAG, "YAML-guided semantic layout loaded: ${schema.rooms.size} rooms, ${_allEntityIds.size} entities")
            return _warnings
        }

        // Extract entity → widget bindings from interval section
        extractIntervalBindings(root)

        // Process LVGL pages
        val lvgl = asMap(root["lvgl"]) ?: run {
            Log.e(TAG, "No lvgl section found")
            _warnings.add("No lvgl section found")
            return _warnings
        }

        val pages = asList(lvgl["pages"]) ?: run {
            Log.e(TAG, "No pages found in lvgl section")
            _warnings.add("No pages found in lvgl section")
            return _warnings
        }

        // Pass 1: Create all pages (empty)
        var firstPageId: String? = null
        for (page in pages) {
            val pageMap = asMap(page) ?: continue
            val id = pageMap["id"]?.toString() ?: continue
            val skip = pageMap["skip"] == true || pageMap["skip"]?.toString() == "true"
            if (firstPageId == null && !skip) firstPageId = id
            val bgColor = parseColor(pageMap["bg_color"])
            NativeBridge.layoutCreatePage(id, bgColor)
            if (skip) NativeBridge.layoutSetPageSkip(id)
        }

        // Pass 2: Populate pages with widgets
        Log.i(TAG, "Pass 2: populating ${pages.size} pages with widgets")
        for (page in pages) {
            val pageMap = asMap(page) ?: continue
            val id = pageMap["id"]?.toString() ?: continue
            val parentHandle = NativeBridge.layoutGetPageHandle(id)
            if (parentHandle == 0L) {
                Log.w(TAG, "Page handle is 0 for $id — skipping")
                continue
            }

            // Apply layout properties to the page itself (grid, flex, padding)
            applyPageLayout(parentHandle, pageMap)

            val widgets = asList(pageMap["widgets"])
            if (widgets == null) {
                Log.d(TAG, "No widgets for page $id")
                continue
            }
            try {
                for (widget in widgets) {
                    processWidget(parentHandle, widget)
                }
                Log.d(TAG, "Page $id: ${widgets.size} top-level widgets processed")
            } catch (e: Exception) {
                Log.e(TAG, "Error processing page $id: ${e.message}", e)
            }
        }

        // Pass 2b: Process top_layer widgets (float above all pages).
        // Widgets whose id is listed in _hasper.skip_top_layer_ids are skipped —
        // used for ESP-only overlays like connection indicators.
        val topLayerMap = asMap(lvgl["top_layer"])
        if (topLayerMap != null) {
            val topLayerWidgets = asList(topLayerMap["widgets"])
            if (topLayerWidgets != null) {
                val skipIds = (_hasperConfig["skip_top_layer_ids"] as? List<*>)
                    ?.mapNotNull { it?.toString() }
                    ?.toSet()
                    ?: emptySet()
                val topHandle = NativeBridge.layoutGetTopLayer()
                if (topHandle != 0L) {
                    var count = 0
                    forceTransparentObjs = true
                    for (widget in topLayerWidgets) {
                        try {
                            if (skipIds.isNotEmpty() && topLayerWidgetId(widget) in skipIds) continue
                            processWidget(topHandle, widget)
                            count++
                        } catch (e: Exception) {
                            Log.e(TAG, "Error processing top_layer widget: ${e.message}", e)
                        }
                    }
                    forceTransparentObjs = false
                    if (count > 0) Log.i(TAG, "Processed $count top_layer widgets")
                }
            }
        }

        // Pass 3: Register entity bindings
        registerEntityBindings()

        // Mark widgets eligible for auto-show (referenced by lvgl.widget.show in on_value)
        for (wid in autoShowWidgetIds) {
            NativeBridge.layoutMarkAutoShow(wid)
        }
        Log.i(TAG, "Auto-show widgets: ${autoShowWidgetIds.size}")

        // Finalize — use first page as home
        val homePageId = firstPageId ?: "page_home"
        NativeBridge.layoutFinalize(homePageId)
        Log.i(TAG, "Layout loaded: ${pages.size} pages, ${widgetEntityBindings.size} entity bindings, ${_warnings.size} warnings")

        // Collect all unique entity IDs for demo data
        _allEntityIds.clear()
        for (entityIds in widgetEntityBindings.values) _allEntityIds.addAll(entityIds)
        for (entityIds in iconEntityBindings.values) _allEntityIds.addAll(entityIds)
        for (entityIds in dotEntityBindings.values) _allEntityIds.addAll(entityIds)

        return _warnings
    }

    private fun applySemanticSubstitutions(yaml: String) {
        val substitutions = mutableMapOf<String, String>()
        var inSubstitutions = false
        for (line in yaml.lineSequence()) {
            if (!inSubstitutions) {
                if (line.trim() == "substitutions:") inSubstitutions = true
                continue
            }
            if (line.isNotBlank() && !line.first().isWhitespace()) break
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || ':' !in trimmed) continue
            val key = trimmed.substringBefore(':').trim()
            val value = trimmed.substringAfter(':').trim().removeSurrounding("\"").removeSurrounding("'")
            substitutions[key] = value
        }

        fun localizedMap(section: String, keys: Map<String, String>) {
            val existing = (_hasperConfig[section] as? Map<*, *>)
                ?.entries
                ?.associate { it.key.toString() to it.value.toString() }
                ?.toMutableMap()
                ?: mutableMapOf()
            keys.forEach { (name, substitution) ->
                substitutions[substitution]?.let { existing[name] = it }
            }
            _hasperConfig[section] = existing
        }

        localizedMap(
            "section_names",
            mapOf(
                "upstairs" to "str_upstairs",
                "ground_floor" to "str_ground_floor",
                "basement" to "str_basement",
                "outside" to "str_outside",
            ),
        )
        localizedMap(
            "room_names",
            mapOf(
                "bedroom" to "str_bedroom",
                "bathroom" to "str_bathroom",
                "hall" to "str_hall",
                "guestroom" to "str_guestroom",
                "office" to "str_office",
                "kitchen" to "str_kitchen",
                "foyer" to "str_foyer",
                "guest_wc" to "str_guest_wc",
                "entrance" to "str_entrance",
                "living" to "str_living",
                "cinema" to "str_cinema",
                "laundry" to "str_laundry",
                "hobby" to "str_hobby",
                "altan" to "str_altan",
                "garage" to "str_garage",
            ),
        )

        val controls = (_hasperConfig["control_names"] as? Map<*, *>)
            ?.keys
            ?.associate { key -> key.toString() to "str_${key.toString()}" }
            .orEmpty() + mapOf(
                "fridge_door" to "str_door",
                "postbox_status" to "str_postbox",
            )
        localizedMap("control_names", controls)

        val displayStrings = (_hasperConfig["display_strings"] as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value.toString() }
            ?.toMutableMap()
            ?: mutableMapOf()
        substitutions["str_home"]?.let { displayStrings["home"] = it }
        substitutions["str_menu"]?.let { displayStrings["menu"] = it }
        substitutions["str_lights"]?.let { displayStrings["lights"] = it }
        substitutions["str_climate"]?.let { displayStrings["climate"] = it }
        substitutions["str_media"]?.let { displayStrings["media"] = it }
        substitutions["str_security"]?.let { displayStrings["security"] = it }
        substitutions["str_energy"]?.let { displayStrings["energy"] = it }
        substitutions["str_postbox"]?.let { displayStrings["postbox"] = it }
        substitutions["str_alarm"]?.let { displayStrings["alarm"] = it }
        substitutions["str_heating"]?.let { displayStrings["heating"] = it }
        substitutions["str_power"]?.let { displayStrings["power"] = it }
        substitutions["str_average"]?.let { displayStrings["average"] = it }
        substitutions["str_maximum"]?.let { displayStrings["maximum"] = it }
        substitutions["str_price"]?.let { displayStrings["price"] = it }
        substitutions["str_cost"]?.let { displayStrings["cost"] = it }
        substitutions["str_month"]?.let { displayStrings["month"] = it }
        substitutions["str_hour"]?.let { displayStrings["hour"] = it }
        substitutions["str_consumption"]?.let { displayStrings["consumption"] = it }
        substitutions["str_phases"]?.let { displayStrings["phases"] = it }
        substitutions["str_flap"]?.let { displayStrings["flap"] = it }
        substitutions["str_door"]?.let { displayStrings["door"] = it }
        substitutions["str_scenes"]?.let { displayStrings["scenes"] = it }
        substitutions["str_open"]?.let { displayStrings["door_open"] = it }
        substitutions["str_closed"]?.let { displayStrings["door_closed"] = it }
        substitutions["str_clear"]?.let { displayStrings["smoke_ok"] = it }
        substitutions["str_alarm"]?.let { displayStrings["smoke_alarm"] = it }
        substitutions["str_fan_light"]?.let { displayStrings["fan_light"] = it }
        substitutions["str_fan_humidity"]?.let { displayStrings["fan_humidity"] = it }
        substitutions["str_fan_boost"]?.let { displayStrings["fan_boost"] = it }
        substitutions["str_armed"]?.let { displayStrings["alarm_armed"] = it }
        substitutions["str_off"]?.let {
            displayStrings["alarm_disarmed"] = it
            displayStrings["off"] = it.lowercase()
            displayStrings["media_off"] = it
            displayStrings["climate_off"] = it
        }
        substitutions["str_idle"]?.let { displayStrings["idle"] = it.lowercase() }
        substitutions["str_playing"]?.let { displayStrings["playing"] = it.lowercase() }
        substitutions["str_no_media"]?.let { displayStrings["nothing_playing"] = it }
        _hasperConfig["display_strings"] = displayStrings
    }

    /** All entity IDs referenced by this layout (available after parse()) */
    val allEntityIds: Set<String> get() = _allEntityIds
    private val _allEntityIds = mutableSetOf<String>()

    /** Push demo/placeholder values for all bound entities so pages look populated */
    fun pushDemoData() {
        if (_allEntityIds.isEmpty()) return
        Log.i(TAG, "Pushing demo data for ${_allEntityIds.size} entities")
        for (entityId in _allEntityIds) {
            val value = generateDemoValue(entityId)
            NativeBridge.updateEntityState(entityId, value)
        }
    }

    private fun generateDemoValue(entityId: String): String {
        val id = entityId.lowercase()
        val seed = (id.hashCode().toLong() and 0x7fffffff).toInt()
        fun sample(min: Int, max: Int) = min + seed % (max - min + 1)
        return when {
            id.contains("postladans_lucka") -> java.time.Instant.now().minus(5, java.time.temporal.ChronoUnit.DAYS).toString()
            id.contains("postladans_dorr") -> java.time.Instant.now().minus(9, java.time.temporal.ChronoUnit.HOURS).toString()
            id.startsWith("input_datetime.") -> java.time.Instant.now().minus(8, java.time.temporal.ChronoUnit.HOURS).toString()
            id.contains("kvarterets_senaste_dackhandelser") -> "22:11 Hyundai-V 241 kPa\n21:31 Toyota 234 kPa\n20:47 Abarth-124 346 kPa\n19:54 Hyundai-V 245 kPa\n18:38 Toyota 231 kPa\n17:46 Renault 238 kPa\n16:29 Schrader 242 kPa\n15:17 Ford 236 kPa\n14:08 BMW 247 kPa\n13:42 Volvo 239 kPa"
            id.contains("kvarterets_senaste_dack") -> "Toyota · 234 kPa"
            id.contains("kvarterets_dack_senaste_timmen") -> "2"
            id.endsWith("_side") -> "4"
            id.startsWith("select.") -> "4"
            // Climate / temperature
            id.contains("temperature") || id.contains("_temp") -> "21.${sample(3, 8)}"
            id.contains("humidity") -> "${sample(38, 65)}"
            id.contains("climate.") -> "22.${sample(0, 9)}"  // climate sensors report temperature
            // Lights
            id.startsWith("light.") -> if (seed % 2 == 0) "on" else "off"
            // Switches
            id.startsWith("switch.") -> if (seed % 2 == 0) "on" else "off"
            // Media players
            id.startsWith("media_player.") -> listOf("playing", "idle", "paused")[seed % 3]
            // Binary sensors (doors, motion, presence)
            id.contains("door") || id.contains("lock") -> "off"
            id.contains("motion") || id.contains("presence") || id.contains("occupancy") -> "off"
            id.startsWith("binary_sensor.") -> "off"
            // Alarm
            id.contains("alarm") -> "disarmed"
            // Energy / power
            id.contains("power") || id.contains("watt") -> "${sample(50, 2500)}"
            id.contains("energy") || id.contains("kwh") -> "${sample(1, 150)}.${sample(0, 9)}"
            id.contains("cost") -> "${sample(0, 50)}.${sample(10, 99)}"
            // Air quality
            id.contains("pm2") || id.contains("pm25") -> "${sample(3, 35)}"
            id.contains("air_quality") || id.contains("aqi") -> "${sample(20, 80)}"
            // Fan / RPM
            id.contains("fan") || id.contains("rpm") -> "${sample(800, 2200)}"
            // Sensors with units
            id.startsWith("sensor.") -> when {
                id.contains("now_playing") || id.contains("media") -> "Bohemian Rhapsody - Queen"
                id.contains("battery") -> "${sample(40, 100)}"
                id.contains("illumin") || id.contains("lux") -> "${sample(50, 500)}"
                id.contains("pressure") -> "1013.${sample(0, 9)}"
                else -> "${sample(15, 25)}.${sample(0, 9)}"
            }
            // Default
            else -> "on"
        }
    }

    /** Strip top-level YAML sections that are ESPHome compile-time only and may
     *  contain values that break the YAML parser after substitution expansion. */
    /** Extract font id→size mappings from font: section before it gets stripped */
    /**
     * Extract ESPAway config from YAML comment block.
     * Scans for lines starting with "# hasper:" and reads indented comment lines
     * until a non-comment line or un-indented comment. Strips "# " prefix and
     * parses the result as YAML.
     */
    private fun extractHasperConfig(rawYaml: String) {
        val lines = rawYaml.lines()
        val startIdx = lines.indexOfFirst { it.trimStart() == "# hasper:" }
        if (startIdx < 0) return

        val configLines = mutableListOf<String>()
        // Start from the line after "# hasper:" (the children)
        for (i in (startIdx + 1) until lines.size) {
            val line = lines[i]
            // Stop at end marker or non-comment line
            if (line.trimStart().startsWith("# --- End Hasper") || line.trimStart().startsWith("# ---")) break
            if (!line.trimStart().startsWith("#")) break
            // Strip leading "# " (exactly "# " with space) to get YAML content
            val stripped = line.trimStart().removePrefix("#").let {
                if (it.startsWith(" ")) it.substring(1) else it
            }
            configLines.add(stripped)
        }

        if (configLines.isEmpty()) return

        try {
            val configYaml = configLines.joinToString("\n")
            val options = LoaderOptions()
            val yaml = Yaml(SafeConstructor(options))
            val parsed = yaml.load<Any>(configYaml)
            if (parsed is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                _hasperConfig.putAll(parsed as Map<String, Any>)
                Log.i(TAG, "ESPAway config loaded: ${_hasperConfig.keys}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse ESPAway config: ${e.message}")
            _warnings.add("ESPAway config parse error: ${e.message}")
        }

        // Pass config to native side
        pushConfigToNative()
    }

    /** Push parsed ESPAway config to native C++ via NativeBridge */
    private fun pushConfigToNative() {
        // Display strings
        val strings = _hasperConfig["display_strings"] as? Map<*, *>
        if (strings != null) {
            for ((key, value) in strings) {
                // YAML parses bare 'off'/'on'/'yes'/'no' as booleans — convert back
                val k = when (key) {
                    is Boolean -> if (key) "on" else "off"
                    else -> key.toString()
                }
                NativeBridge.layoutSetConfigString("ds.$k", value.toString())
            }
            Log.d(TAG, "Pushed ${strings.size} display strings to native")
        }

        // Light dialog strings
        val lightDialog = _hasperConfig["light_dialog"] as? Map<*, *>
        if (lightDialog != null) {
            for ((key, value) in lightDialog) {
                NativeBridge.layoutSetConfigString("ld.$key", value.toString())
            }
        }

        // Postbox labels and icons
        val postboxLabels = _hasperConfig["postbox_labels"] as? Map<*, *>
        if (postboxLabels != null) {
            for ((key, value) in postboxLabels) {
                NativeBridge.layoutSetConfigString("pb.$key", value.toString())
            }
        }
        val postboxIcons = _hasperConfig["postbox_icons"] as? Map<*, *>
        if (postboxIcons != null) {
            for ((key, value) in postboxIcons) {
                NativeBridge.layoutSetConfigString("pi.$key", value.toString())
            }
        }

        // Summary sensors
        val sensors = _hasperConfig["summary_sensors"] as? Map<*, *>
        if (sensors != null) {
            for ((key, value) in sensors) {
                NativeBridge.layoutSetConfigString("ss.$key", value.toString())
            }
        }

        // Integer config: truncation limits, total_lights
        val truncation = _hasperConfig["truncation"] as? Map<*, *>
        if (truncation != null) {
            for ((key, value) in truncation) {
                NativeBridge.layoutSetConfigString("trunc.$key", value.toString())
            }
        }
        val totalLights = _hasperConfig["total_lights"]
        if (totalLights != null) {
            NativeBridge.layoutSetConfigString("total_lights", totalLights.toString())
        }

        // Media priority and skip targets (string arrays)
        val mediaPriority = _hasperConfig["media_priority"] as? List<*>
        if (mediaPriority != null) {
            NativeBridge.layoutSetConfigStringList("media_priority",
                mediaPriority.map { it.toString() }.toTypedArray())
        }
        val skipTargets = _hasperConfig["skip_targets"] as? List<*>
        if (skipTargets != null) {
            NativeBridge.layoutSetConfigStringList("skip_targets",
                skipTargets.map { it.toString() }.toTypedArray())
        }
        val climateSensors = _hasperConfig["climate_sensors"] as? List<*>
        if (climateSensors != null) {
            NativeBridge.layoutSetConfigStringList("climate_sensors",
                climateSensors.map { it.toString() }.toTypedArray())
        }

        // Cube mapping
        val cubeMapping = _hasperConfig["cube_mapping"] as? Map<*, *>
        if (cubeMapping != null) {
            for ((side, mapping) in cubeMapping) {
                val sideNum = side.toString().toIntOrNull() ?: continue
                val m = mapping as? Map<*, *> ?: continue
                val room = m["room"]?.toString() ?: continue
                val page = m["page"]?.toString() ?: continue
                NativeBridge.layoutSetCubeMapping(sideNum, room, page)
            }
            Log.d(TAG, "Pushed ${cubeMapping.size} cube mappings to native")
        }
    }

    private fun extractFontDefinitions(yaml: String) {
        val lines = yaml.lines()
        val fontStart = lines.indexOfFirst { it.trimStart() == "font:" || it.trimStart().startsWith("font:") }
        if (fontStart < 0) return
        var currentId: String? = null
        var currentSize: Int? = null
        var isIcon = false
        for (i in (fontStart + 1) until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("#")) break
            val trimmed = line.trim()
            if (trimmed.startsWith("- ")) {
                // Save previous font
                if (currentId != null && currentSize != null) {
                    fontSizeMap[currentId] = if (isIcon) -currentSize else currentSize
                }
                currentId = null; currentSize = null; isIcon = false
                // The first field may be on the same line as "- "
                val rest = trimmed.removePrefix("- ").trim()
                if (rest.startsWith("file:")) {
                    val file = rest.substringAfter("file:").trim().lowercase()
                    if (file.contains("icon") || file.contains("mdi") || file.contains("materialdesign")) {
                        isIcon = true
                    }
                }
            }
            if (trimmed.startsWith("id:")) {
                currentId = trimmed.substringAfter("id:").trim()
            } else if (trimmed.startsWith("size:")) {
                currentSize = trimmed.substringAfter("size:").trim().toIntOrNull()
            } else if (trimmed.startsWith("file:")) {
                val file = trimmed.substringAfter("file:").trim().lowercase()
                if (file.contains("icon") || file.contains("mdi") || file.contains("materialdesign")) {
                    isIcon = true
                }
            }
        }
        // Save last font
        if (currentId != null && currentSize != null) {
            fontSizeMap[currentId] = if (isIcon) -currentSize else currentSize
        }
        // Set default font size from first non-icon text font
        val firstTextFont = fontSizeMap.values.firstOrNull { it > 0 }
        if (firstTextFont != null) defaultFontSize = firstTextFont
        Log.i(TAG, "Extracted ${fontSizeMap.size} font definitions: $fontSizeMap (default=$defaultFontSize)")
    }

    private fun stripNonUiSections(yaml: String): String {
        val skip = setOf("font", "image", "animation", "audio", "i2s_audio",
            "speaker", "microphone", "voice_assistant", "media_player",
            "esp32", "esphome", "wifi", "ota", "api", "logger", "web_server",
            "ethernet", "captive_portal", "external_components", "packages",
            "display", "spi", "i2c", "uart", "output", "light", "power_supply")
        val lines = yaml.lines()
        val result = StringBuilder()
        var skipping = false
        for (line in lines) {
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("#")) {
                val key = line.substringBefore(':').trim()
                skipping = key in skip
            }
            if (!skipping) result.appendLine(line)
        }
        return result.toString()
    }

    /**
     * Apply locale overrides from hasper config.
     * 1. Overrides substitution values in the YAML (for ${str_*} resolution)
     * 2. Deep-merges nested config sections (display_strings, light_dialog,
     *    postbox_labels) into _hasperConfig so native/Kotlin consumers get
     *    the localized versions.
     */
    private fun applyLocaleOverrides(yaml: String): String {
        val localeMap = _hasperConfig["locale"] as? Map<*, *> ?: return yaml
        val lang = _hasperConfig["language"]?.toString()?.takeIf { it.isNotBlank() }
            ?: java.util.Locale.getDefault().language
        val overrides = localeMap[lang] as? Map<*, *>
        if (overrides == null) {
            Log.d(TAG, "No locale overrides for '$lang'")
            return yaml
        }
        Log.i(TAG, "Applying locale overrides for '$lang'")

        // Deep-merge nested config sections into _hasperConfig
        var configMerges = 0
        for ((key, value) in overrides) {
            if (value is Map<*, *>) {
                val existing = _hasperConfig[key.toString()]
                if (existing is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    val merged = (existing as Map<String, Any>).toMutableMap()
                    for ((k, v) in value) {
                        merged[k.toString()] = v as Any
                    }
                    _hasperConfig[key.toString()] = merged
                } else {
                    @Suppress("UNCHECKED_CAST")
                    _hasperConfig[key.toString()] = value as Any
                }
                configMerges++
            }
        }
        if (configMerges > 0) {
            Log.i(TAG, "Merged $configMerges config sections from locale '$lang'")
        }

        // Override substitution values in the YAML text
        val subsOverrides = overrides.filter { it.value !is Map<*, *> }
        if (subsOverrides.isEmpty()) return yaml

        Log.i(TAG, "Applying ${subsOverrides.size} substitution overrides for '$lang'")
        val lines = yaml.lines().toMutableList()
        val subsStart = lines.indexOfFirst { it.trimStart().startsWith("substitutions:") }
        if (subsStart < 0) return yaml

        for (i in (subsStart + 1) until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("#")) break
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains(':')) continue
            val key = trimmed.substringBefore(':').trim()
            val override = subsOverrides[key]?.toString() ?: continue
            val indent = line.substring(0, line.indexOf(key))
            lines[i] = "$indent$key: \"$override\""
        }
        return lines.joinToString("\n")
    }

    private fun resolveSubstitutions(yaml: String): String {
        // Extract substitutions: block — collect all indented lines (including blanks/comments)
        // until a non-indented, non-blank line is found
        val lines = yaml.lines()
        val subsStart = lines.indexOfFirst { it.trimStart().startsWith("substitutions:") }
        if (subsStart < 0) return yaml

        val subsMap = mutableMapOf<String, String>()
        for (i in (subsStart + 1) until lines.size) {
            val line = lines[i]
            // Stop at next top-level key (non-indented, non-blank, non-comment)
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("#")) break
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains(':')) continue
            val key = trimmed.substringBefore(':').trim()
            var value = trimmed.substringAfter(':').trim()
            // Strip inline comments
            val commentIdx = value.indexOf(" #")
            if (commentIdx >= 0) value = value.substring(0, commentIdx).trim()
            // Strip quotes and resolve YAML escape sequences in double-quoted strings
            if (value.startsWith("\"") && value.endsWith("\"")) {
                value = resolveYamlEscapes(value.substring(1, value.length - 1))
            } else if (value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length - 1)
            }
            if (key.isNotEmpty()) subsMap[key] = value
        }
        if (subsMap.isEmpty()) return yaml
        Log.i(TAG, "Resolved ${subsMap.size} substitutions")
        var result = yaml
        // Sort keys by length descending to avoid partial matches (e.g. $light before $lights)
        val sortedKeys = subsMap.keys.sortedByDescending { it.length }
        for (key in sortedKeys) {
            val value = subsMap[key]!!
            result = result.replace("\${$key}", value)
            // Also handle bare $key (without braces) — match only when not followed by more word chars
            result = result.replace(Regex("\\$$key(?!\\w)"), value)
        }
        return result
    }

    /** Resolve YAML double-quoted escape sequences (\uXXXX, \UXXXXXXXX, \n, \t, \\, etc.) */
    private fun resolveYamlEscapes(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'U' -> { // \UXXXXXXXX — 8-digit Unicode
                        if (i + 10 <= s.length) {
                            val hex = s.substring(i + 2, i + 10)
                            val cp = hex.toIntOrNull(16)
                            if (cp != null) { sb.appendCodePoint(cp); i += 10; continue }
                        }
                        sb.append(s[i]); i++
                    }
                    'u' -> { // \uXXXX — 4-digit Unicode
                        if (i + 6 <= s.length) {
                            val hex = s.substring(i + 2, i + 6)
                            val cp = hex.toIntOrNull(16)
                            if (cp != null) { sb.appendCodePoint(cp); i += 6; continue }
                        }
                        sb.append(s[i]); i++
                    }
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    else -> { sb.append(s[i]); i++ }
                }
            } else {
                sb.append(s[i]); i++
            }
        }
        return sb.toString()
    }

    private fun extractSensorMappings(root: Map<String, Any>) {
        // sensor: section
        extractSensorList(asList(root["sensor"]))
        // text_sensor: section
        extractSensorList(asList(root["text_sensor"]))
        // binary_sensor: section
        extractSensorList(asList(root["binary_sensor"]))
        Log.d(TAG, "Extracted ${sensorEntityMap.size} sensor mappings")
    }

    private fun extractSensorList(sensors: List<*>?) {
        sensors ?: return
        for (sensor in sensors) {
            val m = asMap(sensor) ?: continue
            val platform = m["platform"]?.toString()
            if (platform != "homeassistant") continue
            val id = m["id"]?.toString() ?: continue
            val entityId = m["entity_id"]?.toString() ?: continue
            sensorEntityMap[id] = entityId

            // Infer type from sensor ID prefix and pass hint to C++
            val typeHint = when {
                // Specific overrides must come before generic st_ prefix
                id == "st_senaste_borstning" -> "timestamp"
                id == "st_toothbrush" -> "toothbrush"
                id == "st_bad_state" || id == "st_toa_state" -> "pax_state"
                id == "alarm_state" -> "alarm"
                id.startsWith("temp_") -> "temperature"
                id.startsWith("hum_") -> "humidity"
                id.startsWith("pr_") -> "presence"
                id.startsWith("ls_") -> "light"
                id.startsWith("door_") -> "door"
                id.startsWith("st_motion_") -> "motion"
                id.startsWith("st_entredorr") || id.startsWith("st_kallardorr") || id.startsWith("st_fridge_door") -> "door"
                id.startsWith("cl_") -> "climate"
                id.startsWith("st_") -> if (entityId.startsWith("light.")) "light" else "switch"
                id.startsWith("rpm_") -> "rpm"
                id.startsWith("smoke_") -> "smoke"
                id.startsWith("mp_") -> "media_player"
                id.startsWith("power_") -> "power"
                id.startsWith("energy_current_") -> "phase_current"
                id.startsWith("energy_") || id.startsWith("cost_") -> "energy"
                id.startsWith("aqi_") || id.startsWith("pm25_") -> "air_quality"
                id.startsWith("postladan_") -> "timestamp"
                else -> null
            }
            if (typeHint != null) {
                NativeBridge.layoutSetEntityTypeHint(entityId, typeHint)
            }

            // Extract widget bindings from on_value: → then: → lvgl.label.update:
            extractSensorOnValueBindings(m, entityId)
        }
    }

    /** Parse on_value: handlers in sensor definitions to find lvgl.label.update bindings */
    private fun extractSensorOnValueBindings(sensorMap: Map<*, *>, entityId: String) {
        val onValue = sensorMap["on_value"] ?: return
        val thenItems = when {
            asMap(onValue) != null -> asList(asMap(onValue)!!["then"])
            asList(onValue) != null -> {
                // on_value can be a list of action maps, each with optional "then:"
                val all = mutableListOf<Any?>()
                for (item in asList(onValue)!!) {
                    val m = asMap(item)
                    if (m != null) {
                        val inner = asList(m["then"])
                        if (inner != null) all.addAll(inner)
                        else all.add(item)
                    }
                }
                all
            }
            else -> null
        } ?: return

        for (action in thenItems) {
            val actionMap = asMap(action) ?: continue
            // Track widgets shown via on_value (these should auto-show on entity state)
            val showId = actionMap["lvgl.widget.show"]?.toString()
            if (showId != null) autoShowWidgetIds.add(showId)
            val update = actionMap["lvgl.label.update"]
            if (update != null) {
                val m = asMap(update) ?: continue
                val widgetId = m["id"]?.toString() ?: continue
                val entities = widgetEntityBindings.getOrPut(widgetId) { mutableListOf() }
                if (entityId !in entities) {
                    entities.add(entityId)
                    Log.d(TAG, "  Sensor on_value binding: $widgetId → $entityId")
                }
                // Extract format hint from lambda text
                val text = m["text"]?.toString()
                if (text != null && widgetId !in widgetFormatHints) {
                    // Match str_sprintf("FORMAT", ...) or sprintf(buf, "FORMAT", ...)
                    val fmtMatch = Regex("""(?:str_)?sprintf\((?:buf,\s*)?"([^"]+)"""").find(text)
                    if (fmtMatch != null) {
                        var fmt = fmtMatch.groupValues[1]
                        // Only replace %s with degree when it follows a float format (e.g. "%.1f%s")
                        if (Regex("""%\.?\d*f%s""").containsMatchIn(fmt)) {
                            fmt = fmt.replace("%s", "\u00B0C")
                        }
                        // Skip plain "%s" -- trivial passthrough
                        if (fmt != "%s") {
                            widgetFormatHints[widgetId] = fmt
                            Log.d(TAG, "  on_value format hint for $widgetId: $fmt")
                        }
                    }
                }
            }
        }
    }

    private fun extractStyles(root: Map<String, Any>) {
        val lvgl = asMap(root["lvgl"]) ?: return
        val styles = asList(lvgl["style_definitions"]) ?: return
        for (style in styles) {
            val m = asMap(style) ?: continue
            val id = m["id"]?.toString() ?: continue
            styleDefinitions[id] = m
        }
        Log.d(TAG, "Extracted ${styleDefinitions.size} style definitions")
    }

    private fun extractIntervalBindings(root: Map<String, Any>) {
        val intervals = asList(root["interval"]) ?: run {
            Log.w(TAG, "No interval section found")
            return
        }
        Log.d(TAG, "Found ${intervals.size} interval blocks")
        for (interval in intervals) {
            val m = asMap(interval) ?: continue
            val thenList = asList(m["then"]) ?: continue
            Log.d(TAG, "Interval block with ${thenList.size} then-actions")
            for (action in thenList) {
                val actionMap = asMap(action) ?: continue
                val update = actionMap["lvgl.label.update"]
                if (update != null) {
                    extractLabelUpdate(update)
                } else {
                    // Parse raw lambda for icon color, dot, and pax fan bindings
                    val lambda = actionMap["lambda"]?.toString()
                    if (lambda != null) {
                        val bindingsBefore = iconEntityBindings.size + dotEntityBindings.size +
                            widgetEntityBindings.size
                        extractIconBindingsFromLambda(lambda)
                        extractDotBindingsFromLambda(lambda)
                        extractPaxFanBindingsFromLambda(lambda)
                        extractPresenceBindingsFromLambda(lambda)
                        val bindingsAfter = iconEntityBindings.size + dotEntityBindings.size +
                            widgetEntityBindings.size
                        if (bindingsAfter == bindingsBefore &&
                            !lambda.contains("LV_OBJ_FLAG_HIDDEN") &&
                            !lambda.contains("lv_label_set_text") &&
                            !lambda.contains("now_playing_active") &&
                            !lambda.contains("last_touch_ms")) {
                            val preview = lambda.trim().replace('\n', ' ')
                            _warnings.add("Unparsed lambda: $preview")
                            Log.w(TAG, "Unparsed lambda: $preview")
                        }
                    }
                }
            }
        }
        Log.i(TAG, "Extracted ${widgetEntityBindings.size} widget-entity bindings from intervals")
    }

    private fun extractLabelUpdate(update: Any?) {
        val m = asMap(update) ?: return
        val widgetId = m["id"]?.toString() ?: return
        val text = m["text"]?.toString() ?: return

        // Parse lambda to extract referenced sensor ID
        // Pattern: id(sensor_name).state or id(sensor_name).has_state()
        // Exclude known non-sensor IDs: time components, widget IDs referenced via id()
        val knownNonSensors = setOf("ha_time")
        val sensorRefs = Regex("id\\((\\w+)\\)").findAll(text)
            .map { it.groupValues[1] }
            .filter { it !in knownNonSensors }
            .toList()
        if (sensorRefs.isEmpty()) {
            Log.d(TAG, "  No sensor refs in $widgetId: ${text.take(60)}")
            return
        }

        // Bind ALL referenced sensors that have entity mappings
        val entities = widgetEntityBindings.getOrPut(widgetId) { mutableListOf() }
        val uniqueEntities = mutableSetOf<String>()
        for (sensorId in sensorRefs) {
            val entityId = sensorEntityMap[sensorId]
            if (entityId != null && uniqueEntities.add(entityId)) {
                entities.add(entityId)
            }
        }
        if (entities.isNotEmpty()) {
            Log.d(TAG, "  Bound $widgetId → ${entities.size} entities: ${entities.joinToString()}")
        } else {
            val preview = text.trim().replace('\n', ' ')
            _warnings.add("Unresolved label $widgetId: refs=$sensorRefs lambda=$preview")
            Log.w(TAG, "  No entity mapping for $widgetId sensors: $sensorRefs")
        }

        // Extract format string from lambda for single-entity simple cases
        extractFormatHint(widgetId, text)
    }

    private fun extractFormatHint(widgetId: String, lambda: String) {
        // Don't override cube-specific format hints set during widget creation
        val existing = widgetFormatHints[widgetId]
        if (existing != null && existing.startsWith("cube_")) return

        // Pattern 1: str_sprintf("FORMAT", id(sensor).state)
        // For single-value: "%.1f°" or "%.0f%%" or "%.0f W" etc.
        val sprintfMatch = Regex("""str_sprintf\("([^"]+)",\s*id\(\w+\)\.state\)""").find(lambda)
        if (sprintfMatch != null) {
            widgetFormatHints[widgetId] = sprintfMatch.groupValues[1]
            Log.d(TAG, "  Format hint for $widgetId: ${sprintfMatch.groupValues[1]}")
            return
        }
        // Pattern 1b: str_sprintf("FORMAT", x.c_str()) or str_sprintf("FORMAT", x)
        val sprintfXMatch = Regex("""str_sprintf\("([^"]+)",\s*x(?:\.c_str\(\))?\)""").find(lambda)
        if (sprintfXMatch != null) {
            widgetFormatHints[widgetId] = sprintfXMatch.groupValues[1]
            Log.d(TAG, "  Format hint for $widgetId: ${sprintfXMatch.groupValues[1]}")
            return
        }
        // Pattern 2: std::string("PREFIX") + fmt_rel(...) — timestamp with prefix
        val prefixMatch = Regex("""std::string\("([^"]+)"\)\s*\+\s*fmt_rel""").find(lambda)
        if (prefixMatch != null) {
            // Store as prefix format: "Lucka: %s" where %s will be the relative time
            widgetFormatHints[widgetId] = "${prefixMatch.groupValues[1]}%s"
            Log.d(TAG, "  Format hint for $widgetId: ${prefixMatch.groupValues[1]}%s")
            return
        }
        // Pattern 3: conditional power format: if (w > N) str_sprintf("PREFIX: FORMAT", w); return std::string("FALLBACK");
        // e.g. if (w > 10) return str_sprintf("Avfuktare: %.0f W", w); return std::string("Avfuktare: standby");
        val condPowerMatch = Regex("""(\w)\s*>\s*(\d+)\)\s*return\s+str_sprintf\("([^"]+)",\s*\1\);\s*return\s+std::string\("([^"]+)"\)""").find(lambda)
        if (condPowerMatch != null) {
            val threshold = condPowerMatch.groupValues[2]
            val activeFormat = condPowerMatch.groupValues[3]
            val fallbackText = condPowerMatch.groupValues[4]
            // Encode as "threshold|activeFormat|fallbackText"
            widgetFormatHints[widgetId] = "cond:$threshold|$activeFormat|$fallbackText"
            Log.d(TAG, "  Conditional format hint for $widgetId: threshold=$threshold active=$activeFormat fallback=$fallbackText")
            return
        }
        // Pattern 4: return id(sensor).state (plain passthrough, e.g. climate state text)
        val passthroughMatch = Regex("""return\s+id\(\w+\)\.state;""").find(lambda)
        if (passthroughMatch != null) {
            widgetFormatHints[widgetId] = "%s"
            return
        }
    }

    private fun extractIconBindingsFromLambda(lambda: String) {
        // Pattern 1: ternary with on_c
        // lv_obj_set_style_text_color(id(ico_rt_X), (is_on(id(ls_Y)) || ...) ? on_c : off_c, 0);
        val ternaryPattern = Regex("""lv_obj_set_style_text_color\(id\((\w+)\),\s*(.+?)\?\s*on_c""")
        for (match in ternaryPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            val conditionPart = match.groupValues[2]
            val sensorRefs = Regex("""id\((\w+)\)""").findAll(conditionPart)
                .map { it.groupValues[1] }
                .toList()
            val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
            for (sensorId in sensorRefs) {
                val entityId = sensorEntityMap[sensorId] ?: continue
                if (entityId !in entities) entities.add(entityId)
            }
            if (entities.isNotEmpty()) {
                Log.d(TAG, "  Icon $iconWidgetId bound to ${entities.size} entities (ternary)")
            }
        }

        // Pattern 2: col_sw(id(sensor)), col_lt(id(sensor)), col(id(sensor))
        // lv_obj_set_style_text_color(id(ico_X), col_sw(id(st_Y)), 0);
        // lv_obj_set_style_text_color(id(ico_X), col_lt(id(ls_Y)), 0);
        // lv_obj_set_style_text_color(id(ico_X), col(id(ls_Y)), 0);
        val colFnPattern = Regex("""lv_obj_set_style_text_color\(id\((\w+)\),\s*(col_sw|col_lt|col)\(id\((\w+)\)\)""")
        for (match in colFnPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            val colorFn = match.groupValues[2]
            val sensorId = match.groupValues[3]
            val entityId = sensorEntityMap[sensorId] ?: continue
            val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
            if (entityId !in entities) entities.add(entityId)
            // Override type hint based on the color function used in the lambda
            val typeFromLambda = if (colorFn == "col_lt" || colorFn == "col") "light" else "switch"
            NativeBridge.layoutSetEntityTypeHint(entityId, typeFromLambda)
            Log.d(TAG, "  Icon $iconWidgetId bound to $entityId via $colorFn ($typeFromLambda)")
        }

        // Pattern 3: Door/window sensor icons — variable block with F52B/F52A glyph swap
        // auto* XX = id(SENSOR); ... lv_label_set_text(id(ICON), open ? "\uF52B" : "\uF52A")
        // Build variable → sensor map from auto* assignments
        val varSensorMap = mutableMapOf<String, String>()
        val autoPattern = Regex("""auto\*?\s+(\w+)\s*=\s*id\((\w+)\)""")
        for (match in autoPattern.findAll(lambda)) {
            varSensorMap[match.groupValues[1]] = match.groupValues[2]
        }

        // Door icons: lv_label_set_text(id(ICON), ... "\uF52B" ... "\uF52A")
        val doorIconPattern = Regex("""lv_label_set_text\(id\((\w+)\),\s*\w+\s*\?\s*"\\uF52B"\s*:\s*"\\uF52A"\)""")
        for (match in doorIconPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            // Find the sensor from the surrounding block's auto* variable
            val blockBefore = lambda.substring(0, match.range.first)
            val lastAuto = Regex("""auto\*?\s+(\w+)\s*=\s*id\((\w+)\)""").findAll(blockBefore).lastOrNull()
            if (lastAuto != null) {
                val sensorId = lastAuto.groupValues[2]
                val entityId = sensorEntityMap[sensorId] ?: continue
                val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
                if (entityId !in entities) entities.add(entityId)
                NativeBridge.layoutSetEntityTypeHint(entityId, "door")
                Log.d(TAG, "  Door icon $iconWidgetId bound to $entityId")
            }
        }

        // Pattern 4: Smoke detector icons — unavail(VAR) ? c_err : (VAR->state == "on" ? c_err : off_c)
        val smokeIconPattern = Regex("""lv_obj_set_style_text_color\(id\((\w+)\),\s*unavail\((\w+)\)\s*\?\s*c_err\s*:\s*\(\2->state\s*==\s*"on"\s*\?\s*c_err""")
        for (match in smokeIconPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            val varName = match.groupValues[2]
            val sensorId = varSensorMap[varName] ?: continue
            val entityId = sensorEntityMap[sensorId] ?: continue
            val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
            if (entityId !in entities) entities.add(entityId)
            NativeBridge.layoutSetEntityTypeHint(entityId, "smoke")
            Log.d(TAG, "  Smoke icon $iconWidgetId bound to $entityId")
        }

        // Pattern 5: Motion sensor icons — lv_label_set_text(id(ICON), "\uF554") or ternary with \uF554/\uF506
        val motionIconPattern = Regex("""lv_label_set_text\(id\((\w+)\),\s*(?:\w+\s*\?\s*"\\uF554"\s*:\s*"\\uF506"|"\\uF554")\)""")
        val autoVarPattern = Regex("""auto\*?\s+(\w+)\s*=\s*id\((\w+)\)""")
        for (match in motionIconPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            // Walk up through enclosing { } scopes until we find auto* sensor declarations
            val blockBefore = lambda.substring(0, match.range.first)
            var searchPos = blockBefore.length
            var blockContent = ""
            while (searchPos > 0) {
                val bracePos = blockBefore.lastIndexOf('{', searchPos - 1)
                if (bracePos < 0) { blockContent = blockBefore; break }
                blockContent = blockBefore.substring(bracePos)
                if (autoVarPattern.containsMatchIn(blockContent)) break
                searchPos = bracePos
            }
            val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
            for (autoMatch in autoVarPattern.findAll(blockContent)) {
                val sensorId = autoMatch.groupValues[2]
                val entityId = sensorEntityMap[sensorId] ?: continue
                if (entityId !in entities) entities.add(entityId)
                NativeBridge.layoutSetEntityTypeHint(entityId, "motion")
                Log.d(TAG, "  Motion icon $iconWidgetId bound to $entityId")
            }
        }

        // Pattern 6: Cortina climate icon — unavail(cl) ? c_err : (cl->state != "off" ? on_c : off_c)
        val climateIconPattern = Regex("""lv_obj_set_style_text_color\(id\((\w+)\),\s*unavail\(\w+\)\s*\?\s*c_err\s*:\s*\(\w+->state\s*!=\s*"off"\s*\?\s*on_c""")
        for (match in climateIconPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            // Find the variable used, then map to sensor
            val blockBefore = lambda.substring(0, match.range.first)
            val lastAuto = Regex("""auto\s+(\w+)\s*=\s*id\((\w+)\)""").findAll(blockBefore).lastOrNull()
            if (lastAuto != null) {
                val sensorId = lastAuto.groupValues[2]
                val entityId = sensorEntityMap[sensorId] ?: continue
                val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
                if (entityId !in entities) entities.add(entityId)
                NativeBridge.layoutSetEntityTypeHint(entityId, "climate")
                Log.d(TAG, "  Climate icon $iconWidgetId bound to $entityId")
            }
        }

        // Pattern 7: Lights overview button fix — fix(id(bl_X), id(ls_Y))
        // The icon is the first child of bl_X; bind it via icon map
        val fixPattern = Regex("""fix\(id\((\w+)\),\s*id\((\w+)\)\)""")
        for (match in fixPattern.findAll(lambda)) {
            val buttonWidgetId = match.groupValues[1]
            val sensorId = match.groupValues[2]
            val entityId = sensorEntityMap[sensorId] ?: continue
            // Bind the button itself as an icon target — C++ will color its first child
            val entities = iconEntityBindings.getOrPut(buttonWidgetId) { mutableListOf() }
            if (entityId !in entities) entities.add(entityId)
            NativeBridge.layoutSetEntityTypeHint(entityId, "light")
            Log.d(TAG, "  Button icon $buttonWidgetId bound to $entityId via fix()")
        }
    }

    private fun extractPaxFanBindingsFromLambda(lambda: String) {
        // Pattern 1 (climate): pax_cl(id(ico), id(lbl), id(state), id(rpm))
        val pattern4 = Regex("""pax_cl\(id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\)\)""")
        for (match in pattern4.findAll(lambda)) {
            bindPaxFan(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
        }
        // Pattern 2 (detail): pax_update(id(lbl), id(ico), id(boost_ico), id(state), id(rpm), id(boost))
        val pattern6 = Regex("""pax_update\(id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\)\)""")
        for (match in pattern6.findAll(lambda)) {
            val lblWidgetId = match.groupValues[1]
            val icoWidgetId = match.groupValues[2]
            val boostIcoId = match.groupValues[3]
            val stateSensorId = match.groupValues[4]
            val rpmSensorId = match.groupValues[5]
            val boostSensorId = match.groupValues[6]
            bindPaxFan(icoWidgetId, lblWidgetId, stateSensorId, rpmSensorId)
            // Bind boost icon to boost entity
            val boostEntityId = sensorEntityMap[boostSensorId]
            if (boostEntityId != null) {
                val iconEntities = iconEntityBindings.getOrPut(boostIcoId) { mutableListOf() }
                if (boostEntityId !in iconEntities) iconEntities.add(boostEntityId)
                Log.d(TAG, "  Pax boost icon $boostIcoId bound to $boostEntityId")
            }
        }

        // Media detail: mp_update(id(ico_lbl_X), id(lbl_X), id(mp_Y), "Name")
        val mpUpdatePattern = Regex("""mp_update\(id\((\w+)\),\s*id\((\w+)\),\s*id\((\w+)\),\s*"([^"]+)"\)""")
        for (match in mpUpdatePattern.findAll(lambda)) {
            val icoWidgetId = match.groupValues[1]
            val lblWidgetId = match.groupValues[2]
            val sensorId = match.groupValues[3]
            val displayName = match.groupValues[4]
            val entityId = sensorEntityMap[sensorId] ?: continue
            // Bind icon for color updates
            val iconEntities = iconEntityBindings.getOrPut(icoWidgetId) { mutableListOf() }
            if (entityId !in iconEntities) iconEntities.add(entityId)
            NativeBridge.layoutSetEntityTypeHint(entityId, "media_player")
            // Bind label for text updates
            val labelEntities = widgetEntityBindings.getOrPut(lblWidgetId) { mutableListOf() }
            if (entityId !in labelEntities) labelEntities.add(entityId)
            // Store display name for media summary and detail formatting
            NativeBridge.layoutSetMediaDisplayName(entityId, displayName)
            Log.d(TAG, "  Media detail: ico=$icoWidgetId lbl=$lblWidgetId entity=$entityId name=$displayName")
        }

        // Media page: lv_label_set_text(id(lbl_mp_X), np(id(mp_Y), "Name").c_str())
        val npMediaPattern = Regex("""lv_label_set_text\(id\((\w+)\),\s*np\(id\((\w+)\),\s*"([^"]+)"\)\.c_str\(\)\)""")
        for (match in npMediaPattern.findAll(lambda)) {
            val lblWidgetId = match.groupValues[1]
            val sensorId = match.groupValues[2]
            val displayName = match.groupValues[3]
            val entityId = sensorEntityMap[sensorId] ?: continue
            val labelEntities = widgetEntityBindings.getOrPut(lblWidgetId) { mutableListOf() }
            if (entityId !in labelEntities) labelEntities.add(entityId)
            NativeBridge.layoutSetEntityTypeHint(entityId, "media_player")
            NativeBridge.layoutSetMediaDisplayName(entityId, displayName)
            Log.d(TAG, "  Media np: lbl=$lblWidgetId entity=$entityId name=$displayName")
        }

        // Media page: auto* VAR = id(mp_X); ... lv_label_set_text(id(lbl_mp_X), ...VAR...)
        // Handles Stereo/Huset special cases with inline code instead of np()
        val autoVarPattern = Regex("""auto\*\s+(\w+)\s*=\s*id\((mp_\w+)\)""")
        for (varMatch in autoVarPattern.findAll(lambda)) {
            val varName = varMatch.groupValues[1]
            val sensorId = varMatch.groupValues[2]
            val entityId = sensorEntityMap[sensorId] ?: continue
            // Find lv_label_set_text calls that reference this variable
            val lblPattern = Regex("""lv_label_set_text\(id\((lbl_mp_\w+)\),\s*.*\b${Regex.escape(varName)}\b""")
            for (lblMatch in lblPattern.findAll(lambda)) {
                val lblWidgetId = lblMatch.groupValues[1]
                val labelEntities = widgetEntityBindings.getOrPut(lblWidgetId) { mutableListOf() }
                if (entityId !in labelEntities) labelEntities.add(entityId)
                NativeBridge.layoutSetEntityTypeHint(entityId, "media_player")
                Log.d(TAG, "  Media auto*: lbl=$lblWidgetId entity=$entityId (via $varName)")
            }
        }

        // Media summary: extract entity→room name from playing count lambda
        // Pattern: id(mp_X).state == "playing") { playing++; who = "Name"; }
        val mediaSummaryPattern = Regex("""id\((\w+)\)\.has_state\(\)\s*&&\s*(?:id\(\1\)\.)?state\s*==\s*"(?:playing|on)"\)\s*\{\s*playing\+\+;\s*who\s*=\s*"([^"]+)"""")
        for (match in mediaSummaryPattern.findAll(lambda)) {
            val sensorId = match.groupValues[1]
            val displayName = match.groupValues[2]
            val entityId = sensorEntityMap[sensorId] ?: continue
            NativeBridge.layoutSetMediaDisplayName(entityId, displayName)
            Log.d(TAG, "  Media summary: $entityId → $displayName")
        }

        // Toothbrush: complex lambda with st_toothbrush + st_senaste_borstning → lbl_toothbrush, ico_toothbrush
        if (lambda.contains("id(st_toothbrush)") && lambda.contains("id(lbl_toothbrush)")) {
            val tbEntity = sensorEntityMap["st_toothbrush"]
            val sbEntity = sensorEntityMap["st_senaste_borstning"]
            val labelEntities = widgetEntityBindings.getOrPut("lbl_toothbrush") { mutableListOf() }
            if (tbEntity != null && tbEntity !in labelEntities) labelEntities.add(tbEntity)
            if (sbEntity != null && sbEntity !in labelEntities) labelEntities.add(sbEntity)
            // Icon color based on toothbrush state
            if (tbEntity != null) {
                val iconEntities = iconEntityBindings.getOrPut("ico_toothbrush") { mutableListOf() }
                if (tbEntity !in iconEntities) iconEntities.add(tbEntity)
            }
            Log.d(TAG, "  Toothbrush bindings: label=$labelEntities")
        }
    }

    private fun bindPaxFan(icoWidgetId: String, lblWidgetId: String, stateSensorId: String, rpmSensorId: String) {
        val stateEntityId = sensorEntityMap[stateSensorId]
        val rpmEntityId = sensorEntityMap[rpmSensorId]

        // Bind label to both state and rpm entities
        if (stateEntityId != null || rpmEntityId != null) {
            val labelEntities = widgetEntityBindings.getOrPut(lblWidgetId) { mutableListOf() }
            if (stateEntityId != null && stateEntityId !in labelEntities) labelEntities.add(stateEntityId)
            if (rpmEntityId != null && rpmEntityId !in labelEntities) labelEntities.add(rpmEntityId)
            Log.d(TAG, "  Pax label $lblWidgetId bound to $labelEntities")
        }

        // Bind icon to rpm entity (color based on rpm > 0)
        if (rpmEntityId != null) {
            val iconEntities = iconEntityBindings.getOrPut(icoWidgetId) { mutableListOf() }
            if (rpmEntityId !in iconEntities) iconEntities.add(rpmEntityId)
            Log.d(TAG, "  Pax icon $icoWidgetId bound to $rpmEntityId")
        }
    }

    private fun extractPresenceBindingsFromLambda(lambda: String) {
        // Parse: pr_fix(id(ico_pr_X), id(pr_Y));
        val pattern = Regex("""pr_fix\(id\((\w+)\),\s*id\((\w+)\)\)""")
        for (match in pattern.findAll(lambda)) {
            val icoWidgetId = match.groupValues[1]
            val sensorId = match.groupValues[2]
            val entityId = sensorEntityMap[sensorId] ?: continue
            val iconEntities = iconEntityBindings.getOrPut(icoWidgetId) { mutableListOf() }
            if (entityId !in iconEntities) iconEntities.add(entityId)
            NativeBridge.layoutSetEntityTypeHint(entityId, "presence")
            Log.d(TAG, "  Presence icon $icoWidgetId bound to $entityId")
        }
    }

    private fun extractDotBindingsFromLambda(lambda: String) {
        // Parse: dot(id(dot_mp_X), mp_on(id(mp_Y)), mp_unavail(id(mp_Z)));
        // and:   dot(id(dot_pr_X), pr_on(id(pr_Y)), pr_unavail(id(pr_Z)));
        // Each dot() call has a dot widget and one or more sensor refs
        // Use greedy match for the rest of the line to handle nested parens
        val dotCallPattern = Regex("""dot\(id\((dot_\w+)\),\s*(.+)\);""", RegexOption.MULTILINE)
        for (match in dotCallPattern.findAll(lambda)) {
            val dotWidgetId = match.groupValues[1]
            val argsPart = match.groupValues[2]
            // Extract all sensor refs: mp_on(id(X)), pr_on(id(X)), mp_unavail(id(X)), etc.
            val sensorRefs = Regex("""id\((\w+)\)""").findAll(argsPart)
                .map { it.groupValues[1] }
                .toList()
            val entities = dotEntityBindings.getOrPut(dotWidgetId) { mutableListOf() }
            for (sensorId in sensorRefs) {
                val entityId = sensorEntityMap[sensorId] ?: continue
                if (entityId !in entities) entities.add(entityId)
            }
            if (entities.isNotEmpty()) {
                Log.d(TAG, "  Dot $dotWidgetId bound to ${entities.size} entities")
            }
        }
    }

    private fun registerEntityBindings() {
        var totalBindings = 0
        for ((widgetId, entityIds) in widgetEntityBindings) {
            for (entityId in entityIds) {
                NativeBridge.layoutBindEntityLabel(entityId, widgetId)
                totalBindings++
            }
        }
        Log.i(TAG, "Registered $totalBindings entity→widget bindings for ${widgetEntityBindings.size} widgets")

        // Register icon color bindings (icon widget → light entities)
        var iconBindings = 0
        for ((widgetId, entityIds) in iconEntityBindings) {
            for (entityId in entityIds) {
                NativeBridge.layoutBindEntityIcon(entityId, widgetId)
                iconBindings++
            }
        }
        Log.i(TAG, "Registered $iconBindings icon→entity bindings for ${iconEntityBindings.size} icons")

        // Register dot bindings (media/presence dot widget → entities)
        var dotBindings = 0
        for ((widgetId, entityIds) in dotEntityBindings) {
            for (entityId in entityIds) {
                NativeBridge.layoutBindEntityDot(entityId, widgetId)
                dotBindings++
            }
        }
        Log.i(TAG, "Registered $dotBindings dot→entity bindings for ${dotEntityBindings.size} dots")

        // Register format hints
        var fmtCount = 0
        for ((widgetId, format) in widgetFormatHints) {
            NativeBridge.layoutSetWidgetFormat(widgetId, format)
            fmtCount++
        }
        Log.i(TAG, "Registered $fmtCount format hints")
    }

    /** Apply layout properties (grid, flex, padding, scrollbar) directly to a page */
    private fun applyPageLayout(pageHandle: Long, pageMap: Map<*, *>) {
        val layout = asMap(pageMap["layout"])
        if (layout != null) {
            val layoutType = layout["type"]?.toString()?.uppercase()
            val flexFlowStr = layout["flex_flow"]?.toString()?.uppercase()
            if (layoutType == "GRID") {
                val cols = parseGridTrack(asList(layout["grid_columns"]))
                val rows = parseGridTrack(asList(layout["grid_rows"]))
                val padCol = asInt(layout["pad_column"], 0)
                val padRow = asInt(layout["pad_row"], 0)
                if (cols.isNotEmpty() && rows.isNotEmpty()) {
                    NativeBridge.layoutSetGrid(pageHandle, cols, rows, padCol, padRow)
                }
            } else if (layoutType == "FLEX" || flexFlowStr != null) {
                val flow = FLEX_FLOW_MAP[flexFlowStr] ?: -1
                if (flow >= 0) NativeBridge.layoutSetFlex(pageHandle, flow)
            }
        }

        // Padding
        val padTop = asInt(pageMap["pad_top"])
        val padBottom = asInt(pageMap["pad_bottom"])
        val padLeft = asInt(pageMap["pad_left"])
        val padRight = asInt(pageMap["pad_right"])
        val padAll = asInt(pageMap["pad_all"])
        if (padTop != 0 || padBottom != 0 || padLeft != 0 || padRight != 0) {
            NativeBridge.layoutSetPadding(pageHandle, padTop, padBottom, padLeft, padRight)
        } else if (padAll != 0) {
            NativeBridge.layoutSetPadding(pageHandle, padAll, padAll, padAll, padAll)
        }

        // Scrollbar
        val scrollMode = pageMap["scrollbar_mode"]?.toString()?.lowercase()
        if (scrollMode == "off") NativeBridge.layoutSetScrollbarOff(pageHandle)
    }

    private fun processWidget(parentHandle: Long, widgetDef: Any?) {
        val m = asMap(widgetDef) ?: return

        // Skip unsupported widget types that would render as black boxes
        val UNSUPPORTED_WIDGETS = setOf("spinbox",
            "arc", "switch", "textarea", "keyboard",
            "msgbox", "tabview", "tileview")
        for (key in UNSUPPORTED_WIDGETS) {
            if (m.containsKey(key)) return
        }

        when {
            m.containsKey("obj") -> processObj(parentHandle, asMap(m["obj"]) ?: return)
            m.containsKey("button") -> processObj(parentHandle, asMap(m["button"]) ?: return)
            m.containsKey("btn") -> processObj(parentHandle, asMap(m["btn"]) ?: return)
            m.containsKey("buttonmatrix") -> processBtnMatrix(parentHandle, asMap(m["buttonmatrix"]) ?: return)
            m.containsKey("btnmatrix") -> processBtnMatrix(parentHandle, asMap(m["btnmatrix"]) ?: return)
            m.containsKey("checkbox") -> processCheckbox(parentHandle, asMap(m["checkbox"]) ?: return)
            m.containsKey("slider") -> processSlider(parentHandle, asMap(m["slider"]) ?: return)
            m.containsKey("bar") -> processBar(parentHandle, asMap(m["bar"]) ?: return)
            m.containsKey("dropdown") -> processDropdown(parentHandle, asMap(m["dropdown"]) ?: return)
            m.containsKey("roller") -> processRoller(parentHandle, asMap(m["roller"]) ?: return)
            m.containsKey("label") -> processLabel(parentHandle, asMap(m["label"]) ?: return)
            // Direct obj (has widgets key or positioning but no text-only)
            m.containsKey("widgets") -> processObj(parentHandle, m)
            // Direct label (has text, no children)
            m.containsKey("text") && !m.containsKey("widgets") -> processLabel(parentHandle, m)
            // Ambiguous — treat as obj
            else -> processObj(parentHandle, m)
        }
    }

    private fun processObj(parentHandle: Long, props: Map<*, *>) {
        // Resolve style if referenced
        val resolved = resolveStyle(props)


        val x = asInt(resolved["x"])
        val y = asInt(resolved["y"])
        val width = parseSize(resolved["width"])
        val height = parseSize(resolved["height"])
        val bgColor = parseColor(resolved["bg_color"])
        val bgOpa = if (forceTransparentObjs) 0 else parseOpa(resolved["bg_opa"])
        val radius = asInt(resolved["radius"])
        val borderWidth = asInt(resolved["border_width"], -1)
        val borderColor = parseColor(resolved["border_color"])
        val padAll = asInt(resolved["pad_all"], -1)
        val hasGridCell = resolved["grid_cell_column_pos"] != null || resolved["grid_cell_row_pos"] != null
        val align = if (hasGridCell) 0 else parseAlign(resolved["align"]?.toString())

        val handle = NativeBridge.layoutCreateObj(
            parentHandle, x, y, width, height,
            bgColor, bgOpa, radius, borderWidth, borderColor, padAll, align
        )

        // Gradient
        val gradColor = resolved["bg_grad_color"]
        if (gradColor != null) {
            val gradDir = when (resolved["bg_grad_dir"]?.toString()?.uppercase()) {
                "VER" -> 1  // LV_GRAD_DIR_VER
                "HOR" -> 2  // LV_GRAD_DIR_HOR
                else -> 1
            }
            NativeBridge.layoutSetGradient(handle, parseColor(gradColor), gradDir)
        }

        // Widget ID
        val id = resolved["id"]?.toString()
        if (id != null) {
            NativeBridge.layoutSetWidgetId(handle, id)
            // Media skip buttons: btn_skip_home, btn_skip_media, etc.
            if (id.startsWith("btn_skip_")) {
                NativeBridge.layoutSetMediaSkipButton(handle)
            }
        }

        // Hidden
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }

        // Top-layer obj containers must not intercept touches meant for pages below
        if (forceTransparentObjs) {
            NativeBridge.layoutSetClickThrough(handle)
        }

        // Layout: flex or grid
        val layoutVal = resolved["layout"]
        val layout = asMap(layoutVal)
        val layoutType = layout?.get("type")?.toString()?.uppercase()
        val flexFlowStr = layout?.get("flex_flow")?.toString()?.uppercase()
        // Handle string shorthand: layout: horizontal / layout: vertical
        if (layout == null && layoutVal != null) {
            when (layoutVal.toString().uppercase()) {
                "HORIZONTAL" -> NativeBridge.layoutSetFlex(handle, FLEX_FLOW_MAP["ROW"]!!)
                "VERTICAL" -> NativeBridge.layoutSetFlex(handle, FLEX_FLOW_MAP["COLUMN"]!!)
            }
        } else if (layoutType == "GRID") {
            val cols = parseGridTrack(asList(layout["grid_columns"]))
            val rows = parseGridTrack(asList(layout["grid_rows"]))
            val padCol = asInt(layout["pad_column"], 0)
            val padRow = asInt(layout["pad_row"], 0)
            if (cols.isNotEmpty() && rows.isNotEmpty()) {
                NativeBridge.layoutSetGrid(handle, cols, rows, padCol, padRow)
            } else {
                Log.w(TAG, "GRID: empty cols or rows! raw_cols=${layout["grid_columns"]} raw_rows=${layout["grid_rows"]}")
            }
        } else if (flexFlowStr != null) {
            val flow = FLEX_FLOW_MAP[flexFlowStr] ?: -1
            if (flow >= 0) NativeBridge.layoutSetFlex(handle, flow)
        }

        // Scrollbar
        val scrollMode = resolved["scrollbar_mode"]?.toString()?.lowercase()
        val hasLayout = resolved.containsKey("layout")
        when (scrollMode) {
            "off" -> if (hasLayout) NativeBridge.layoutSetScrollbarOff(handle)
            "auto", "on", "active" -> NativeBridge.layoutSetScrollable(handle)
            else -> {
                // Flex COLUMN containers default to scrollable (LVGL/ESPHome behavior)
                if (flexFlowStr == "COLUMN") NativeBridge.layoutSetScrollable(handle)
            }
        }

        // Flex grow
        val flexGrow = asInt(resolved["flex_grow"], 0)
        if (flexGrow > 0) NativeBridge.layoutSetFlexGrow(handle, flexGrow)

        // Grid cell placement (for children of grid containers)
        val gridColPos = resolved["grid_cell_column_pos"]
        val gridRowPos = resolved["grid_cell_row_pos"]
        if (gridColPos != null || gridRowPos != null) {
            // Default to STRETCH when no explicit size, CENTER when widget has explicit dimensions
            val hasExplicitW = width > 0
            val hasExplicitH = height > 0
            val defaultXAlign = if (hasExplicitW) 1 else 3 // CENTER vs STRETCH
            val defaultYAlign = if (hasExplicitH) 1 else 3
            NativeBridge.layoutSetGridCell(
                handle,
                asInt(gridColPos), asInt(gridRowPos),
                asInt(resolved["grid_cell_column_span"], 1),
                asInt(resolved["grid_cell_row_span"], 1),
                parseGridAlign(resolved["grid_cell_x_align"]?.toString(), defaultXAlign),
                parseGridAlign(resolved["grid_cell_y_align"]?.toString(), defaultYAlign)
            )
            // Re-apply explicit sizes after grid cell placement — the C++ side
            // sets SIZE_CONTENT for non-STRETCH alignment which clobbers them
            if (hasExplicitW) NativeBridge.layoutSetWidth(handle, width)
            if (hasExplicitH) NativeBridge.layoutSetHeight(handle, height)
        }

        // Actions (on_press, on_click)
        processActions(handle, resolved)

        // Recurse into children (must happen before cube setup so labels exist)
        val children = asList(resolved["widgets"])
        if (children != null) {
            val widgetId = resolved["id"]?.toString() ?: "anon"
            Log.d(TAG, "  obj $widgetId: ${children.size} children, w=$width h=$height flex=${asMap(resolved["layout"])?.get("flex_flow")} scroll=$scrollMode")
            for (child in children) {
                processWidget(handle, child)
            }
        }

        // Cube nav: obj with id "cube_*" gets dynamic page navigation + explicit entity bindings
        if (id != null && id.startsWith("cube_")) {
            val cubeEntityId = sensorEntityMap.values.firstOrNull { it.contains("_side") }
            if (cubeEntityId != null) {
                NativeBridge.layoutSetCubeNav(handle, cubeEntityId)
                // Explicitly bind child labels and set format hints
                val icoId = "ico_$id"
                val lblId = "lbl_$id"
                val icoEntities = widgetEntityBindings.getOrPut(icoId) { mutableListOf() }
                if (cubeEntityId !in icoEntities) icoEntities.add(cubeEntityId)
                val lblEntities = widgetEntityBindings.getOrPut(lblId) { mutableListOf() }
                if (cubeEntityId !in lblEntities) lblEntities.add(cubeEntityId)
                widgetFormatHints[icoId] = "cube_icon"
                widgetFormatHints[lblId] = "cube_room"
                Log.i(TAG, "  Cube bound: $id → $cubeEntityId (ico=$icoId, lbl=$lblId)")
            }
        }

    }

    // FontAwesome → MDI icon mapping for common navigation icons
    // MDI codepoints in supplementary plane need surrogate pairs in Kotlin/Java
    private val FA_TO_MDI = mapOf(
        "\uF053" to String(Character.toChars(0xF0141)),  // fa-chevron-left → mdi-chevron-left
        "\uF054" to String(Character.toChars(0xF0142)),  // fa-chevron-right → mdi-chevron-right
        "\uF015" to String(Character.toChars(0xF02DC)),  // fa-home → mdi-home
        "\uF013" to String(Character.toChars(0xF0493)),  // fa-cog → mdi-cog
        "\uF1EB" to String(Character.toChars(0xF05A9)),  // fa-wifi → mdi-wifi
        "\uF0A1" to String(Character.toChars(0xF009A)),  // fa-bullhorn → mdi-bullhorn
        "\uF011" to String(Character.toChars(0xF0425)),  // fa-power → mdi-power
    )

    private fun mapFaToMdi(text: String): String {
        return FA_TO_MDI[text] ?: text
    }

    private fun processBtnMatrix(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val rows = asList(resolved["rows"]) ?: return

        val labels = mutableListOf<String>()
        val actions = mutableListOf<String>()

        for ((rowIdx, row) in rows.withIndex()) {
            val rowMap = asMap(row) ?: continue
            val buttons = asList(rowMap["buttons"]) ?: continue
            for (btn in buttons) {
                val btnMap = asMap(btn) ?: continue
                val text = btnMap["text"]?.toString() ?: ""
                labels.add(mapFaToMdi(text))

                // Extract action
                val action = btnMap["on_release"] ?: btnMap["on_click"] ?: btnMap["on_short_click"] ?: btnMap["on_press"]
                val actionStr = extractBtnAction(action)
                actions.add(actionStr)
            }
            // Add newline to last label of this row (except last row) — LVGL row separator
            if (rowIdx < rows.size - 1 && labels.isNotEmpty()) {
                labels[labels.size - 1] = labels.last() + "\n"
            }
        }

        if (labels.isEmpty()) return

        val width = parseSize(resolved["width"])
        val height = parseSize(resolved["height"])
        val bgColor = parseColor(resolved["bg_color"])
        val bgOpa = parseOpa(resolved["bg_opa"])
        val align = parseAlign(resolved["align"]?.toString())

        // Item styling from "items:" sub-map
        val items = asMap(resolved["items"])
        val itemResolved = if (items != null) resolveStyle(items) else emptyMap<Any, Any>()
        val itemBgColor = parseColor(itemResolved["bg_color"])
        val itemBgOpa = if (itemResolved["bg_opa"] != null) parseOpa(itemResolved["bg_opa"]) else bgOpa
        val itemTextColor = if (itemResolved["text_color"] != null) parseColor(itemResolved["text_color"]) else 0xFFFFFF
        var itemFontSize = parseFontSize(itemResolved["text_font"]?.toString())

        // If ALL non-empty labels are icon-only (MDI supplementary-plane), use icon font
        val nonEmptyLabels = labels.map { it.replace("\n", "") }.filter { it.isNotEmpty() }
        val allIconsOnly = nonEmptyLabels.isNotEmpty() && nonEmptyLabels.all { lbl ->
            lbl.all { ch -> ch.code > 0xF000 || Character.isHighSurrogate(ch) || Character.isLowSurrogate(ch) }
        }
        if (allIconsOnly && itemFontSize > 0) {
            itemFontSize = -28 // MDI icon font
        }

        val handle = NativeBridge.layoutCreateBtnMatrix(
            parentHandle, labels.toTypedArray(), actions.toTypedArray(),
            width, height, bgColor, bgOpa, align,
            itemBgColor, itemBgOpa, itemTextColor, itemFontSize
        )

        val id = resolved["id"]?.toString()
        if (id != null) {
            NativeBridge.layoutSetWidgetId(handle, id)
        }

        Log.d(TAG, "  btnmatrix: ${labels.size} buttons, actions=$actions")
    }

    private fun extractBtnAction(action: Any?): String {
        if (action == null) return ""
        // Handle then: wrapper
        val actionMap = asMap(action)
        if (actionMap != null) {
            val then = actionMap["then"]
            if (then != null) return extractBtnAction(then)
            if (actionMap.containsKey("lvgl.page.show")) return actionMap["lvgl.page.show"].toString()
            if (actionMap.containsKey("lvgl.page.next:") || actionMap.containsKey("lvgl.page.next")) return "__next__"
            if (actionMap.containsKey("lvgl.page.previous:") || actionMap.containsKey("lvgl.page.previous")) return "__prev__"
            return ""
        }
        val actionList = asList(action)
        if (actionList != null) {
            for (item in actionList) {
                val result = extractBtnAction(item)
                if (result.isNotEmpty()) return result
            }
        }
        // Could be a bare string like "lvgl.page.next:"
        val str = action.toString()
        if (str.contains("page.next")) return "__next__"
        if (str.contains("page.prev")) return "__prev__"
        return ""
    }

    private fun processCheckbox(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val text = resolved["text"]?.toString() ?: ""
        val textColor = if (resolved["text_color"] != null) parseColor(resolved["text_color"]) else 0xFFFFFF
        val hasGridCell = resolved["grid_cell_column_pos"] != null || resolved["grid_cell_row_pos"] != null
        val align = if (hasGridCell) 0 else parseAlign(resolved["align"]?.toString())
        val checked = resolved["checked"] == true || resolved["checked"]?.toString() == "true"

        val handle = NativeBridge.layoutCreateCheckbox(parentHandle, text, textColor, checked, align)

        val id = resolved["id"]?.toString()
        if (id != null) NativeBridge.layoutSetWidgetId(handle, id)
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }
        // Bind on_click/on_change action for checkbox toggle
        bindWidgetAction(handle, resolved["on_click"] ?: resolved["on_change"] ?: resolved["on_press"], 1)
        applyGridCell(handle, resolved)
    }

    private fun processSlider(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val value = asInt(resolved["value"], 0)
        val minValue = asInt(resolved["min_value"], 0)
        val maxValue = asInt(resolved["max_value"], 100)
        val width = parseSize(resolved["width"])
        val height = parseSize(resolved["height"])
        val align = parseAlign(resolved["align"]?.toString())

        val indicator = asMap(resolved["indicator"])
        val knob = asMap(resolved["knob"])
        val indicatorColor = if (indicator != null) parseColor(indicator["bg_color"]) else 0x2196F3
        val knobColor = if (knob != null) parseColor(knob["bg_color"]) else indicatorColor

        val handle = NativeBridge.layoutCreateSlider(
            parentHandle, value, minValue, maxValue, width, height,
            indicatorColor, knobColor, align
        )

        val id = resolved["id"]?.toString()
        if (id != null) NativeBridge.layoutSetWidgetId(handle, id)
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }
        // Bind on_value action for slider
        bindWidgetAction(handle, resolved["on_value"] ?: resolved["on_change"], 0)
        applyGridCell(handle, resolved)
    }

    private fun processBar(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val value = asInt(resolved["value"], 0)
        val minValue = asInt(resolved["min_value"], 0)
        val maxValue = asInt(resolved["max_value"], 100)
        val width = parseSize(resolved["width"])
        val height = parseSize(resolved["height"])
        val bgColor = parseColor(resolved["bg_color"])
        val bgOpa = parseOpa(resolved["bg_opa"])
        val align = parseAlign(resolved["align"]?.toString())
        val x = asInt(resolved["x"])
        val y = asInt(resolved["y"])

        val indicator = asMap(resolved["indicator"])
        val indicatorColor = if (indicator != null) parseColor(indicator["bg_color"]) else 0x00FF00

        val handle = NativeBridge.layoutCreateBar(
            parentHandle, value, minValue, maxValue, width, height,
            bgColor, bgOpa, indicatorColor, align, x, y
        )

        val id = resolved["id"]?.toString()
        if (id != null) NativeBridge.layoutSetWidgetId(handle, id)
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }
        applyGridCell(handle, resolved)
    }

    private fun processDropdown(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val options = asList(resolved["options"])
        val optionStr = options?.joinToString("\n") { it.toString() } ?: ""
        val width = parseSize(resolved["width"])
        val textColor = if (resolved["text_color"] != null) parseColor(resolved["text_color"]) else 0xFFFFFF
        val bgColor = parseColor(resolved["bg_color"])
        val hasGridCell = resolved["grid_cell_column_pos"] != null || resolved["grid_cell_row_pos"] != null
        val align = if (hasGridCell) 0 else parseAlign(resolved["align"]?.toString())
        val fontSize = parseFontSize(resolved["text_font"]?.toString())

        val handle = NativeBridge.layoutCreateDropdown(
            parentHandle, optionStr, width, textColor, bgColor, align, fontSize
        )

        val id = resolved["id"]?.toString()
        if (id != null) NativeBridge.layoutSetWidgetId(handle, id)
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }
        // Bind on_change action for dropdown
        bindWidgetAction(handle, resolved["on_change"] ?: resolved["on_value"], 2)
        applyGridCell(handle, resolved)
    }

    private fun processRoller(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        val options = asList(resolved["options"])
        val optionStr = options?.joinToString("\n") { it.toString() } ?: ""
        val visibleRows = asInt(resolved["visible_row_count"], 3)
        val textColor = if (resolved["text_color"] != null) parseColor(resolved["text_color"]) else 0xAAAAAA
        val align = parseAlign(resolved["align"]?.toString())

        val handle = NativeBridge.layoutCreateRoller(
            parentHandle, optionStr, visibleRows, textColor, align
        )

        val id = resolved["id"]?.toString()
        if (id != null) NativeBridge.layoutSetWidgetId(handle, id)
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }
        // Bind on_change action for roller
        bindWidgetAction(handle, resolved["on_change"] ?: resolved["on_value"], 3)
        applyGridCell(handle, resolved)
    }

    /** Apply grid cell placement if grid_cell_* properties are present */
    private fun applyGridCell(handle: Long, resolved: Map<*, *>) {
        val gridColPos = resolved["grid_cell_column_pos"]
        val gridRowPos = resolved["grid_cell_row_pos"]
        if (gridColPos != null || gridRowPos != null) {
            NativeBridge.layoutSetGridCell(
                handle,
                asInt(gridColPos), asInt(gridRowPos),
                asInt(resolved["grid_cell_column_span"], 1),
                asInt(resolved["grid_cell_row_span"], 1),
                parseGridAlign(resolved["grid_cell_x_align"]?.toString()),
                parseGridAlign(resolved["grid_cell_y_align"]?.toString())
            )
        }
    }

    private fun processLabel(parentHandle: Long, props: Map<*, *>) {
        val resolved = resolveStyle(props)
        var text = resolved["text"]?.toString() ?: ""
        // Detect C/C++ lambda code rendered as text and replace with placeholder
        if (text.contains("return ") && (text.contains(";") || text.contains("sprintf"))) {
            text = " "
        }
        val textColor = if (resolved["text_color"] != null) parseColor(resolved["text_color"]) else 0xFFFFFF
        val fontSize = parseFontSize(resolved["text_font"]?.toString())
        val x = asInt(resolved["x"])
        val y = asInt(resolved["y"])
        // Don't set obj align when widget is grid-positioned — it conflicts with grid layout
        val hasGridCell = resolved["grid_cell_column_pos"] != null || resolved["grid_cell_row_pos"] != null
        val align = if (hasGridCell) 0 else parseAlign(resolved["align"]?.toString())

        val handle = NativeBridge.layoutCreateLabel(
            parentHandle, text, textColor, fontSize, align, x, y
        )

        // Width (some labels specify width: 100% for text wrapping in flex layouts)
        // Skip width for grid cell children — the grid alignment handles sizing;
        // a percentage width (like 100%) would be relative to the grid container,
        // not the cell, causing the label to overflow its cell.
        val width = parseSize(resolved["width"])
        if (width != 0 && !hasGridCell) {
            NativeBridge.layoutSetWidth(handle, width)
        }
        // flex_grow
        val flexGrow = asInt(resolved["flex_grow"], 0)
        if (flexGrow > 0) NativeBridge.layoutSetFlexGrow(handle, flexGrow)

        val id = resolved["id"]?.toString()
        if (id != null) {
            NativeBridge.layoutSetWidgetId(handle, id)
            // Detect clock/time widgets by ID or text pattern
            val idLower = id.lowercase()
            if (idLower.contains("time") || idLower.contains("clock")) {
                _timeWidgetIds.add(id)
            }
            // Cube widget format hints: ico_cube_* → dice icon, lbl_cube_* → room name
            if (id.startsWith("ico_cube_")) {
                widgetFormatHints[id] = "cube_icon"
            } else if (id.startsWith("lbl_cube_")) {
                widgetFormatHints[id] = "cube_room"
            }
        }

        // Text alignment within label
        val textAlign = resolved["text_align"]?.toString()?.uppercase()
        if (textAlign != null) {
            val ta = when (textAlign) {
                "LEFT" -> 1
                "CENTER" -> 2
                "RIGHT" -> 3
                else -> 0
            }
            if (ta > 0) NativeBridge.layoutSetTextAlign(handle, ta)
        }

        // Hidden
        if (resolved["hidden"] == true || resolved["hidden"]?.toString() == "true") {
            NativeBridge.layoutSetHidden(handle)
        }

        // Grid cell placement (labels can be direct grid children)
        val gridColPos = resolved["grid_cell_column_pos"]
        val gridRowPos = resolved["grid_cell_row_pos"]
        if (gridColPos != null || gridRowPos != null) {
            val col = asInt(gridColPos)
            val row = asInt(gridRowPos)
            val xAlign = parseGridAlign(resolved["grid_cell_x_align"]?.toString())
            val yAlign = parseGridAlign(resolved["grid_cell_y_align"]?.toString())
            NativeBridge.layoutSetGridCell(
                handle, col, row,
                asInt(resolved["grid_cell_column_span"], 1),
                asInt(resolved["grid_cell_row_span"], 1),
                xAlign, yAlign
            )
        }

        // Actions (on_press, on_click, on_release) — labels can be clickable too
        processActions(handle, resolved)
    }

    private fun processActions(handle: Long, props: Map<*, *>) {
        var detectedLightEntityId: String? = null

        val action = props["on_press"] ?: props["on_short_click"] ?: props["on_click"] ?: props["on_release"]
        if (action != null) {
            val actionMap = asMap(action)
            if (actionMap != null) {
                processActionMap(handle, actionMap)
                detectedLightEntityId = detectLightToggleEntity(actionMap)
            } else {
                val actionList = asList(action)
                if (actionList != null) {
                    for (item in actionList) {
                        val itemMap = asMap(item)
                        if (itemMap != null) {
                            processActionMap(handle, itemMap)
                            if (detectedLightEntityId == null) {
                                detectedLightEntityId = detectLightToggleEntity(itemMap)
                            }
                        }
                    }
                }
            }
        }

        // Auto-detect: light.toggle on_press/on_click → Hasper popup takes priority over YAML on_long_press
        if (detectedLightEntityId != null) {
            Log.d(TAG, "Auto-registering light popup long-press for $detectedLightEntityId")
            // Ensure the toggle service action is registered (lambda-based on_click won't have done this)
            NativeBridge.layoutSetClickable(handle)
            NativeBridge.layoutSetServiceAction(handle, "light", "toggle", detectedLightEntityId)
            NativeBridge.layoutBindEntityButton(detectedLightEntityId, "")
            NativeBridge.layoutSetLightPopupAction(handle, detectedLightEntityId)
            return
        }

        // Explicit long press action (non-light buttons, e.g. media player turn_off)
        val longAction = props["on_long_press"]
        if (longAction != null) {
            val longMap = asMap(longAction)
            if (longMap != null) {
                processLongPressAction(handle, longMap)
            }
        }
    }

    /** Returns the entity_id if this action is a light.toggle service call, null otherwise. */
    private fun detectLightToggleEntity(action: Map<*, *>): String? {
        // Direct homeassistant.service format
        val service = asMap(action["homeassistant.service"])
        if (service != null) {
            val svc = service["service"]?.toString() ?: return null
            if (svc != "light.toggle") return null
            val data = asMap(service["data"]) ?: return null
            return data["entity_id"]?.toString()
        }
        // Lambda format: 'id(lc_entity) = "light.xxx"; id(lc_toggle).execute();'
        val lambda = action["lambda"]?.toString()
        if (lambda != null) {
            val match = Regex("""id\(lc_entity\)\s*=\s*"(light\.[^"]+)"""").find(lambda)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    private fun processLongPressAction(handle: Long, action: Map<*, *>) {
        // Light popup: hasper.light_popup: { entity_id: light.xxx }
        val lightPopup = asMap(action["hasper.light_popup"])
        if (lightPopup != null) {
            val entityId = lightPopup["entity_id"]?.toString() ?: return
            NativeBridge.layoutSetClickable(handle)
            NativeBridge.layoutSetLightPopupAction(handle, entityId)
            return
        }

        val service = asMap(action["homeassistant.service"])
        if (service != null) {
            val svc = service["service"]?.toString() ?: return
            val data = asMap(service["data"])
            val entityId = data?.get("entity_id")?.toString() ?: ""
            val parts = svc.split(".", limit = 2)
            val domain = parts.getOrElse(0) { "" }
            val svcName = parts.getOrElse(1) { "" }
            NativeBridge.layoutSetClickable(handle)
            NativeBridge.layoutSetLongPressAction(handle, domain, svcName, entityId)
        }
    }

    private fun processActionMap(handle: Long, action: Map<*, *>) {
        // Page navigation: lvgl.page.show: page_id
        val pageShow = action["lvgl.page.show"]?.toString()
        if (pageShow != null) {
            NativeBridge.layoutSetClickable(handle)
            NativeBridge.layoutSetPageNav(handle, pageShow)
            return
        }

        // HA service call: homeassistant.service: { service: ..., data: { entity_id: ... } }
        val service = asMap(action["homeassistant.service"])
        if (service != null) {
            val svc = service["service"]?.toString() ?: return
            val data = asMap(service["data"])
            val entityId = data?.get("entity_id")?.toString() ?: ""
            val parts = svc.split(".", limit = 2)
            val domain = parts.getOrElse(0) { "" }
            val svcName = parts.getOrElse(1) { "" }
            NativeBridge.layoutSetClickable(handle)
            NativeBridge.layoutSetServiceAction(handle, domain, svcName, entityId)

            // Auto-bind: light/switch/fan/climate toggles → button state tracking
            if (svcName == "toggle" && entityId.isNotEmpty()) {
                NativeBridge.layoutBindEntityButton(entityId, "")
                // The C++ side will use the last widget that called setServiceAction
            }
            return
        }

        // ESPHome-native actions: media_player.play, switch.toggle, etc.
        // Map these to equivalent HA service calls
        for (key in action.keys) {
            val k = key?.toString() ?: continue
            if (k.startsWith("media_player.")) {
                val svcName = k.substringAfter("media_player.")
                if (svcName in listOf("play", "stop", "pause", "toggle", "play_media",
                        "media_play", "media_pause", "media_stop", "media_play_pause",
                        "media_next_track", "media_previous_track")) {
                    val haService = when (svcName) {
                        "play" -> "media_play"
                        "stop" -> "media_stop"
                        "pause" -> "media_pause"
                        "toggle" -> "media_play_pause"
                        else -> svcName
                    }
                    NativeBridge.layoutSetClickable(handle)
                    NativeBridge.layoutSetServiceAction(handle, "media_player", haService, "media_player.speaker")
                    return
                }
            }
            // switch.toggle: <switch_id>
            if (k == "switch.toggle") {
                val switchId = action[k]?.toString() ?: continue
                NativeBridge.layoutSetClickable(handle)
                NativeBridge.layoutSetServiceAction(handle, "switch", "toggle", "switch.$switchId")
                return
            }
        }

        // Then block: can be a list or a single map
        val thenVal = action["then"]
        if (thenVal != null) {
            processActionBranch(handle, thenVal)
        }

        // If block: { if: { condition:..., then:..., else:... } }
        // We can't evaluate conditions, so extract the first service action from either branch
        val ifBlock = asMap(action["if"])
        if (ifBlock != null) {
            // For media_player conditionals (is_idle → play, else → stop), use play_pause toggle
            val ifThen = ifBlock["then"]
            val ifElse = ifBlock["else"]
            if (hasMediaAction(ifThen) || hasMediaAction(ifElse)) {
                NativeBridge.layoutSetClickable(handle)
                NativeBridge.layoutSetServiceAction(handle, "media_player", "media_play_pause", "media_player.speaker")
            } else {
                if (ifThen != null) processActionBranch(handle, ifThen)
            }
        }
    }

    private fun hasMediaAction(branch: Any?): Boolean {
        if (branch == null) return false
        if (branch is String) return branch.startsWith("media_player.")
        val list = asList(branch)
        if (list != null) return list.any { it is String && it.toString().startsWith("media_player.") }
        val map = asMap(branch)
        if (map != null) return map.keys.any { it?.toString()?.startsWith("media_player.") == true }
        return false
    }

    private fun processActionBranch(handle: Long, branch: Any) {
        val branchMap = asMap(branch)
        if (branchMap != null) {
            processActionMap(handle, branchMap)
        } else {
            val branchList = asList(branch)
            if (branchList != null) {
                for (item in branchList) {
                    val itemMap = asMap(item)
                    if (itemMap != null) {
                        processActionMap(handle, itemMap)
                    }
                    // Handle bare string actions like "- media_player.play"
                    if (item is String && item.startsWith("media_player.")) {
                        val haService = when (val svcName = item.substringAfter("media_player.")) {
                            "play" -> "media_play"
                            "stop" -> "media_stop"
                            "pause" -> "media_pause"
                            "toggle" -> "media_play_pause"
                            else -> svcName
                        }
                        NativeBridge.layoutSetClickable(handle)
                        NativeBridge.layoutSetServiceAction(handle, "media_player", haService, "media_player.speaker")
                    }
                }
            }
        }
    }

    /**
     * Extract a homeassistant.service call from on_value/on_change/on_click and bind it
     * to an interactive widget (slider=0, checkbox=1, dropdown=2, roller=3).
     */
    private fun bindWidgetAction(handle: Long, actionProp: Any?, widgetType: Int) {
        if (actionProp == null) return
        val serviceInfo = extractServiceAction(actionProp)
        if (serviceInfo != null) {
            val (domain, service, entityId, dataKey) = serviceInfo
            NativeBridge.layoutSetWidgetAction(handle, domain, service, entityId, dataKey, widgetType)
        }
    }

    /** Walk an action tree (list or map) and find the first homeassistant.service call.
     *  Returns (domain, service, entityId, dataKey) or null. */
    private fun extractServiceAction(action: Any?): ServiceActionInfo? {
        if (action == null) return null
        val actionMap = asMap(action)
        if (actionMap != null) {
            val service = asMap(actionMap["homeassistant.service"])
            if (service != null) {
                val svc = service["service"]?.toString() ?: return null
                val data = asMap(service["data"])
                val entityId = data?.get("entity_id")?.toString() ?: ""
                val parts = svc.split(".", limit = 2)
                val domain = parts.getOrElse(0) { "" }
                val svcName = parts.getOrElse(1) { "" }
                // Try to detect the data key from lambda expressions like "return x;"
                val dataKey = extractDataKey(data, svcName)
                return ServiceActionInfo(domain, svcName, entityId, dataKey)
            }
            // Recurse into then/if blocks
            val thenVal = actionMap["then"]
            if (thenVal != null) {
                val result = extractServiceAction(thenVal)
                if (result != null) return result
            }
            val ifBlock = asMap(actionMap["if"])
            if (ifBlock != null) {
                val result = extractServiceAction(ifBlock["then"])
                if (result != null) return result
            }
        }
        val actionList = asList(action)
        if (actionList != null) {
            for (item in actionList) {
                val result = extractServiceAction(item)
                if (result != null) return result
            }
        }
        return null
    }

    private data class ServiceActionInfo(val domain: String, val service: String, val entityId: String, val dataKey: String)

    /** Detect the data key from service call data (e.g. "temperature" from "temperature: !lambda return x;") */
    private fun extractDataKey(data: Map<*, *>?, serviceName: String): String {
        if (data != null) {
            // First pass: look for lambda expressions that reference x
            for ((key, value) in data) {
                val k = key?.toString() ?: continue
                if (k == "entity_id") continue
                val v = value?.toString() ?: continue
                if (v.contains("return x") || v.contains("return (float)x") || v.contains("!lambda")) {
                    return k
                }
            }
            // Second pass: any non-entity_id key is likely the data key
            for ((key, _) in data) {
                val k = key?.toString() ?: continue
                if (k != "entity_id") return k
            }
        }
        // Fallback: infer from service name
        return when {
            serviceName.contains("temperature") -> "temperature"
            serviceName.contains("brightness") -> "brightness"
            serviceName.contains("volume") -> "volume_level"
            serviceName.contains("position") -> "position"
            serviceName.contains("hvac_mode") -> "hvac_mode"
            else -> "value"
        }
    }

    // ── Style resolution ──

    private fun resolveStyle(props: Map<*, *>): Map<*, *> {
        val styleRef = props["styles"] ?: return props
        val styleName = styleRef.toString()
        val styleDef = styleDefinitions[styleName] ?: run {
            Log.w(TAG, "Style '$styleName' not found (type=${styleRef::class.simpleName})")
            return props
        }
        // Merge: explicit props override style defaults
        val merged = styleDef.toMutableMap()
        for ((key, value) in props) {
            if (key != "styles" && value != null) {
                merged[key] = value
            }
        }
        return merged
    }

    // ── Parsing helpers ──

    private val NAMED_COLORS = mapOf(
        "white" to 0xFFFFFF, "black" to 0x000000, "red" to 0xFF0000,
        "green" to 0x00FF00, "blue" to 0x4488FF, "yellow" to 0xFFFF00,
        "cyan" to 0x00FFFF, "magenta" to 0xFF00FF, "orange" to 0xFFA500,
        "purple" to 0x800080, "pink" to 0xFFC0CB, "gray" to 0x808080,
        "grey" to 0x808080, "lightblue" to 0xADD8E6, "darkblue" to 0x00008B,
        "lightgreen" to 0x90EE90, "darkgreen" to 0x006400,
        "lightgray" to 0xD3D3D3, "lightgrey" to 0xD3D3D3,
        "darkgray" to 0xA9A9A9, "darkgrey" to 0xA9A9A9,
        "silver" to 0xC0C0C0, "gold" to 0xFFD700, "brown" to 0xA52A2A,
        "fuchsia" to 0xFF00FF, "aqua" to 0x00FFFF, "lime" to 0x00FF00,
        "navy" to 0x000080, "teal" to 0x008080, "maroon" to 0x800000,
        "olive" to 0x808000, "coral" to 0xFF7F50, "salmon" to 0xFA8072,
        "tomato" to 0xFF6347, "turquoise" to 0x40E0D0, "violet" to 0xEE82EE,
        "indigo" to 0x4B0082, "ivory" to 0xFFFFF0, "khaki" to 0xF0E68C,
        "lavender" to 0xE6E6FA, "lemon" to 0xFFF44F, "tan" to 0xD2B48C,
        "wheat" to 0xF5DEB3, "crimson" to 0xDC143C, "chartreuse" to 0x7FFF00,
    )

    private fun parseColor(value: Any?): Int {
        if (value == null) return 0
        val str = value.toString().trim()
        return when {
            str.startsWith("0x") || str.startsWith("0X") ->
                str.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: 0
            str.startsWith("#") ->
                str.removePrefix("#").toIntOrNull(16) ?: 0
            else -> NAMED_COLORS[str.lowercase()] ?: str.toIntOrNull() ?: 0
        }
    }

    private fun parseOpa(value: Any?): Int {
        if (value == null) return 255 // default COVER
        val str = value.toString().trim()
        return when (str.uppercase()) {
            "TRANSP" -> 0
            "COVER" -> 255
            else -> {
                if (str.endsWith("%")) {
                    val pct = str.removeSuffix("%").trim().toIntOrNull() ?: 100
                    (pct * 255 / 100).coerceIn(0, 255)
                } else {
                    str.toIntOrNull() ?: 255
                }
            }
        }
    }

    private fun parseAlign(value: String?): Int {
        if (value == null) return 0
        return ALIGN_MAP[value.uppercase()] ?: 0
    }

    /** Parse font name to a size. Positive = text font, negative = icon (MDI) font.
     *  E.g. "montserrat_22" → 22, "icon_font_55" → -48, "iconfont_small" → -28 */
    private fun parseFontSize(fontName: String?): Int {
        if (fontName == null) return defaultFontSize
        // Check font definitions extracted from font: section first
        val mapped = fontSizeMap[fontName]
        if (mapped != null) return mapped
        // Fallback: infer from name
        val lower = fontName.lowercase()
        val isIcon = lower.contains("icon") || lower.contains("mdi")
        val match = Regex("(\\d+)").find(fontName)
        val size = match?.groupValues?.get(1)?.toIntOrNull() ?: if (isIcon) 28 else defaultFontSize
        return if (isIcon) -size else size
    }

    /** Parse grid track definitions like [FR(1), FR(1), FR(1)] or [100, 200].
     *  FR(n) maps to LV_GRID_FR(n) which is (LV_COORD_MAX - n - 99) in LVGL 8.3 */
    private fun parseGridTrack(items: List<*>?): IntArray {
        if (items == null) return intArrayOf()
        return items.mapNotNull { item ->
            val str = item.toString().trim()
            val frMatch = Regex("""FR\((\d+)\)""", RegexOption.IGNORE_CASE).find(str)
            if (frMatch != null) {
                val n = frMatch.groupValues[1].toInt()
                // LV_GRID_FR(x) = LV_COORD_MAX - 100 + x  (LVGL 8.3)
                8191 - 100 + n // LV_COORD_MAX = (1 << 13) - 1 = 8191
            } else {
                str.toIntOrNull()
            }
        }.toIntArray()
    }

    private fun parseGridAlign(value: String?, default: Int = 3): Int {
        if (value == null) return default
        return when (value.uppercase()) {
            "START" -> 0
            "CENTER" -> 1
            "END" -> 2
            "STRETCH" -> 3
            else -> 0
        }
    }

    /** Parse a size value: pixels (int), percentage ("100%"), or SIZE_CONTENT.
     *  Encoding: >0 = pixels, -1..-1000 = percentage (negated), -1001 = SIZE_CONTENT, 0 = unset */
    private fun parseSize(value: Any?): Int {
        if (value == null) return 0
        if (value is Number) return value.toInt()
        val str = value.toString().trim()
        if (str.equals("SIZE_CONTENT", ignoreCase = true)) return -1001
        if (str.endsWith("%")) {
            val pct = str.removeSuffix("%").trim().toIntOrNull()
            if (pct != null && pct in 1..1000) return -pct
        }
        return str.toIntOrNull() ?: 0
    }

    private fun asInt(value: Any?, default: Int = 0): Int {
        return (value as? Number)?.toInt() ?: default
    }

    private fun asMap(value: Any?): Map<*, *>? = value as? Map<*, *>

    /** Extract the `id:` of a widget definition, e.g. `{obj: {id: conn_bar, ...}}` → "conn_bar". */
    private fun topLayerWidgetId(widgetDef: Any?): String? {
        val m = asMap(widgetDef) ?: return null
        if (m.containsKey("id")) return m["id"]?.toString()
        for (v in m.values) {
            val inner = asMap(v) ?: continue
            val id = inner["id"]?.toString()
            if (!id.isNullOrEmpty()) return id
        }
        return null
    }

    private fun asList(value: Any?): List<*>? = value as? List<*>
}
