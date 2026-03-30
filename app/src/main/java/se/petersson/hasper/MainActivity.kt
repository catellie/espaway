package se.petersson.hasper

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import se.petersson.hasper.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "Hasper-Main"
    }

    private lateinit var binding: ActivityMainBinding
    private val viewModel: PanelViewModel by viewModels()
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        private val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        override fun run() {
            NativeBridge.updateWidgetText("lbl_time", fmt.format(Date()))
            clockHandler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Redirect to settings if not configured
        if (!viewModel.isConfigured) {
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.lvglSurface.initialize(480, 480)

        // Load and parse YAML layout
        loadLayout()

        // Wire LVGL button actions to HA
        binding.lvglSurface.onAction = { type, entityId, domain, service ->
            when (type) {
                "toggle" -> {
                    Log.i(TAG, "Toggling $entityId")
                    viewModel.toggleEntity(entityId)
                }
                "call_service" -> {
                    Log.i(TAG, "Calling $domain.$service on $entityId")
                    viewModel.callService(domain, service, entityId)
                }
            }
        }

        // Start clock updates
        clockRunnable.run()

        // Connect to HA
        viewModel.connectIfConfigured()

        // Observe connection state
        lifecycleScope.launch {
            viewModel.connectionState.collect { state ->
                val status = when (state) {
                    is HAWebSocketClient.ConnectionState.Disconnected -> "HA: Disconnected"
                    is HAWebSocketClient.ConnectionState.Connecting -> "HA: Connecting..."
                    is HAWebSocketClient.ConnectionState.Authenticating -> "HA: Authenticating..."
                    is HAWebSocketClient.ConnectionState.Connected -> "HA: Connected"
                    is HAWebSocketClient.ConnectionState.Error -> "HA: ${state.message}"
                }
                Log.d(TAG, status)
                NativeBridge.updateStatusText(status)
            }
        }

        // Push entity state changes to LVGL
        lifecycleScope.launch {
            viewModel.wsClient.events.collect { entity ->
                NativeBridge.updateEntityState(entity.entityId, entity.state)
            }
        }

        // Push initial bulk state load
        lifecycleScope.launch {
            viewModel.entityStates.collect { states ->
                if (states.isNotEmpty()) {
                    Log.i(TAG, "Pushing ${states.size} entity states to LVGL")
                    for ((entityId, entity) in states) {
                        NativeBridge.updateEntityState(entityId, entity.state)
                    }
                }
            }
        }

        // Long press to open settings
        binding.lvglSurface.setOnLongClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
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
        // Use panel.yaml from internal storage, or fall back to bundled asset
        val yamlFile = filesDir.resolve("panel.yaml")
        val yamlContent: String = if (yamlFile.exists()) {
            Log.i(TAG, "Loading layout from ${yamlFile.absolutePath}")
            yamlFile.readText()
        } else {
            Log.i(TAG, "Loading bundled esp-display.yaml")
            try {
                assets.open("esp-display.yaml").bufferedReader().readText()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load bundled YAML: ${e.message}")
                return
            }
        }

        try {
            val parser = YamlLayoutParser()
            parser.parse(yamlContent)
        } catch (e: Exception) {
            Log.e(TAG, "Layout parse error: ${e.message}", e)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) {
            binding.lvglSurface.onResume()
            clockRunnable.run()
        }
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockRunnable)
        if (::binding.isInitialized) {
            binding.lvglSurface.onPause()
        }
    }
}
