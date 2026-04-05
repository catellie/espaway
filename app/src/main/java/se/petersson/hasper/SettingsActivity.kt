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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.petersson.hasper.esphome.ESPHomeDashboardClient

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
        val editDashboardUrl = findViewById<EditText>(R.id.edit_dashboard_url)
        val editDashboardUsername = findViewById<EditText>(R.id.edit_dashboard_username)
        val editDashboardPassword = findViewById<EditText>(R.id.edit_dashboard_password)
        val btnFetchDevices = findViewById<Button>(R.id.btn_fetch_devices)
        val txtDashboardStatus = findViewById<TextView>(R.id.txt_dashboard_status)
        layoutListContainer = findViewById(R.id.layout_list)
        val btnImport = findViewById<Button>(R.id.btn_import_layout)

        // Pre-fill with saved values
        val (savedHost, savedToken) = viewModel.getSettings()
        if (savedHost.isNotBlank()) editHost.setText(savedHost)
        if (savedToken.isNotBlank()) editToken.setText(savedToken)
        val settings = HasperSettings(this)
        if (settings.espDashboardUrl.isNotBlank()) editDashboardUrl.setText(settings.espDashboardUrl)
        if (settings.espDashboardUsername.isNotBlank()) editDashboardUsername.setText(settings.espDashboardUsername)
        if (settings.espDashboardPassword.isNotBlank()) editDashboardPassword.setText(settings.espDashboardPassword)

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

        btnConnect.setOnClickListener {
            val host = editHost.text.toString().trim()
            val token = editToken.text.toString().trim()

            if (host.isBlank() || token.isBlank()) {
                txtStatus.text = "Please fill in both fields"
                return@setOnClickListener
            }

            viewModel.saveSettingsAndConnect(host, token)
        }

        btnFetchDevices.setOnClickListener {
            val url = editDashboardUrl.text.toString().trim()
            if (url.isBlank()) {
                txtDashboardStatus.text = "Please enter the dashboard URL"
                return@setOnClickListener
            }

            val username = editDashboardUsername.text.toString().trim()
            val password = editDashboardPassword.text.toString().trim()
            settings.espDashboardUrl = url
            settings.espDashboardUsername = username
            settings.espDashboardPassword = password

            txtDashboardStatus.text = "Fetching devices..."
            btnFetchDevices.isEnabled = false

            lifecycleScope.launch {
                val devices = withContext(Dispatchers.IO) {
                    val client = ESPHomeDashboardClient(url, username.ifBlank { null }, password.ifBlank { null })
                    client.listDevices()
                }
                btnFetchDevices.isEnabled = true
                if (devices.isEmpty()) {
                    txtDashboardStatus.text = "No devices found (check URL/password)"
                    return@launch
                }
                txtDashboardStatus.text = "Found ${devices.size} device(s)"
                showDevicePicker(devices, url, username, password)
            }
        }

        btnImport.setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }

        refreshLayoutList()
    }

    private fun showDevicePicker(
        devices: List<ESPHomeDashboardClient.DeviceInfo>,
        dashboardUrl: String,
        username: String,
        password: String
    ) {
        val names = devices.map { dev ->
            val label = dev.friendlyName.ifBlank { dev.name }
            if (dev.version.isNotBlank()) "$label (${dev.version})" else label
        }.toTypedArray()

        AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle("Import from ESPHome")
            .setItems(names) { _, which ->
                val device = devices[which]
                val txtDashboardStatus = findViewById<TextView>(R.id.txt_dashboard_status)
                txtDashboardStatus.text = "Downloading ${device.configuration}..."

                lifecycleScope.launch {
                    val yaml = withContext(Dispatchers.IO) {
                        val client = ESPHomeDashboardClient(dashboardUrl, username.ifBlank { null }, password.ifBlank { null })
                        client.fetchConfig(device.configuration)
                    }
                    if (yaml == null) {
                        txtDashboardStatus.text = "Failed to download config"
                        return@launch
                    }
                    val info = layoutManager.importFromDashboard(device.configuration, yaml)
                    if (info != null) {
                        txtDashboardStatus.text = "Imported ${device.configuration}"
                        refreshLayoutList()
                    } else {
                        txtDashboardStatus.text = "Not a valid LVGL layout"
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
