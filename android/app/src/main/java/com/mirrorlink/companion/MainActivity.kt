package com.mirrorlink.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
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
    private lateinit var statusBadge: TextView
    private lateinit var macScreenImg: ImageView
    private lateinit var macPlaceholder: TextView

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchDownMs = 0L
    private var movedDist = 0f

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

    @SuppressLint("ClickableViewAccessibility")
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
        statusBadge = findViewById(R.id.statusBadge)
        macScreenImg = findViewById(R.id.macScreenImg)
        macPlaceholder = findViewById(R.id.macPlaceholder)

        val panelMirror = findViewById<View>(R.id.panelMirror)
        val panelMac = findViewById<View>(R.id.panelMac)
        val panelSync = findViewById<View>(R.id.panelSync)

        val tabMirror = findViewById<Button>(R.id.tabMirror)
        val tabMac = findViewById<Button>(R.id.tabMac)
        val tabSync = findViewById<Button>(R.id.tabSync)

        fun selectTab(active: Int) {
            panelMirror.visibility = if (active == 0) View.VISIBLE else View.GONE
            panelMac.visibility = if (active == 1) View.VISIBLE else View.GONE
            panelSync.visibility = if (active == 2) View.VISIBLE else View.GONE

            listOf(tabMirror, tabMac, tabSync).forEachIndexed { i, btn ->
                btn.setBackgroundResource(if (i == active) R.drawable.pill_primary else android.R.color.transparent)
                btn.setTextColor(if (i == active) Color.WHITE else Color.parseColor("#66141416"))
            }
        }

        tabMirror.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(0) }
        tabMac.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(1) }
        tabSync.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(2) }
        selectTab(0)

        BridgeService.onStatusChange = { msg -> statusText.text = msg }
        BridgeService.onConnectedChange = { connected ->
            statusBadge.text = if (connected) "● Connected" else "○ Offline"
            statusBadge.setTextColor(Color.parseColor(if (connected) "#22A047" else "#66141416"))
        }
        BridgeService.onCastRequested = { requestScreenCast() }
        BridgeService.onMacFrame = { bmp ->
            macScreenImg.setImageBitmap(bmp)
            macPlaceholder.visibility = View.GONE
            macScreenImg.visibility = View.VISIBLE
        }

        val prefs = getSharedPreferences("mirrorlink", MODE_PRIVATE)
        ipInput.setText(prefs.getString("mac_ip", ""))

        findViewById<Button>(R.id.discoverBtn).setOnClickListener { discoverMac() }
        findViewById<Button>(R.id.qrBtn).setOnClickListener {
            qrLauncher.launch(ScanOptions().apply {
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan the QR code in MirrorLink on your Mac")
                setBeepEnabled(false)
                setOrientationLocked(true)
            })
        }
        findViewById<Button>(R.id.connectBtn).setOnClickListener {
            val ip = ipInput.text.toString().trim()
            if (ip.isEmpty()) statusText.text = "Enter IP, Auto-Find, or Scan QR"
            else connectToMac(ip, 8765)
        }
        findViewById<Button>(R.id.startCastBtn).setOnClickListener { requestScreenCast() }
        findViewById<Button>(R.id.stopCastBtn).setOnClickListener {
            startService(Intent(this, BridgeService::class.java).apply { action = BridgeService.ACTION_STOP_CAST })
            statusText.text = "Mirroring stopped"
        }

        findViewById<Button>(R.id.macCastStartBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "start_mac_cast"))
        }
        findViewById<Button>(R.id.macCastStopBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "stop_mac_cast"))
            macScreenImg.visibility = View.GONE
            macPlaceholder.visibility = View.VISIBLE
        }

        val trackpad = findViewById<View>(R.id.macTrackpad)
        trackpad.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    touchDownMs = System.currentTimeMillis()
                    movedDist = 0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastTouchX) * 1.4f
                    val dy = (event.y - lastTouchY) * 1.4f
                    lastTouchX = event.x
                    lastTouchY = event.y
                    movedDist += kotlin.math.hypot(dx, dy)
                    BridgeService.sendMacControl(JSONObject().apply {
                        put("action", "move")
                        put("dx", dx.toInt())
                        put("dy", dy.toInt())
                    })
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (movedDist < 14f && System.currentTimeMillis() - touchDownMs < 250) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        BridgeService.sendMacControl(JSONObject().put("action", "click"))
                    }
                    true
                }
                else -> false
            }
        }

        findViewById<Button>(R.id.rightClickBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("right", true))
        }
        findViewById<Button>(R.id.scrollUpBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "scroll").put("dy", 4))
        }
        findViewById<Button>(R.id.scrollDownBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "scroll").put("dy", -4))
        }

        val macTextInput = findViewById<EditText>(R.id.macTextInput)
        findViewById<Button>(R.id.sendTextBtn).setOnClickListener {
            val txt = macTextInput.text.toString()
            if (txt.isNotEmpty()) {
                BridgeService.sendMacControl(JSONObject().put("action", "text").put("text", txt))
                macTextInput.setText("")
            }
        }
        findViewById<Button>(R.id.macEnterBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "key").put("key", "enter"))
        }
        findViewById<Button>(R.id.macBackBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "key").put("key", "backspace"))
        }

        findViewById<Button>(R.id.volDownBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_down"))
        }
        findViewById<Button>(R.id.muteBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "mute"))
        }
        findViewById<Button>(R.id.volUpBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_up"))
        }
        findViewById<Button>(R.id.playPauseBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "play_pause"))
        }
        findViewById<Button>(R.id.lockMacBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "lock"))
        }

        findViewById<Button>(R.id.accessBtn).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.notifBtn).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    override fun onDestroy() {
        BridgeService.onStatusChange = null
        BridgeService.onConnectedChange = null
        BridgeService.onCastRequested = null
        BridgeService.onMacFrame = null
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
