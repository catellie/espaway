package se.petersson.hasper

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

data class LayoutInfo(
    val id: String,
    val name: String,
    val fileName: String,
    val isBuiltin: Boolean = false
)

class LayoutManager(private val context: Context) {

    companion object {
        private const val TAG = "Hasper-Layout"
        private const val PREFS_NAME = "hasper_layouts"
        private const val KEY_ACTIVE = "active_layout_id"
        private const val BUILTIN_ID = "builtin_demo"
        private const val LAYOUT_DIR = "layouts"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val layoutDir = File(context.filesDir, LAYOUT_DIR).also { it.mkdirs() }

    val activeLayoutId: String
        get() = prefs.getString(KEY_ACTIVE, BUILTIN_ID) ?: BUILTIN_ID

    fun setActiveLayoutId(id: String) {
        prefs.edit().putString(KEY_ACTIVE, id).apply()
    }

    fun getLayouts(): List<LayoutInfo> {
        val list = mutableListOf<LayoutInfo>()

        // Built-in demo layout
        list.add(LayoutInfo(BUILTIN_ID, "Demo Panel", "esp-display.yaml", isBuiltin = true))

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

    fun removeLayout(layoutId: String): Boolean {
        if (layoutId == BUILTIN_ID) return false
        val file = File(layoutDir, layoutId)
        val deleted = file.delete()
        if (deleted && activeLayoutId == layoutId) {
            setActiveLayoutId(BUILTIN_ID)
        }
        return deleted
    }

    fun getLayoutContent(layoutId: String): String? {
        return if (layoutId == BUILTIN_ID) {
            try {
                context.assets.open("esp-display.yaml").bufferedReader().readText()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load bundled YAML: ${e.message}")
                null
            }
        } else {
            val file = File(layoutDir, layoutId)
            if (file.exists()) file.readText() else null
        }
    }

    private fun migrateIfNeeded(legacyFile: File) {
        val target = File(layoutDir, "panel.yaml")
        if (!target.exists()) {
            legacyFile.copyTo(target)
            Log.i(TAG, "Migrated legacy panel.yaml to layouts/")
            if (activeLayoutId == BUILTIN_ID) {
                setActiveLayoutId("panel.yaml")
            }
        }
        legacyFile.delete()
    }
}
