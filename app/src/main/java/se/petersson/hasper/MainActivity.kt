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
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ESPAway-Main"
        private const val HISTORY_REFRESH_MS = 60 * 60 * 1000L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var layoutManager: LayoutManager
    private var currentLayoutId: String? = null
    private var clockWidgetIds = listOf("lbl_time")
    private var lightDialogStrings = mapOf<String, String>()
    private var activeSnackbar: Snackbar? = null
    private var activeLightSheet: com.google.android.material.bottomsheet.BottomSheetDialog? = null
    private lateinit var settings: HasperSettings
    private val viewModel: PanelViewModel by viewModels()
    private val demoMedia = DemoMediaController()
    private val demoEntityStates = mutableMapOf<String, String>() // entityId → "on"/"off"
    private val clockHandler = Handler(Looper.getMainLooper())
    private val historyHandler = Handler(Looper.getMainLooper())
    private val historyLoader = DisplayHistoryLoader()
    private var historyJob: Job? = null
    private var displayLambdaParser: DisplayLambdaParser? = null
    private var activeHistoryParser: DisplayLambdaParser? = null
    private var hasPaused = false
    private val historyRunnable = object : Runnable {
        override fun run() {
            refreshDisplayHistory()
            historyHandler.postDelayed(this, HISTORY_REFRESH_MS)
        }
    }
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
        showDebugPage(intent)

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
                            // Parse array values like hs_color=[120,100]
                            if (value.startsWith("[") && value.endsWith("]")) {
                                val inner = value.substring(1, value.length - 1)
                                val nums = inner.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                                serviceData[key] = nums
                            } else {
                                // Try numeric conversion (int first, then double, then string)
                                serviceData[key] = value.toIntOrNull()
                                    ?: value.toDoubleOrNull()
                                    ?: value
                            }
                        }
                    }
                    viewModel.callService(domain, service, entityId, serviceData)
                }
                "show_light_popup" -> {
                    val entity = viewModel.getEntityState(entityId)
                    if (entity != null) {
                        runOnUiThread {
                            if (activeLightSheet?.isShowing == true) return@runOnUiThread
                            showLightControlSheet(entityId, entity)
                        }
                    } else {
                        Log.w(TAG, "show_light_popup: entity $entityId not found")
                    }
                }
            }
        }

        // Start clock updates
        clockRunnable.run()

        // Connect to HA (skip in demo mode)
        if (viewModel.isDemoMode) {
            NativeBridge.updateStatusText(getString(R.string.demo_mode_status))
            // Auto-start demo playback -- entities were seeded during loadLayout()
            demoMedia.handleAction("media_player", "media_play", "media_player.demo")
        } else {
            viewModel.connectIfConfigured()
        }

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

        // Hydration bar: visible in HA mode while connected but before the initial
        // get_states response has been processed — signals "displayed values may be stale."
        lifecycleScope.launch {
            combine(
                viewModel.connectionState,
                viewModel.statesLoaded,
                viewModel.connectionMode,
            ) { state, loaded, mode ->
                mode == PanelViewModel.ConnectionMode.HA_WEBSOCKET &&
                        state is HAWebSocketClient.ConnectionState.Connected &&
                        !loaded
            }.collect { show ->
                binding.hydrationProgress.visibility =
                    if (show) android.view.View.VISIBLE else android.view.View.GONE
            }
        }

        // For media players, build a richer display string from attributes
        fun mediaDisplayText(entity: HAWebSocketClient.EntityState): String? {
            if (!entity.entityId.startsWith("media_player.")) return null
            if (entity.state != "playing" && entity.state != "paused" && entity.state != "on") return null
            val title = entity.attributes["media_title"]?.toString()
            val artist = entity.attributes["media_artist"]?.toString()
            val app = entity.attributes["app_name"]?.toString()
            val raw = when {
                !title.isNullOrBlank() && !artist.isNullOrBlank() -> "$artist - $title"
                !title.isNullOrBlank() && !app.isNullOrBlank() -> "$app: $title"
                !title.isNullOrBlank() -> title
                !app.isNullOrBlank() -> "${entity.state} · $app"
                else -> null
            } ?: return null
            return if (raw.length > 55) raw.substring(0, 52) + "..." else raw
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

        // Push bulk state load (HA) exactly once per reconnect+hydrate cycle — on
        // the statesLoaded false→true transition. Previously this was wired to
        // viewModel.entityStates.debounce(500), which fired redundantly on every
        // busy sensor push since per-entity updates are already pushed via the
        // events observer above. Layout switches still trigger an explicit
        // pushAllEntityStates() in switchToLayout().
        lifecycleScope.launch {
            viewModel.statesLoaded.collect { loaded ->
                if (loaded && viewModel.connectionMode.value == PanelViewModel.ConnectionMode.HA_WEBSOCKET) {
                    val states = viewModel.entityStates.value
                    if (states.isNotEmpty()) {
                        Log.i(TAG, "Pushing ${states.size} HA entity states to LVGL (post-hydrate)")
                        for ((_, entity) in states) {
                            pushEntityState(entity)
                        }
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

        // Tap just the "ESPAway" word to open the About dialog. The title
        // TextView is clickable+focusable in the layout, so its own click
        // consumes the touch before the surrounding titlebar gesture
        // detector sees it — long-press / swipe still work when the user
        // grabs the wider titlebar.
        binding.txtAppName.setOnClickListener { showAboutDialog() }

        // Overflow menu mirrors the title-bar gestures (tap title / swipe /
        // long-press) for users who haven't discovered them.
        binding.btnOverflow.setOnClickListener { v -> showOverflowMenu(v) }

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
        stopDisplayHistory()
        displayLambdaParser = null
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
                lightDialogStrings = parser.configMap("light_dialog")
                // Push demo data so pages look populated without a real HA connection
                parser.pushDemoData()
                // Seed demo media with all media_player entities from this layout
                demoMedia.seedEntities(parser.allEntityIds)
            } else if (yamlContent.contains("\ndisplay:") && yamlContent.contains("lambda:")) {
                val parser = DisplayLambdaParser()
                warnings = parser.parse(yamlContent)
                displayLambdaParser = parser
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
            startDisplayHistory()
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
            startDisplayHistory()
            if (hasPaused && !viewModel.isDemoMode) {
                viewModel.onAppForegrounded()
            }
            hasPaused = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showDebugPage(intent)
    }

    private fun showDebugPage(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        intent?.getStringExtra("debug_page")?.let { pageId ->
            if (!NativeBridge.layoutShowPage(pageId)) {
                Log.w(TAG, "Unknown debug page: $pageId")
            }
        }
    }

    override fun onPause() {
        super.onPause()
        hasPaused = true
        clockHandler.removeCallbacks(clockRunnable)
        stopDisplayHistory()
        if (::binding.isInitialized) {
            binding.lvglSurface.onPause()
        }
        demoMedia.stop()
    }

    private fun startDisplayHistory() {
        val parser = displayLambdaParser ?: return
        if (parser.historyPath == null || activeHistoryParser === parser) return
        stopDisplayHistory()
        activeHistoryParser = parser
        refreshDisplayHistory()
        historyHandler.postDelayed(historyRunnable, HISTORY_REFRESH_MS)
    }

    private fun stopDisplayHistory() {
        historyHandler.removeCallbacks(historyRunnable)
        historyJob?.cancel()
        historyJob = null
        activeHistoryParser = null
    }

    private fun refreshDisplayHistory() {
        val parser = displayLambdaParser ?: return
        val path = parser.historyPath ?: return
        val host = settings.host
        if (host.isBlank()) return
        historyJob?.cancel()
        historyJob = lifecycleScope.launch {
            try {
                val payload = historyLoader.load(host, path, settings.token)
                if (displayLambdaParser === parser) {
                    parser.applyHistoryPayload(payload)
                    Log.i(TAG, "Loaded ${payload.size}-byte display history")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "History refresh failed: ${e.message}")
            }
        }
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

    private fun showLightControlSheet(entityId: String, entity: HAWebSocketClient.EntityState) {
        val attrs = entity.attributes
        val supportedModes = (attrs["supported_color_modes"] as? List<*>)?.map { it.toString() } ?: emptyList()
        val supportsBrightness = supportedModes.any { it in listOf("brightness", "color_temp", "xy", "rgb", "rgbw", "rgbww", "hs") }
        val supportsColorTemp = "color_temp" in supportedModes
        val supportsColor = supportedModes.any { it in listOf("rgb", "rgbw", "rgbww", "xy", "hs") }
        val brightness = (attrs["brightness"] as? Number)?.toInt() ?: 0
        val colorTemp = (attrs["color_temp"] as? Number)?.toInt() ?: 250
        val minMireds = (attrs["min_mireds"] as? Number)?.toInt() ?: 153
        val maxMireds = (attrs["max_mireds"] as? Number)?.toInt() ?: 500
        val hsColor = (attrs["hs_color"] as? List<*>)
        val initHue = (hsColor?.getOrNull(0) as? Number)?.toFloat() ?: 0f
        val initSat = (hsColor?.getOrNull(1) as? Number)?.toFloat() ?: 0f
        val friendlyName = (attrs["friendly_name"] as? String) ?: entityId.substringAfter(".")

        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF1C1C1E.toInt())
        }

        // Title
        layout.addView(android.widget.TextView(this).apply {
            text = friendlyName
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setPadding(0, 0, 0, (16 * dp).toInt())
        })

        // Brightness slider
        if (supportsBrightness) {
            val brightnessLabel = lightDialogStrings["brightness"] ?: "Brightness"
            val pctLabel = android.widget.TextView(this).apply {
                text = "$brightnessLabel  ${brightness * 100 / 255}%"
                setTextColor(0xFF8E8E93.toInt())
                textSize = 14f
            }
            layout.addView(pctLabel)

            layout.addView(com.google.android.material.slider.Slider(this).apply {
                valueFrom = 0f
                valueTo = 255f
                value = brightness.toFloat().coerceIn(0f, 255f)
                trackActiveTintList = android.content.res.ColorStateList.valueOf(0xFFFFD60A.toInt())
                trackInactiveTintList = android.content.res.ColorStateList.valueOf(0xFF3A3A3C.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                addOnChangeListener { _, v, fromUser ->
                    if (fromUser) {
                        pctLabel.text = "$brightnessLabel  ${(v * 100 / 255).toInt()}%"
                        viewModel.callService("light", "turn_on", entityId, mapOf("brightness" to v.toInt()))
                    }
                }
            })
        }

        // Color temperature slider
        if (supportsColorTemp) {
            layout.addView(android.widget.TextView(this).apply {
                text = lightDialogStrings["color_temperature"] ?: "Color Temperature"
                setTextColor(0xFF8E8E93.toInt())
                textSize = 14f
                setPadding(0, (8 * dp).toInt(), 0, 0)
            })

            layout.addView(com.google.android.material.slider.Slider(this).apply {
                valueFrom = minMireds.toFloat()
                valueTo = maxMireds.toFloat()
                value = colorTemp.toFloat().coerceIn(minMireds.toFloat(), maxMireds.toFloat())
                trackActiveTintList = android.content.res.ColorStateList.valueOf(0xFFFFD60A.toInt())
                trackInactiveTintList = android.content.res.ColorStateList.valueOf(0xFF5AC8FA.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                addOnChangeListener { _, v, fromUser ->
                    if (fromUser) {
                        viewModel.callService("light", "turn_on", entityId, mapOf("color_temp" to v.toInt()))
                    }
                }
            })
        }

        // Color: hue slider + saturation slider + White button
        if (supportsColor) {
            layout.addView(android.widget.TextView(this).apply {
                text = lightDialogStrings["hue"] ?: "Hue"
                setTextColor(0xFF8E8E93.toInt())
                textSize = 14f
                setPadding(0, (8 * dp).toInt(), 0, 0)
            })

            var currentHue = initHue
            var currentSat = initSat

            val initColor = android.graphics.Color.HSVToColor(floatArrayOf(initHue, initSat / 100f, 1f))
            val hueSlider = com.google.android.material.slider.Slider(this).apply {
                valueFrom = 0f
                valueTo = 360f
                value = initHue.coerceIn(0f, 360f)
                trackActiveTintList = android.content.res.ColorStateList.valueOf(initColor)
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            }

            layout.addView(hueSlider)

            layout.addView(android.widget.TextView(this).apply {
                text = lightDialogStrings["saturation"] ?: "Saturation"
                setTextColor(0xFF8E8E93.toInt())
                textSize = 14f
            })

            val satSlider = com.google.android.material.slider.Slider(this).apply {
                valueFrom = 0f
                valueTo = 100f
                value = initSat.coerceIn(0f, 100f)
                trackActiveTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                trackInactiveTintList = android.content.res.ColorStateList.valueOf(0xFF3A3A3C.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            }

            layout.addView(satSlider)

            hueSlider.addOnChangeListener { _, v, fromUser ->
                if (fromUser) {
                    currentHue = v
                    val color = android.graphics.Color.HSVToColor(floatArrayOf(v, currentSat / 100f, 1f))
                    hueSlider.trackActiveTintList = android.content.res.ColorStateList.valueOf(color)
                    viewModel.callService("light", "turn_on", entityId,
                        mapOf("hs_color" to listOf(v.toDouble(), currentSat.toDouble())))
                }
            }

            satSlider.addOnChangeListener { _, v, fromUser ->
                if (fromUser) {
                    currentSat = v
                    viewModel.callService("light", "turn_on", entityId,
                        mapOf("hs_color" to listOf(currentHue.toDouble(), v.toDouble())))
                }
            }

            // White button
            val btnRow = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(0, (12 * dp).toInt(), 0, 0)
            }
            btnRow.addView(com.google.android.material.button.MaterialButton(this).apply {
                text = lightDialogStrings["white"] ?: "White"
                setBackgroundColor(0xFFFFFFFF.toInt())
                setTextColor(0xFF000000.toInt())
                setOnClickListener {
                    hueSlider.value = 0f
                    satSlider.value = 0f
                    currentHue = 0f
                    currentSat = 0f
                    hueSlider.trackActiveTintList = android.content.res.ColorStateList.valueOf(0xFFFF0000.toInt())
                    viewModel.callService("light", "turn_on", entityId,
                        mapOf("rgb_color" to listOf(255, 255, 255)))
                }
            })
            layout.addView(btnRow)
        }

        sheet.setContentView(layout)
        sheet.window?.navigationBarColor = 0xFF1C1C1E.toInt()
        sheet.setOnDismissListener { activeLightSheet = null }
        activeLightSheet = sheet
        sheet.show()
    }

    private fun showOverflowMenu(anchor: android.view.View) {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        val menu = popup.menu
        menu.add(0, 2, 0, getString(R.string.menu_switch_layout))
        menu.add(0, 3, 1, getString(R.string.menu_settings))
        menu.add(0, 1, 2, getString(R.string.menu_about))
        val warnings = WarningLog.getAll().size
        if (warnings > 0) {
            menu.add(0, 4, 3, getString(R.string.menu_warnings, warnings))
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { showAboutDialog(); true }
                2 -> { showLayoutSwitcher(); true }
                3 -> { startActivity(Intent(this, SettingsActivity::class.java)); true }
                4 -> { showWarningLogDialog(); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun showLayoutSwitcher() {
        val layouts = layoutManager.getLayouts(includeBuiltins = settings.showDemoLayouts)
        if (layouts.isEmpty()) return
        val activeIdx = layouts.indexOfFirst { it.id == layoutManager.activeLayoutId }
        val names = layouts.map { it.name }.toTypedArray()
        AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(R.string.switch_layout_title)
            .setSingleChoiceItems(names, activeIdx) { dialog, which ->
                dialog.dismiss()
                switchToLayout(layouts[which].id)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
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
                clip.setPrimaryClip(ClipData.newPlainText("ESPAway Warning", text))
                Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_clear) { _, _ -> WarningLog.clear() }
            .show()
    }

    private fun showAboutDialog() {
        val buildFmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm z", java.util.Locale.ROOT)
        val buildTime = buildFmt.format(java.util.Date(BuildConfig.BUILD_DATE))
        val versionLine = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.BUILD_GITSHA}"
        val body = getString(R.string.about_body) +
                "\n\nVersion: $versionLine" +
                "\nBuilt: $buildTime" +
                "\nHost: ${BuildConfig.BUILD_HOST}"

        val dialog = AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(R.string.about_dialog_title)
            .setMessage(body)
            .setPositiveButton(R.string.about_contact) { _, _ ->
                // Launch an email intent pre-filled with the version in the
                // subject line so bug reports arrive already attributed.
                val subject = getString(R.string.about_contact_subject, versionLine)
                val uri = android.net.Uri.parse(
                    "mailto:${getString(R.string.about_contact_email)}" +
                    "?subject=${android.net.Uri.encode(subject)}"
                )
                val intent = Intent(Intent.ACTION_SENDTO, uri)
                try {
                    startActivity(intent)
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, R.string.about_no_email_client, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()

        // Long-press the version block to copy it to clipboard
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.setOnLongClickListener {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clip.setPrimaryClip(ClipData.newPlainText("ESPAway Version", body))
            Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            true
        }
    }
}
