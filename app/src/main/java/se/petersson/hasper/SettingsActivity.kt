package se.petersson.hasper

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private val viewModel: PanelViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val editHost = findViewById<EditText>(R.id.edit_host)
        val editToken = findViewById<EditText>(R.id.edit_token)
        val txtStatus = findViewById<TextView>(R.id.txt_status)
        val btnConnect = findViewById<Button>(R.id.btn_connect)

        // Pre-fill with saved values
        val (savedHost, savedToken) = viewModel.getSettings()
        if (savedHost.isNotBlank()) editHost.setText(savedHost)
        if (savedToken.isNotBlank()) editToken.setText(savedToken)

        lifecycleScope.launch {
            viewModel.connectionState.collect { state ->
                txtStatus.text = when (state) {
                    is HAWebSocketClient.ConnectionState.Disconnected -> "Disconnected"
                    is HAWebSocketClient.ConnectionState.Connecting -> "Connecting..."
                    is HAWebSocketClient.ConnectionState.Authenticating -> "Authenticating..."
                    is HAWebSocketClient.ConnectionState.Connected -> {
                        // Success — go to main panel
                        startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                        finish()
                        "Connected!"
                    }
                    is HAWebSocketClient.ConnectionState.Error -> state.message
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
    }
}
