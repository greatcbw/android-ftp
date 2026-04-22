package com.example.ftp

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var textViewStatus: TextView
    private lateinit var textViewInfo: TextView
    private lateinit var textViewLog: TextView
    private lateinit var buttonStart: Button
    private lateinit var buttonStop: Button

    private val logReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(FtpServerService.EXTRA_LOG_MSG)
            if (message != null) {
                appendLog(message)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textViewStatus = findViewById(R.id.textViewStatus)
        textViewInfo = findViewById(R.id.textViewInfo)
        textViewLog = findViewById(R.id.textViewLog)
        buttonStart = findViewById(R.id.buttonStart)
        buttonStop = findViewById(R.id.buttonStop)

        textViewLog.movementMethod = ScrollingMovementMethod()

        buttonStart.setOnClickListener { startServer() }
        buttonStop.setOnClickListener { stopServer() }

        val filter = IntentFilter(FtpServerService.ACTION_LOG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(logReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(logReceiver, filter)
        }

        updateInfo()
    }

    override fun onResume() {
        super.onResume()
        syncServerState()
        updateInfo() // 화면 켤 때마다 IP 갱신
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(logReceiver)
    }

    private fun syncServerState() {
        if (FtpServerService.isRunning) {
            textViewStatus.text = "Status: Running"
            textViewStatus.setTextColor(ContextCompat.getColor(this, R.color.md_theme_light_primary))
            buttonStart.visibility = View.GONE
            buttonStop.visibility = View.VISIBLE
        } else {
            textViewStatus.text = "Status: Stopped"
            textViewStatus.setTextColor(ContextCompat.getColor(this, R.color.md_theme_light_outline))
            buttonStart.visibility = View.VISIBLE
            buttonStop.visibility = View.GONE
        }
    }

    private fun appendLog(message: String) {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val time = sdf.format(Date())
        val logEntry = "[$time] $message\n"
        
        runOnUiThread {
            textViewLog.append(logEntry)
            val scrollAmount = textViewLog.layout?.let { 
                it.lineCount * textViewLog.lineHeight - textViewLog.height 
            } ?: 0
            if (scrollAmount > 0) {
                textViewLog.scrollTo(0, scrollAmount)
            }
        }
    }

    private fun updateInfo() {
        val ip = getIpAddress()
        textViewInfo.text = "IP: $ip\nPort: ${FtpServerService.FTP_PORT}\nUser: ${FtpServerService.USERNAME}\nPass: ${FtpServerService.PASSWORD}"
    }

    private fun getIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
            
            // 1. First priority: Wi-Fi interfaces (wlan0, etc.)
            for (networkInterface in interfaces) {
                if (networkInterface.name.lowercase().contains("wlan")) {
                    val addresses = networkInterface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (!address.isLoopbackAddress && address is Inet4Address) {
                            return address.hostAddress ?: ""
                        }
                    }
                }
            }
            
            // 2. Second priority: Any other non-loopback IPv4 (avoiding 192.0.0.x if possible)
            for (networkInterface in interfaces) {
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        val host = address.hostAddress ?: ""
                        if (!host.startsWith("192.0.0.")) {
                            return host
                        }
                    }
                }
            }
        } catch (e: Exception) {
            return "Error: ${e.message}"
        }
        return "No IP Found"
    }

    private fun startServer() {
        if (!checkPermissions()) {
            requestPermissions()
            return
        }

        val intent = Intent(this, FtpServerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        appendLog("Attempting to start server...")
        buttonStart.isEnabled = false
        buttonStart.postDelayed({ buttonStart.isEnabled = true; syncServerState() }, 1000)
    }

    private fun stopServer() {
        val intent = Intent(this, FtpServerService::class.java)
        intent.action = FtpServerService.ACTION_STOP_SERVER
        startService(intent)
        
        buttonStop.isEnabled = false
        buttonStop.postDelayed({ buttonStop.isEnabled = true; syncServerState() }, 1000)
    }

    private fun checkPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        } else {
            val write = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return write == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    val uri = Uri.fromParts("package", packageName, null)
                    intent.data = uri
                    startActivity(intent)
                } catch (e: Exception) {
                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    startActivity(intent)
                }
            }
        }
        
        ActivityCompat.requestPermissions(
            this,
            permissions.toTypedArray(),
            100
        )
    }
}
