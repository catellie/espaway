package se.petersson.hasper

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import java.io.File

data class LayoutInfo(
    val id: String,
    val name: String,
    val fileName: String,
    val isBuiltin: Boolean = false
)

class LayoutManager(private val context: Context) {

    companion object {
        private const val TAG = "ESPAway-Layout"
        private const val PREFS_NAME = "hasper_layouts"
        private const val KEY_ACTIVE = "active_layout_id"
        private const val LAYOUT_DIR = "layouts"

        private val BUILTINS = listOf(
            LayoutInfo("builtin_demo", "Demo Panel", "esp-display.yaml", isBuiltin = true),
            LayoutInfo("builtin_wall_panel", "Wall Panel (12 pages)", "demo_wall_panel.yaml", isBuiltin = true),
            LayoutInfo("builtin_smart_home", "Smart Home Dashboard", "demo_smart_home.yaml", isBuiltin = true),
        )
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val layoutDir = File(context.filesDir, LAYOUT_DIR).also { it.mkdirs() }

    val activeLayoutId: String
        get() {
            val id = prefs.getString(KEY_ACTIVE, BUILTINS[0].id) ?: BUILTINS[0].id
            // If the stored ID no longer resolves (e.g. removed builtin), fall back
            if (findBuiltin(id) == null && !File(layoutDir, id).exists()) {
                Log.w(TAG, "Active layout '$id' not found, falling back to ${BUILTINS[0].id}")
                return BUILTINS[0].id
            }
            return id
        }

    fun setActiveLayoutId(id: String) {
        prefs.edit { putString(KEY_ACTIVE, id) }
    }

    fun getLayouts(includeBuiltins: Boolean = true): List<LayoutInfo> {
        val list = mutableListOf<LayoutInfo>()

        // Built-in demo layouts
        if (includeBuiltins) list.addAll(BUILTINS)

        // Migrated legacy panel.yaml (from before LayoutManager existed)
        val legacyFile = File(context.filesDir, "panel.yaml")
        if (legacyFile.exists()) {
            migrateIfNeeded(legacyFile)
        }

        // Imported layouts
        layoutDir.listFiles()?.filter { it.extension == "yaml" || it.extension == "yml" }?.forEach { file ->
            val name = file.nameWithoutExtension
                .replace("_", " ").replace("-", " ")
                .replaceFirstChar { it.uppercase() }
            list.add(LayoutInfo(file.name, name, file.name))
        }

        return list
    }

    fun importLayout(uri: Uri, displayName: String?): LayoutInfo? {
        return try {
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                ?: return null

            // Validate that the YAML contains a supported layout section
            val hasLvgl = content.contains("\nlvgl:") || content.startsWith("lvgl:")
            val hasDisplayLambda = content.contains("\ndisplay:") && content.contains("lambda:")
            if (!hasLvgl && !hasDisplayLambda) {
                Log.e(TAG, "YAML contains neither lvgl: nor display: lambda section")
                return null
            }

            val baseName = displayName?.substringBeforeLast(".")
                ?: "layout_${System.currentTimeMillis()}"
            val sanitized = baseName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            var fileName = "$sanitized.yaml"

            // Avoid collisions
            var counter = 1
            while (File(layoutDir, fileName).exists()) {
                fileName = "${sanitized}_$counter.yaml"
                counter++
            }

            val file = File(layoutDir, fileName)
            file.writeText(content)

            val name = file.nameWithoutExtension
                .replace("_", " ").replace("-", " ")
                .replaceFirstChar { it.uppercase() }

            Log.i(TAG, "Imported layout: $fileName")
            LayoutInfo(fileName, name, fileName)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import layout: ${e.message}", e)
            null
        }
    }

    /**
     * Import a YAML layout fetched from the ESPHome dashboard.
     * Overwrites if a file with the same name already exists.
     */
    fun importFromDashboard(fileName: String, yamlContent: String): LayoutInfo? {
        val hasLvgl = yamlContent.contains("\nlvgl:") || yamlContent.startsWith("lvgl:")
        val hasDisplayLambda = yamlContent.contains("\ndisplay:") && yamlContent.contains("lambda:")
        if (!hasLvgl && !hasDisplayLambda) {
            Log.e(TAG, "Dashboard YAML contains neither lvgl: nor display: lambda section")
            return null
        }

        val sanitized = fileName.substringBeforeLast(".")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_") + ".yaml"
        val file = File(layoutDir, sanitized)
        file.writeText(yamlContent)

        val name = file.nameWithoutExtension
            .replace("_", " ").replace("-", " ")
            .replaceFirstChar { it.uppercase() }

        Log.i(TAG, "Imported from dashboard: $sanitized (${yamlContent.length} chars)")
        return LayoutInfo(sanitized, name, sanitized)
    }

    private fun findBuiltin(layoutId: String) = BUILTINS.find { it.id == layoutId }

    fun removeLayout(layoutId: String): Boolean {
        if (findBuiltin(layoutId) != null) return false
        val file = File(layoutDir, layoutId)
        val deleted = file.delete()
        if (deleted && activeLayoutId == layoutId) {
            setActiveLayoutId(BUILTINS[0].id)
        }
        return deleted
    }

    fun getLayoutContent(layoutId: String): String? {
        val builtin = findBuiltin(layoutId)
        return if (builtin != null) {
            try {
                context.assets.open(builtin.fileName).bufferedReader().readText()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load bundled YAML: ${e.message}")
                null
            }
        } else {
            val file = File(layoutDir, layoutId)
            if (file.exists()) file.readText() else null
        }
    }

    /**
     * Detect the intended display resolution from a YAML layout.
     * Returns (width, height) — defaults to 480x480 if not detectable.
     */
    fun detectResolution(yamlContent: String): Pair<Int, Int> {
        // Look for substitutions that hint at the display size
        val contentHeight = Regex("""page_content_height:\s*(\d+)""").find(yamlContent)
            ?.groupValues?.get(1)?.toIntOrNull()
        val taskbarHeight = Regex("""taskbar_height:\s*(\d+)""").find(yamlContent)
            ?.groupValues?.get(1)?.toIntOrNull()

        if (contentHeight != null && taskbarHeight != null) {
            // Common pattern: content + taskbar + margins ≈ display height
            // For 720x720 panels: 600 + 50 + margins = ~720
            val estimated = contentHeight + taskbarHeight + 70 // typical margin
            val size = when {
                estimated in 400..520 -> 480
                estimated in 600..780 -> 720
                estimated in 780..1024 -> 800
                else -> estimated
            }
            Log.i(TAG, "Detected resolution ${size}x${size} from content=$contentHeight taskbar=$taskbarHeight")
            return Pair(size, size)
        }

        // Check for known display models
        if (yamlContent.contains("WAVESHARE-P4-86") || yamlContent.contains("image_resize: 718x718")) {
            Log.i(TAG, "Detected 720x720 from display model")
            return Pair(720, 720)
        }

        // M5Stack Tab5: sidebar width 192 + content width 1080 = 1272 ≈ 1280
        if (yamlContent.contains("width: 1080") && yamlContent.contains("width: 192")) {
            Log.i(TAG, "Detected 1280x800 from M5Stack Tab5 layout")
            return Pair(1280, 800)
        }

        // Check for display: dimensions: width/height (display lambda layouts)
        val dimMatch = Regex("""dimensions:\s*\n\s+width:\s*(\d{2,4})\s*\n\s+height:\s*(\d{2,4})""")
            .find(yamlContent)
        if (dimMatch != null) {
            val w = dimMatch.groupValues[1].toInt()
            val h = dimMatch.groupValues[2].toInt()
            if (w in 100..2000 && h in 100..2000) {
                Log.i(TAG, "Detected resolution ${w}x${h} from display dimensions")
                return Pair(w, h)
            }
        }

        return Pair(480, 480) // default
    }

    private fun migrateIfNeeded(legacyFile: File) {
        val target = File(layoutDir, "panel.yaml")
        if (!target.exists()) {
            legacyFile.copyTo(target)
            Log.i(TAG, "Migrated legacy panel.yaml to layouts/")
            if (activeLayoutId == BUILTINS[0].id) {
                setActiveLayoutId("panel.yaml")
            }
        }
        legacyFile.delete()
    }
}
