package com.mirrorlink.companion

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class MainActivity : AppCompatActivity() {

    private lateinit var ipInput: EditText
    private lateinit var statusText: TextView

    private val castLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, BridgeService::class.java).apply {
                action = BridgeService.ACTION_START_CAST
                putExtra("result_code", result.resultCode)
                putExtra("result_data", result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            statusText.text = "Screen capture permission canceled"
        }
    }

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val parsed = parsePairingPayload(raw)
        if (parsed != null) {
            ipInput.setText(parsed.first)
            connectToMac(parsed.first, parsed.second)
        } else {
            statusText.text = "Invalid QR code"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        ipInput = findViewById(R.id.macIpInput)
        statusText = findViewById(R.id.statusText)

        val discoverBtn = findViewById<Button>(R.id.discoverBtn)
        val qrBtn = findViewById<Button>(R.id.qrBtn)
        val connectBtn = findViewById<Button>(R.id.connectBtn)
        val startCastBtn = findViewById<Button>(R.id.startCastBtn)
        val stopCastBtn = findViewById<Button>(R.id.stopCastBtn)
        val accessBtn = findViewById<Button>(R.id.accessBtn)
        val notifBtn = findViewById<Button>(R.id.notifBtn)

        BridgeService.onStatusChange = { msg -> statusText.text = msg }
        BridgeService.onCastRequested = { requestScreenCast() }

        val prefs = getSharedPreferences("mirrorlink", MODE_PRIVATE)
        ipInput.setText(prefs.getString("mac_ip", ""))

        discoverBtn.setOnClickListener { discoverMac() }

        qrBtn.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan the QR code in MirrorLink on your Mac")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrLauncher.launch(opts)
        }

        connectBtn.setOnClickListener {
            val ip = ipInput.text.toString().trim()
            if (ip.isEmpty()) {
                statusText.text = "Enter IP, tap Auto-Find Mac, or scan QR"
                return@setOnClickListener
            }
            connectToMac(ip, 8765)
        }

        startCastBtn.setOnClickListener { requestScreenCast() }

        stopCastBtn.setOnClickListener {
            startService(Intent(this, BridgeService::class.java).apply {
                action = BridgeService.ACTION_STOP_CAST
            })
            statusText.text = "Mirroring stopped"
        }

        accessBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        notifBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    override fun onDestroy() {
        BridgeService.onStatusChange = null
        BridgeService.onCastRequested = null
        super.onDestroy()
    }

    private fun requestScreenCast() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        castLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun parsePairingPayload(raw: String): Pair<String, Int>? {
        return try {
            if (raw.startsWith("mirrorlink://")) {
                val uri = Uri.parse(raw)
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else 8765
                Pair(host, port)
            } else {
                Pair(raw.trim(), 8765)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun connectToMac(ip: String, port: Int) {
        getSharedPreferences("mirrorlink", MODE_PRIVATE).edit().putString("mac_ip", ip).apply()
        val intent = Intent(this, BridgeService::class.java).apply {
            action = BridgeService.ACTION_CONNECT
            putExtra("mac_ip", ip)
            putExtra("mac_port", port)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun discoverMac() {
        statusText.text = "Searching Wi-Fi for MirrorLink Mac..."
        Thread {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                socket.broadcast = true
                socket.soTimeout = 3000

                val query = "MIRRORLINK_DISCOVER".toByteArray()
                socket.send(DatagramPacket(query, query.size, InetAddress.getByName("255.255.255.255"), 8766))

                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                socket.receive(reply)

                val json = JSONObject(String(reply.data, 0, reply.length))
                val ip = json.optString("ip", reply.address.hostAddress ?: "")
                val port = json.optInt("port", 8765)
                val name = json.optString("name", "Mac")

                runOnUiThread {
                    ipInput.setText(ip)
                    statusText.text = "Found $name ($ip)"
                    connectToMac(ip, port)
                }
            } catch (_: Exception) {
                runOnUiThread { statusText.text = "No Mac found — try Scan QR" }
            } finally {
                socket?.close()
            }
        }.start()
    }
}
