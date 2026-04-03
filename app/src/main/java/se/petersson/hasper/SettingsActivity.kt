package se.petersson.hasper

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private val viewModel: PanelViewModel by viewModels()
    private lateinit var layoutManager: LayoutManager
    private lateinit var layoutListContainer: LinearLayout

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast("/")
        val info = layoutManager.importLayout(uri, displayName)
        if (info != null) {
            refreshLayoutList()
        } else {
            Toast.makeText(this, "Not a valid LVGL layout file", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        layoutManager = LayoutManager(this)

        val editHost = findViewById<EditText>(R.id.edit_host)
        val editToken = findViewById<EditText>(R.id.edit_token)
        val txtStatus = findViewById<TextView>(R.id.txt_status)
        val btnConnect = findViewById<Button>(R.id.btn_connect)
        val editEspHost = findViewById<EditText>(R.id.edit_esp_host)
        val editEspKey = findViewById<EditText>(R.id.edit_esp_key)
        val btnConnectEsp = findViewById<Button>(R.id.btn_connect_esp)
        layoutListContainer = findViewById(R.id.layout_list)
        val btnImport = findViewById<Button>(R.id.btn_import_layout)

        // Pre-fill with saved values
        val (savedHost, savedToken) = viewModel.getSettings()
        if (savedHost.isNotBlank()) editHost.setText(savedHost)
        if (savedToken.isNotBlank()) editToken.setText(savedToken)
        val (savedEspHost, savedEspKey) = viewModel.getEspSettings()
        if (savedEspHost.isNotBlank()) editEspHost.setText(savedEspHost)
        if (savedEspKey.isNotBlank()) editEspKey.setText(savedEspKey)

        lifecycleScope.launch {
            viewModel.connectionState.collect { state ->
                txtStatus.text = when (state) {
                    is HAWebSocketClient.ConnectionState.Disconnected -> "HA: Disconnected"
                    is HAWebSocketClient.ConnectionState.Connecting -> "HA: Connecting..."
                    is HAWebSocketClient.ConnectionState.Authenticating -> "HA: Authenticating..."
                    is HAWebSocketClient.ConnectionState.Connected -> {
                        startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                        finish()
                        "HA: Connected!"
                    }
                    is HAWebSocketClient.ConnectionState.Error -> "HA: ${state.message}"
                }
            }
        }

        lifecycleScope.launch {
            viewModel.espConnectionState.collect { state ->
                when (state) {
                    is HAWebSocketClient.ConnectionState.Connected -> {
                        txtStatus.text = "ESPHome: Connected!"
                        startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                        finish()
                    }
                    is HAWebSocketClient.ConnectionState.Connecting -> txtStatus.text = "ESPHome: Connecting..."
                    is HAWebSocketClient.ConnectionState.Authenticating -> txtStatus.text = "ESPHome: Handshake..."
                    is HAWebSocketClient.ConnectionState.Error -> txtStatus.text = "ESPHome: ${state.message}"
                    is HAWebSocketClient.ConnectionState.Disconnected -> {} // don't overwrite HA status
                }
            }
        }

        btnConnect.setOnClickListener {
            val host = editHost.text.toString().trim()
            val token = editToken.text.toString().trim()

            if (host.isBlank() || token.isBlank()) {
                txtStatus.text = "Please fill in both fields"
                return@setOnClickListener
            }

            viewModel.saveSettingsAndConnect(host, token)
        }

        btnConnectEsp.setOnClickListener {
            val espHost = editEspHost.text.toString().trim()
            val espKey = editEspKey.text.toString().trim()

            if (espHost.isBlank() || espKey.isBlank()) {
                txtStatus.text = "Please fill in ESPHome host and encryption key"
                return@setOnClickListener
            }

            viewModel.saveEspSettings(espHost, espKey)
            viewModel.connectEsp()
        }

        btnImport.setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }

        refreshLayoutList()
    }

    private fun refreshLayoutList() {
        layoutListContainer.removeAllViews()
        val layouts = layoutManager.getLayouts()
        val activeId = layoutManager.activeLayoutId

        for (layout in layouts) {
            val itemView = LayoutInflater.from(this)
                .inflate(R.layout.item_layout, layoutListContainer, false)

            val radio = itemView.findViewById<RadioButton>(R.id.radio_active)
            val name = itemView.findViewById<TextView>(R.id.txt_layout_name)
            val removeBtn = itemView.findViewById<ImageButton>(R.id.btn_remove)

            radio.isChecked = layout.id == activeId
            name.text = layout.name

            val clickListener = View.OnClickListener {
                layoutManager.setActiveLayoutId(layout.id)
                refreshLayoutList()
            }
            radio.setOnClickListener(clickListener)
            name.setOnClickListener(clickListener)

            if (!layout.isBuiltin) {
                removeBtn.visibility = View.VISIBLE
                removeBtn.setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle("Remove Layout")
                        .setMessage("Remove \"${layout.name}\"?")
                        .setPositiveButton("Remove") { _, _ ->
                            layoutManager.removeLayout(layout.id)
                            refreshLayoutList()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }

            layoutListContainer.addView(itemView)
        }
    }
}
