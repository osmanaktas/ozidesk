package com.ozidesk.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var config: ConfigStore

    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvDeviceId: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var etDeviceName: EditText
    private lateinit var etPin: EditText
    private lateinit var tvAccStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvScreenStatus: TextView

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveFields()
            val svc = Intent(this, OziDeskService::class.java).apply {
                action = OziDeskService.ACTION_START_PROJECTION
                putExtra(OziDeskService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OziDeskService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(this, "oziDesk automatic remote access active!", Toast.LENGTH_SHORT).show()
            updateUiStatus()
        } else {
            Toast.makeText(this, "Screen capture permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        config = ConfigStore(this)

        // Support zero-touch server URL provisioning via Intent extra
        intent?.getStringExtra("server_url")?.let { url ->
            if (url.isNotBlank()) config.serverUrl = url
        }

        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        etServerUrl = findViewById(R.id.etServerUrl)
        etDeviceName = findViewById(R.id.etDeviceName)
        etPin = findViewById(R.id.etPin)
        tvAccStatus = findViewById(R.id.tvAccStatus)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        tvScreenStatus = findViewById(R.id.tvScreenStatus)

        tvDeviceId.text = config.deviceId
        etServerUrl.setText(config.serverUrl)
        etDeviceName.setText(config.deviceName)
        etPin.setText(config.pin)

        findViewById<Button>(R.id.btnSaveConfig).setOnClickListener {
            saveFields()
            val svc = Intent(this, OziDeskService::class.java).apply {
                action = OziDeskService.ACTION_CONNECT
            }
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(this, "Settings saved, connecting to server...", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnOpenAcc).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Open Settings > Accessibility > oziDesk Remote Control.", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            requestBatteryExemption()
        }

        findViewById<Button>(R.id.btnStartRemote).setOnClickListener {
            saveFields()
            requestNotificationPermissionIfNeeded()
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }

        findViewById<Button>(R.id.btnStopRemote).setOnClickListener {
            val svc = Intent(this, OziDeskService::class.java).apply {
                action = OziDeskService.ACTION_STOP
            }
            startService(svc)
            Toast.makeText(this, "Service stopped.", Toast.LENGTH_SHORT).show()
            updateUiStatus()
        }

        OziDeskService.statusListener = { updateUiStatus() }
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        updateUiStatus()
    }

    override fun onDestroy() {
        OziDeskService.statusListener = null
        super.onDestroy()
    }

    private fun saveFields() {
        val url = etServerUrl.text.toString().trim()
        if (url.isNotEmpty()) config.serverUrl = url
        val name = etDeviceName.text.toString().trim()
        if (name.isNotEmpty()) config.deviceName = name
        config.pin = etPin.text.toString().trim()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "Battery optimization is already disabled.", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun updateUiStatus() {
        if (OziDeskService.isConnectedToServer) {
            tvConnectionStatus.text = "● Connected (Online)"
            tvConnectionStatus.setTextColor(Color.parseColor("#22C55E"))
        } else if (OziDeskService.isServiceRunning) {
            tvConnectionStatus.text = "● Connecting to Server..."
            tvConnectionStatus.setTextColor(Color.parseColor("#F59E0B"))
        } else {
            tvConnectionStatus.text = "● Disconnected"
            tvConnectionStatus.setTextColor(Color.parseColor("#8B9BB4"))
        }

        if (RemoteControlService.isRunning) {
            tvAccStatus.text = "✓ Active — Mouse & keyboard ready"
            tvAccStatus.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvAccStatus.text = "Disabled — Enable for remote touch control"
            tvAccStatus.setTextColor(Color.parseColor("#F59E0B"))
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            tvBatteryStatus.text = "✓ Unrestricted — Runs continuously in background"
            tvBatteryStatus.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvBatteryStatus.text = "Restricted — Allow background execution"
            tvBatteryStatus.setTextColor(Color.parseColor("#F59E0B"))
        }

        if (OziDeskService.hasScreenPermission) {
            tvScreenStatus.text = "✓ Active — Auto-streams when PC connects"
            tvScreenStatus.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvScreenStatus.text = "Not ready — Tap the red button below"
            tvScreenStatus.setTextColor(Color.parseColor("#F59E0B"))
        }
    }
}
