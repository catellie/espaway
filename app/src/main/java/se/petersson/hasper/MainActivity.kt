package se.petersson.hasper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PorterDuff
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
import kotlin.math.abs
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import se.petersson.hasper.databinding.ActivityMainBinding
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "Hasper-Main"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var layoutManager: LayoutManager
    private var currentLayoutId: String? = null
    private var clockWidgetIds = listOf("lbl_time")
    private var activeSnackbar: Snackbar? = null
    private lateinit var settings: HasperSettings
    private val viewModel: PanelViewModel by viewModels()
    private val demoMedia = DemoMediaController()
    private val demoEntityStates = mutableMapOf<String, String>() // entityId → "on"/"off"
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        private val fmt = SimpleDateFormat("HH:mm", Locale.ROOT)
        override fun run() {
            val time = fmt.format(Date())
            for (wid in clockWidgetIds) {
                NativeBridge.updateWidgetText(wid, time)
            }
            clockHandler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        settings = HasperSettings(this)

        // Redirect to settings if not configured
        if (!viewModel.isConfigured) {
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        layoutManager = LayoutManager(this)

        // If active layout is hidden (e.g. demo turned off), fall back to first visible
        val visibleLayouts = layoutManager.getLayouts(includeBuiltins = settings.showDemoLayouts)
        if (visibleLayouts.none { it.id == layoutManager.activeLayoutId } && visibleLayouts.isNotEmpty()) {
            layoutManager.setActiveLayoutId(visibleLayouts.first().id)
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Detect intended resolution from YAML before initializing LVGL
        val yamlContent = layoutManager.getLayoutContent(layoutManager.activeLayoutId)
        val (lvglW, lvglH) = if (yamlContent != null) {
            layoutManager.detectResolution(yamlContent)
        } else {
            Pair(480, 480)
        }
        binding.lvglSurface.initialize(lvglW, lvglH)

        // Load and parse YAML layout
        loadLayout()

        // Wire LVGL widget actions to HA
        binding.lvglSurface.onAction = { type, entityId, domain, service, data ->
            val entityKnown = entityId.isNotEmpty() && viewModel.getEntityState(entityId) != null
            when (type) {
                "toggle" -> {
                    if (entityKnown) {
                        Log.i(TAG, "Toggling $entityId")
                        viewModel.toggleEntity(entityId)
                    } else if (demoMedia.handleAction(domain.ifEmpty { entityId.substringBefore(".") }, service.ifEmpty { "toggle" }, entityId)) {
                        // handled by demo media
                    } else {
                        Log.i(TAG, "Demo toggle $entityId")
                        demoToggleEntity(entityId)
                    }
                }
                "call_service" -> {
                    if (entityKnown) {
                        Log.i(TAG, "Calling $domain.$service on $entityId")
                        viewModel.callService(domain, service, entityId)
                    } else if (demoMedia.handleAction(domain, service, entityId)) {
                        // handled by demo media
                    } else {
                        Log.i(TAG, "Demo call_service $domain.$service on $entityId (entity not in HA)")
                    }
                }
                "set_value" -> {
                    Log.i(TAG, "Set value $domain.$service on $entityId data=$data")
                    val serviceData = mutableMapOf<String, Any>()
                    // Parse key=value pairs separated by &
                    for (pair in data.split("&")) {
                        val kv = pair.split("=", limit = 2)
                        if (kv.size == 2) {
                            val key = kv[0]
                            val value = kv[1]
                            // Try numeric conversion (int first, then double, then string)
                            serviceData[key] = value.toIntOrNull()
                                ?: value.toDoubleOrNull()
                                ?: value
                        }
                    }
                    viewModel.callService(domain, service, entityId, serviceData)
                }
            }
        }

        // Start clock updates
        clockRunnable.run()

        // Connect to HA
        viewModel.connectIfConfigured()

        // Set indicator icon based on connection mode
        fun updateIndicatorIcon(isEspHome: Boolean) {
            if (isEspHome) {
                binding.connectionIndicator.setImageResource(R.drawable.ic_esphome)
            } else {
                binding.connectionIndicator.setImageResource(R.drawable.circle_indicator)
            }
        }

        // Observe connection state from both HA and ESPHome
        fun observeConnectionState(state: HAWebSocketClient.ConnectionState, prefix: String) {
            val status = when (state) {
                is HAWebSocketClient.ConnectionState.Disconnected -> "$prefix: Disconnected"
                is HAWebSocketClient.ConnectionState.Connecting -> "$prefix: Connecting..."
                is HAWebSocketClient.ConnectionState.Authenticating -> "$prefix: Authenticating..."
                is HAWebSocketClient.ConnectionState.Connected -> "$prefix: Connected"
                is HAWebSocketClient.ConnectionState.Error -> "$prefix: ${state.message}"
            }
            Log.d(TAG, status)
            NativeBridge.updateStatusText(status)
            val colorRes = when (state) {
                is HAWebSocketClient.ConnectionState.Connected -> R.color.accent_green
                is HAWebSocketClient.ConnectionState.Connecting,
                is HAWebSocketClient.ConnectionState.Authenticating -> R.color.accent
                else -> R.color.error
            }
            val color = ContextCompat.getColor(this@MainActivity, colorRes)
            binding.connectionIndicator.setColorFilter(color, PorterDuff.Mode.SRC_IN)
        }

        // Update indicator icon when connection mode changes
        updateIndicatorIcon(viewModel.connectionMode.value == PanelViewModel.ConnectionMode.ESPHOME_NATIVE)
        lifecycleScope.launch {
            viewModel.connectionMode.collect { mode ->
                updateIndicatorIcon(mode == PanelViewModel.ConnectionMode.ESPHOME_NATIVE)
            }
        }

        lifecycleScope.launch {
            viewModel.connectionState.collect { state ->
                if (viewModel.connectionMode.value == PanelViewModel.ConnectionMode.HA_WEBSOCKET) {
                    observeConnectionState(state, "HA")
                }
            }
        }
        lifecycleScope.launch {
            viewModel.espConnectionState.collect { state ->
                if (viewModel.connectionMode.value == PanelViewModel.ConnectionMode.ESPHOME_NATIVE) {
                    observeConnectionState(state, "ESPHome")
                }
            }
        }

        // For media players, build a richer display string from attributes
        fun mediaDisplayText(entity: HAWebSocketClient.EntityState): String? {
            if (!entity.entityId.startsWith("media_player.")) return null
            if (entity.state != "playing" && entity.state != "paused") return null
            val title = entity.attributes["media_title"]?.toString()
            val app = entity.attributes["app_name"]?.toString()
            return when {
                !title.isNullOrBlank() && !app.isNullOrBlank() -> "$app: $title"
                !title.isNullOrBlank() -> title
                !app.isNullOrBlank() -> "${entity.state} · $app"
                else -> null
            }
        }

        fun pushEntityState(entity: HAWebSocketClient.EntityState) {
            NativeBridge.updateEntityState(entity.entityId, entity.state)
            mediaDisplayText(entity)?.let {
                NativeBridge.updateEntityDisplayText(entity.entityId, it)
            }
        }

        // Push entity state changes to LVGL (HA path)
        lifecycleScope.launch {
            viewModel.wsClient.events.collect { entity ->
                if (viewModel.connectionMode.value == PanelViewModel.ConnectionMode.HA_WEBSOCKET) {
                    pushEntityState(entity)
                }
            }
        }

        // Push entity state changes to LVGL (ESPHome path)
        lifecycleScope.launch {
            viewModel.espClient.events.collect { entity ->
                if (viewModel.connectionMode.value == PanelViewModel.ConnectionMode.ESPHOME_NATIVE) {
                    pushEntityState(entity)
                }
            }
        }

        // Push bulk state load (HA) — debounced to avoid re-pushing all states on every individual update
        @OptIn(FlowPreview::class)
        lifecycleScope.launch {
            viewModel.entityStates.debounce(500).collect { states ->
                if (states.isNotEmpty() && viewModel.connectionMode.value == PanelViewModel.ConnectionMode.HA_WEBSOCKET) {
                    Log.i(TAG, "Pushing ${states.size} HA entity states to LVGL")
                    for ((_, entity) in states) {
                        pushEntityState(entity)
                    }
                }
            }
        }

        // Push bulk state load (ESPHome) — debounced
        @OptIn(FlowPreview::class)
        lifecycleScope.launch {
            viewModel.espEntityStates.debounce(500).collect { states ->
                if (states.isNotEmpty() && viewModel.connectionMode.value == PanelViewModel.ConnectionMode.ESPHOME_NATIVE) {
                    Log.i(TAG, "Pushing ${states.size} ESPHome entity states to LVGL")
                    for ((_, entity) in states) {
                        pushEntityState(entity)
                    }
                }
            }
        }

        // Title bar gestures: long press → settings, swipe left/right → switch layout
        val titleBarGesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                if (abs(dx) > 100 && abs(velocityX) > 200) {
                    val layouts = layoutManager.getLayouts(includeBuiltins = settings.showDemoLayouts)
                    val currentIdx = layouts.indexOfFirst { it.id == layoutManager.activeLayoutId }
                    if (currentIdx < 0) return false
                    val nextIdx = if (dx < 0) {
                        (currentIdx + 1) % layouts.size
                    } else {
                        (currentIdx - 1 + layouts.size) % layouts.size
                    }
                    switchToLayout(layouts[nextIdx].id)
                    return true
                }
                return false
            }
        })
        binding.titleBar.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            titleBarGesture.onTouchEvent(event)
            true
        }

        // Back key: navigate back in LVGL, or exit if on home page
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!NativeBridge.navigateBack()) {
                    // Already on home page — exit the app
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun loadLayout() {
        val layoutId = layoutManager.activeLayoutId
        currentLayoutId = layoutId
        val yamlContent = layoutManager.getLayoutContent(layoutId)
        if (yamlContent == null) {
            Log.e(TAG, "Failed to load layout: $layoutId")
            return
        }

        Log.i(TAG, "Loading layout: $layoutId")
        updateTitleBar(layoutId)
        try {
            val warnings: List<String>
            if (yamlContent.contains("\nlvgl:") || yamlContent.startsWith("lvgl:")) {
                val parser = YamlLayoutParser()
                warnings = parser.parse(yamlContent)
                clockWidgetIds = parser.timeWidgetIds.ifEmpty { listOf("lbl_time") }
                // Push demo data so pages look populated without a real HA connection
                parser.pushDemoData()
            } else if (yamlContent.contains("\ndisplay:") && yamlContent.contains("lambda:")) {
                val parser = DisplayLambdaParser()
                warnings = parser.parse(yamlContent)
                clockWidgetIds = parser.timeWidgetIds.ifEmpty { listOf("lbl_time") }
                parser.pushDemoData()
            } else {
                Log.e(TAG, "Unknown layout format in $layoutId")
                warnings = listOf("Unknown layout format in $layoutId")
            }
            for (w in warnings) {
                WarningLog.add(w)
            }
            if (warnings.isNotEmpty()) {
                showSnackbar(getString(R.string.parse_warnings, warnings.size))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Layout parse error: ${e.message}", e)
            WarningLog.add("Parse error: ${e.message}")
            showSnackbar(getString(R.string.parse_error, e.message?.take(80)))
        }
    }

    private fun updateTitleBar(layoutId: String) {
        val layouts = layoutManager.getLayouts(includeBuiltins = settings.showDemoLayouts)
        val name = layouts.find { it.id == layoutId }?.name ?: layoutId
        binding.txtLayoutName.text = name
    }

    private fun switchToLayout(layoutId: String) {
        if (layoutId == currentLayoutId) return
        Log.i(TAG, "Switching layout from $currentLayoutId to $layoutId")
        dismissSnackbar()
        WarningLog.clear()
        layoutManager.setActiveLayoutId(layoutId)
        binding.loadingOverlay.visibility = android.view.View.VISIBLE
        binding.lvglSurface.onPause()
        binding.root.post {
            val yaml = layoutManager.getLayoutContent(layoutId)
            val (w, h) = if (yaml != null) layoutManager.detectResolution(yaml) else Pair(480, 480)
            binding.lvglSurface.reinitializeAndReload(w, h) {
                loadLayout()
                binding.loadingOverlay.visibility = android.view.View.GONE
            }
            viewModel.pushAllEntityStates()
            clockRunnable.run()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized && ::layoutManager.isInitialized) {
            val newLayoutId = layoutManager.activeLayoutId
            if (currentLayoutId != null && currentLayoutId != newLayoutId) {
                switchToLayout(newLayoutId)
            } else {
                binding.lvglSurface.onResume()
            }
            clockRunnable.run()
        }
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockRunnable)
        if (::binding.isInitialized) {
            binding.lvglSurface.onPause()
        }
        demoMedia.stop()
    }

    private fun demoToggleEntity(entityId: String) {
        val current = demoEntityStates[entityId] ?: "off"
        val next = if (current == "on") "off" else "on"
        demoEntityStates[entityId] = next
        NativeBridge.updateEntityState(entityId, next)
    }

    private fun dismissSnackbar() {
        activeSnackbar?.dismiss()
        activeSnackbar = null
    }

    private fun showSnackbar(message: String) {
        dismissSnackbar()
        val snackbar = Snackbar.make(binding.root, message, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.btn_dismiss) { activeSnackbar = null }
        activeSnackbar = snackbar
        snackbar.show()
        // Long-press on the snackbar text area opens the warning log dialog
        val snackbarView = snackbar.view
        val textView = snackbarView.findViewById<android.widget.TextView>(
            com.google.android.material.R.id.snackbar_text
        )
        textView?.setOnLongClickListener {
            showWarningLogDialog()
            true
        }
    }

    private fun showWarningLogDialog() {
        val entries = WarningLog.getAll()
        if (entries.isEmpty()) return
        val items = entries.reversed().map { it.toString() }.toTypedArray()
        AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(getString(R.string.warning_log_title, entries.size))
            .setItems(items) { _, which ->
                val text = items[which]
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clip.setPrimaryClip(ClipData.newPlainText("Hasper Warning", text))
                Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_clear) { _, _ -> WarningLog.clear() }
            .show()
    }
}
