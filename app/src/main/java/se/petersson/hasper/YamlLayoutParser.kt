package se.petersson.hasper

import android.util.Log
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class YamlLayoutParser {

    companion object {
        private const val TAG = "Hasper-YAML"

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

    // Warnings for unparsed or partially parsed lambdas
    private val _warnings = mutableListOf<String>()

    fun parse(yamlContent: String): List<String> {
        // Preprocess: strip !lambda, !secret, !include tags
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

        // Extract sensor → entity_id mappings
        extractSensorMappings(root)

        // Extract style definitions
        extractStyles(root)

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
        for (page in pages) {
            val pageMap = asMap(page) ?: continue
            val id = pageMap["id"]?.toString() ?: continue
            val bgColor = parseColor(pageMap["bg_color"])
            NativeBridge.layoutCreatePage(id, bgColor)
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

        // Pass 3: Register entity bindings
        registerEntityBindings()

        // Finalize
        NativeBridge.layoutFinalize("page_home")
        Log.i(TAG, "Layout loaded: ${pages.size} pages, ${widgetEntityBindings.size} entity bindings, ${_warnings.size} warnings")
        return _warnings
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
                        if (bindingsAfter == bindingsBefore) {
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
        // Pattern 1: str_sprintf("FORMAT", id(sensor).state)
        // For single-value: "%.1f°" or "%.0f%%" or "%.0f W" etc.
        val sprintfMatch = Regex("""str_sprintf\("([^"]+)",\s*id\(\w+\)\.state\)""").find(lambda)
        if (sprintfMatch != null) {
            widgetFormatHints[widgetId] = sprintfMatch.groupValues[1]
            Log.d(TAG, "  Format hint for $widgetId: ${sprintfMatch.groupValues[1]}")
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

        // Pattern 5: Motion sensor icons — lv_label_set_text(id(ICON), motion ? "\uF554" : "\uF506")
        val motionIconPattern = Regex("""lv_label_set_text\(id\((\w+)\),\s*\w+\s*\?\s*"\\uF554"\s*:\s*"\\uF506"\)""")
        for (match in motionIconPattern.findAll(lambda)) {
            val iconWidgetId = match.groupValues[1]
            val blockBefore = lambda.substring(0, match.range.first)
            val lastAuto = Regex("""auto\*?\s+(\w+)\s*=\s*id\((\w+)\)""").findAll(blockBefore).lastOrNull()
            if (lastAuto != null) {
                val sensorId = lastAuto.groupValues[2]
                val entityId = sensorEntityMap[sensorId] ?: continue
                val entities = iconEntityBindings.getOrPut(iconWidgetId) { mutableListOf() }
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

        // Media summary: extract entity→room name from playing count lambda
        // Pattern: id(mp_X).state == "playing") { playing++; who = "Name"; }
        val mediaSummaryPattern = Regex("""id\((\w+)\)\.(?:has_state\(\)\s*&&\s*(?:id\(\1\)\.)?state\s*==\s*"(?:playing|on)"\))\s*\{\s*playing\+\+;\s*who\s*=\s*"([^"]+)"""")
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

    private fun processWidget(parentHandle: Long, widgetDef: Any?) {
        val m = asMap(widgetDef) ?: return

        when {
            m.containsKey("obj") -> processObj(parentHandle, asMap(m["obj"]) ?: return)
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
        val width = asInt(resolved["width"])
        val height = asInt(resolved["height"])
        val bgColor = parseColor(resolved["bg_color"])
        val bgOpa = parseOpa(resolved["bg_opa"])
        val radius = asInt(resolved["radius"])
        val borderWidth = asInt(resolved["border_width"], -1)
        val borderColor = parseColor(resolved["border_color"])
        val padAll = asInt(resolved["pad_all"], -1)
        val align = parseAlign(resolved["align"]?.toString())

        val handle = NativeBridge.layoutCreateObj(
            parentHandle, x, y, width, height,
            bgColor, bgOpa, radius, borderWidth, borderColor, padAll, align
        )

        // Widget ID
        val id = resolved["id"]?.toString()
        if (id != null) {
            NativeBridge.layoutSetWidgetId(handle, id)
        }

        // Flex layout
        val layout = asMap(resolved["layout"])
        val flexFlowStr = layout?.get("flex_flow")?.toString()
        if (flexFlowStr != null) {
            val flow = FLEX_FLOW_MAP[flexFlowStr] ?: -1
            if (flow >= 0) NativeBridge.layoutSetFlex(handle, flow)
        }

        // Scrollbar
        val scrollMode = resolved["scrollbar_mode"]?.toString()?.lowercase()
        when (scrollMode) {
            "off" -> NativeBridge.layoutSetScrollbarOff(handle)
            "auto", "on", "active" -> NativeBridge.layoutSetScrollable(handle)
            else -> {
                // Flex COLUMN containers default to scrollable (LVGL/ESPHome behavior)
                if (flexFlowStr == "COLUMN") NativeBridge.layoutSetScrollable(handle)
            }
        }

        // Actions (on_press, on_click)
        processActions(handle, resolved)

        // Recurse into children
        val children = asList(resolved["widgets"])
        if (children != null) {
            val id = resolved["id"]?.toString() ?: "anon"
            Log.d(TAG, "  obj $id: ${children.size} children, w=$width h=$height flex=${asMap(resolved["layout"])?.get("flex_flow")} scroll=$scrollMode")
            for (child in children) {
                processWidget(handle, child)
            }
        }
    }

    private fun processLabel(parentHandle: Long, props: Map<*, *>) {
        val text = props["text"]?.toString() ?: ""
        val textColor = parseColor(props["text_color"])
        val fontSize = parseFontSize(props["text_font"]?.toString())
        val align = parseAlign(props["align"]?.toString())
        val x = asInt(props["x"])
        val y = asInt(props["y"])

        val handle = NativeBridge.layoutCreateLabel(
            parentHandle, text, textColor, fontSize, align, x, y
        )

        val id = props["id"]?.toString()
        if (id != null) {
            NativeBridge.layoutSetWidgetId(handle, id)
        }
    }

    private fun processActions(handle: Long, props: Map<*, *>) {
        val action = props["on_press"] ?: props["on_click"] ?: return
        val actionMap = asMap(action) ?: return
        processActionMap(handle, actionMap)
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

        // Then-list: { then: [...] }
        val thenList = asList(action["then"])
        if (thenList != null) {
            for (item in thenList) {
                val itemMap = asMap(item)
                if (itemMap != null) {
                    processActionMap(handle, itemMap)
                }
            }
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

    private fun parseColor(value: Any?): Int {
        if (value == null) return 0
        val str = value.toString()
        return when {
            str.startsWith("0x") || str.startsWith("0X") ->
                str.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: 0
            str.startsWith("#") ->
                str.removePrefix("#").toIntOrNull(16) ?: 0
            else -> str.toIntOrNull() ?: 0
        }
    }

    private fun parseOpa(value: Any?): Int {
        if (value == null) return 255 // default COVER
        return when (value.toString().uppercase()) {
            "TRANSP" -> 0
            "COVER" -> 255
            else -> value.toString().toIntOrNull() ?: 255
        }
    }

    private fun parseAlign(value: String?): Int {
        if (value == null) return 0
        return ALIGN_MAP[value.uppercase()] ?: 0
    }

    private fun parseFontSize(fontName: String?): Int {
        if (fontName == null) return 14
        // Extract number from "roboto_14", "roboto_28", etc.
        val match = Regex("(\\d+)$").find(fontName)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 14
    }

    private fun asInt(value: Any?, default: Int = 0): Int {
        return (value as? Number)?.toInt() ?: default
    }

    @Suppress("UNCHECKED_CAST")
    private fun asMap(value: Any?): Map<*, *>? = value as? Map<*, *>

    @Suppress("UNCHECKED_CAST")
    private fun asList(value: Any?): List<*>? = value as? List<*>
}
