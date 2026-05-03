package se.petersson.hasper

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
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
    private lateinit var settings: HasperSettings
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
            Toast.makeText(this, R.string.import_not_valid, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        layoutManager = LayoutManager(this)
        settings = HasperSettings(this)

        val editHost = findViewById<EditText>(R.id.edit_host)
        val editToken = findViewById<EditText>(R.id.edit_token)
        val txtStatus = findViewById<TextView>(R.id.txt_status)
        val btnConnect = findViewById<Button>(R.id.btn_connect)
        layoutListContainer = findViewById(R.id.layout_list)
        val chkShowDemos = findViewById<CheckBox>(R.id.chk_show_demos)
        val btnImport = findViewById<Button>(R.id.btn_import_layout)
        val btnFetchDevices = findViewById<Button>(R.id.btn_fetch_devices)
        val dashboardConfigGroup = findViewById<LinearLayout>(R.id.dashboard_config_group)
        val editDashboardUrl = findViewById<EditText>(R.id.edit_dashboard_url)
        val editDashboardUsername = findViewById<EditText>(R.id.edit_dashboard_username)
        val editDashboardPassword = findViewById<EditText>(R.id.edit_dashboard_password)
        val dashboardAuthGroup = findViewById<LinearLayout>(R.id.dashboard_auth_group)
        val txtDashboardStatus = findViewById<TextView>(R.id.txt_dashboard_status)

        // Pre-fill with saved values
        val (savedHost, savedToken) = viewModel.getSettings()
        if (savedHost.isNotBlank()) editHost.setText(savedHost)
        if (savedToken.isNotBlank()) editToken.setText(savedToken)
        if (settings.espDashboardUrl.isNotBlank()) editDashboardUrl.setText(settings.espDashboardUrl)
        if (settings.espDashboardUsername.isNotBlank()) editDashboardUsername.setText(settings.espDashboardUsername)
        if (settings.espDashboardPassword.isNotBlank()) editDashboardPassword.setText(settings.espDashboardPassword)

        // Show dashboard config if URL was previously saved
        if (settings.espDashboardUrl.isNotBlank()) {
            dashboardConfigGroup.visibility = View.VISIBLE
        }
        // Show auth fields if credentials were previously saved
        if (settings.espDashboardUsername.isNotBlank() || settings.espDashboardPassword.isNotBlank()) {
            dashboardAuthGroup.visibility = View.VISIBLE
        }

        // Try Demo button — launches MainActivity in demo mode (no HA needed)
        val btnDemo = findViewById<Button>(R.id.btn_demo)
        // Hide demo button if already configured with real credentials
        if (viewModel.isConfigured && !viewModel.isDemoMode) {
            btnDemo.visibility = View.GONE
        }
        btnDemo.setOnClickListener {
            settings.demoMode = true
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }

        // Demo layouts toggle
        chkShowDemos.isChecked = settings.showDemoLayouts
        chkShowDemos.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && layoutManager.getLayouts(includeBuiltins = false).isEmpty()) {
                chkShowDemos.isChecked = true
                Toast.makeText(this, R.string.cannot_hide_demos, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            settings.showDemoLayouts = isChecked
            if (!isChecked) {
                val visible = layoutManager.getLayouts(includeBuiltins = false)
                if (visible.none { it.id == layoutManager.activeLayoutId } && visible.isNotEmpty()) {
                    layoutManager.setActiveLayoutId(visible.first().id)
                }
            }
            refreshLayoutList()
        }

        lifecycleScope.launch {
            viewModel.connectionState.collect { state ->
                txtStatus.text = when (state) {
                    is HAWebSocketClient.ConnectionState.Disconnected -> getString(R.string.ha_disconnected)
                    is HAWebSocketClient.ConnectionState.Connecting -> getString(R.string.ha_connecting)
                    is HAWebSocketClient.ConnectionState.Authenticating -> getString(R.string.ha_authenticating)
                    is HAWebSocketClient.ConnectionState.Connected -> {
                        startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                        finish()
                        getString(R.string.ha_connected)
                    }
                    is HAWebSocketClient.ConnectionState.Error -> getString(R.string.ha_error, state.message)
                }
            }
        }

        btnConnect.setOnClickListener {
            val host = editHost.text.toString().trim()
            val token = editToken.text.toString().trim()
            if (host.isBlank() || token.isBlank()) {
                txtStatus.text = getString(R.string.status_fill_both_fields)
                return@setOnClickListener
            }
            settings.demoMode = false
            viewModel.saveSettingsAndConnect(host, token)
        }

        btnFetchDevices.setOnClickListener {
            dashboardConfigGroup.visibility = View.VISIBLE
            val url = editDashboardUrl.text.toString().trim()
            if (url.isBlank()) {
                editDashboardUrl.requestFocus()
                return@setOnClickListener
            }
            fetchDevices(editDashboardUrl, editDashboardUsername, editDashboardPassword,
                dashboardAuthGroup, txtDashboardStatus, btnFetchDevices)
        }

        btnImport.setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }

        refreshLayoutList()
    }

    private fun fetchDevices(
        editDashboardUrl: EditText,
        editDashboardUsername: EditText,
        editDashboardPassword: EditText,
        dashboardAuthGroup: LinearLayout,
        txtDashboardStatus: TextView,
        btnFetchDevices: Button
    ) {
        val url = editDashboardUrl.text.toString().trim()
        if (url.isBlank()) {
            txtDashboardStatus.text = getString(R.string.dashboard_enter_url)
            return
        }

        val username = editDashboardUsername.text.toString().trim()
        val password = editDashboardPassword.text.toString().trim()
        settings.espDashboardUrl = url
        settings.espDashboardUsername = username
        settings.espDashboardPassword = password

        txtDashboardStatus.text = getString(R.string.dashboard_fetching)
        btnFetchDevices.isEnabled = false

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val client = ESPHomeDashboardClient(url, username.ifBlank { null }, password.ifBlank { null })
                client.listDevices()
            }
            btnFetchDevices.isEnabled = true
            when (result) {
                is ESPHomeDashboardClient.ListResult.AuthRequired -> {
                    dashboardAuthGroup.visibility = View.VISIBLE
                    txtDashboardStatus.text = getString(R.string.dashboard_auth_required)
                }
                is ESPHomeDashboardClient.ListResult.Error -> {
                    txtDashboardStatus.text = result.message
                }
                is ESPHomeDashboardClient.ListResult.Success -> {
                    if (result.devices.isEmpty()) {
                        txtDashboardStatus.text = getString(R.string.dashboard_no_devices)
                        return@launch
                    }
                    txtDashboardStatus.text = getString(R.string.dashboard_found_devices, result.devices.size)
                    showDevicePicker(result.devices, url, username, password, txtDashboardStatus)
                }
            }
        }
    }

    private fun showDevicePicker(
        devices: List<ESPHomeDashboardClient.DeviceInfo>,
        dashboardUrl: String,
        username: String,
        password: String,
        txtDashboardStatus: TextView
    ) {
        val names = devices.map { dev ->
            val label = dev.friendlyName.ifBlank { dev.name }
            if (dev.version.isNotBlank()) "$label (${dev.version})" else label
        }.toTypedArray()

        AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(R.string.dashboard_import_title)
            .setItems(names) { _, which ->
                val device = devices[which]
                txtDashboardStatus.text = getString(R.string.dashboard_downloading, device.configuration)

                lifecycleScope.launch {
                    val yaml = withContext(Dispatchers.IO) {
                        val client = ESPHomeDashboardClient(dashboardUrl, username.ifBlank { null }, password.ifBlank { null })
                        client.fetchConfig(device.configuration)
                    }
                    if (yaml == null) {
                        txtDashboardStatus.text = getString(R.string.dashboard_download_failed)
                        return@launch
                    }
                    val info = layoutManager.importFromDashboard(device.configuration, yaml)
                    if (info != null) {
                        txtDashboardStatus.text = getString(R.string.dashboard_imported, device.configuration)
                        refreshLayoutList()
                    } else {
                        txtDashboardStatus.text = getString(R.string.dashboard_not_valid_layout)
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun refreshLayoutList() {
        layoutListContainer.removeAllViews()
        val layouts = layoutManager.getLayouts(includeBuiltins = settings.showDemoLayouts)
        val activeId = layoutManager.activeLayoutId

        for (layout in layouts) {
            val itemView = LayoutInflater.from(this)
                .inflate(R.layout.item_layout, layoutListContainer, false)

            val radio = itemView.findViewById<RadioButton>(R.id.radio_active)
            val name = itemView.findViewById<TextView>(R.id.txt_layout_name)
            val emailBtn = itemView.findViewById<ImageButton>(R.id.btn_email)
            val btnGap = itemView.findViewById<View>(R.id.btn_gap)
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
                emailBtn.visibility = View.VISIBLE
                btnGap.visibility = View.VISIBLE
                emailBtn.setOnClickListener { sendLayoutByEmail(layout) }
                removeBtn.visibility = View.VISIBLE
                removeBtn.setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.remove_layout_title)
                        .setMessage(getString(R.string.remove_layout_message, layout.name))
                        .setPositiveButton(R.string.btn_remove) { _, _ ->
                            layoutManager.removeLayout(layout.id)
                            refreshLayoutList()
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                }
            }

            layoutListContainer.addView(itemView)
        }
    }

    private fun sendLayoutByEmail(layout: LayoutInfo) {
        val content = layoutManager.getLayoutContent(layout.id)
        if (content == null) {
            Toast.makeText(this, getString(R.string.email_failed, "no content"), Toast.LENGTH_LONG).show()
            return
        }
        val uri = try {
            // Stage the YAML in cache/share/ so FileProvider can hand it to
            // the chosen email app via a content URI.
            val shareDir = java.io.File(cacheDir, "share").apply { mkdirs() }
            val safeName = layout.fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val outFile = java.io.File(shareDir, safeName)
            outFile.writeText(content)
            FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.email_failed, e.message ?: "I/O error"), Toast.LENGTH_LONG).show()
            return
        }

        val versionLine = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.BUILD_GITSHA}"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/yaml"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(getString(R.string.about_contact_email)))
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.email_layout_subject, layout.name))
            putExtra(Intent.EXTRA_TEXT, getString(R.string.email_layout_body, layout.name, versionLine))
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.email_layout_chooser)))
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.email_no_app, Toast.LENGTH_LONG).show()
        }
    }
}
