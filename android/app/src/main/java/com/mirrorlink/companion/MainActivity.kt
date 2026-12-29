package com.mirrorlink.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var ipInput: EditText
    private lateinit var statusText: TextView
    private lateinit var statusBadge: TextView
    private lateinit var macScreenImg: ImageView
    private lateinit var macPlaceholder: TextView
    private lateinit var filesEmptyText: TextView
    private lateinit var filesTransferList: LinearLayout
    private lateinit var accessBtn: Button
    private lateinit var notifBtn: Button
    private lateinit var selectedAppsCountText: TextView
    private lateinit var mainScrollView: View
    private lateinit var bottomTabBar: View
    private lateinit var trackpadLandscapeOverlay: View
    private lateinit var macSplitOverlay: View
    private lateinit var splitMacScreenImg: ImageView
    private lateinit var splitMacPlaceholder: TextView
    private lateinit var screenOffOverlay: View
    private var savedBrightness = -1f
    private var lastDimTapMs = 0L

    private var dragLocked = false
    private val transferStatusViews = mutableMapOf<String, TextView>()
    private val fileChunkBytes = 512 * 1024 // 512 KB streaming chunks (unlimited size)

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

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()
            if (!spoken.isNullOrEmpty()) {
                BridgeService.sendMacControl(JSONObject().put("action", "text").put("text", spoken))
                statusText.text = "Sent voice: $spoken"
            }
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uris.forEach { sendFileToMac(it) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<DustSplashView>(R.id.dustSplashView).start()

        val neededPerms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            neededPerms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            neededPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (neededPerms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, neededPerms.toTypedArray(), 101)
        }

        ipInput = findViewById(R.id.macIpInput)
        statusText = findViewById(R.id.statusText)
        statusBadge = findViewById(R.id.statusBadge)
        macScreenImg = findViewById(R.id.macScreenImg)
        macPlaceholder = findViewById(R.id.macPlaceholder)
        filesEmptyText = findViewById(R.id.filesEmptyText)
        filesTransferList = findViewById(R.id.filesTransferList)
        accessBtn = findViewById(R.id.accessBtn)
        notifBtn = findViewById(R.id.notifBtn)
        selectedAppsCountText = findViewById(R.id.selectedAppsCountText)
        mainScrollView = findViewById(R.id.mainScrollView)
        bottomTabBar = findViewById(R.id.bottomTabBar)
        trackpadLandscapeOverlay = findViewById(R.id.trackpadLandscapeOverlay)
        macSplitOverlay = findViewById(R.id.macSplitOverlay)
        splitMacScreenImg = findViewById(R.id.splitMacScreenImg)
        splitMacPlaceholder = findViewById(R.id.splitMacPlaceholder)
        screenOffOverlay = findViewById(R.id.screenOffOverlay)

        val panelMirror = findViewById<View>(R.id.panelMirror)
        val panelMac = findViewById<View>(R.id.panelMac)
        val panelFiles = findViewById<View>(R.id.panelFiles)
        val panelSync = findViewById<View>(R.id.panelSync)
        val panelAbout = findViewById<View>(R.id.panelAbout)

        val tabMirror = findViewById<Button>(R.id.tabMirror)
        val tabMac = findViewById<Button>(R.id.tabMac)
        val tabFiles = findViewById<Button>(R.id.tabFiles)
        val tabSync = findViewById<Button>(R.id.tabSync)
        val tabAbout = findViewById<Button>(R.id.tabAbout)

        fun selectTab(active: Int) {
            panelMirror.visibility = if (active == 0) View.VISIBLE else View.GONE
            panelMac.visibility = if (active == 1) View.VISIBLE else View.GONE
            panelFiles.visibility = if (active == 2) View.VISIBLE else View.GONE
            panelSync.visibility = if (active == 3) View.VISIBLE else View.GONE
            panelAbout.visibility = if (active == 4) View.VISIBLE else View.GONE

            listOf(tabMirror, tabMac, tabFiles, tabSync, tabAbout).forEachIndexed { i, btn ->
                btn.setBackgroundResource(if (i == active) R.drawable.pill_primary else android.R.color.transparent)
                btn.setTextColor(if (i == active) Color.WHITE else Color.parseColor("#66141416"))
            }
        }

        tabMirror.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(0) }
        tabMac.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(1) }
        tabFiles.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(2) }
        tabSync.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(3) }
        tabAbout.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(4) }
        selectTab(0)

        BridgeService.onStatusChange = { msg -> statusText.text = msg }
        BridgeService.onConnectedChange = { connected ->
            statusBadge.text = if (connected) "● Connected" else "○ Offline"
            statusBadge.setTextColor(Color.parseColor(if (connected) "#22A047" else "#66141416"))
        }
        BridgeService.onCastRequested = { requestScreenCast() }
        BridgeService.onScreenDimChanged = { dim -> setScreenDim(dim) }
        BridgeService.onCastStopped = { restoreBrightnessAfterCast() }
        screenOffOverlay.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastDimTapMs < 400L) setScreenDim(false)
            lastDimTapMs = now
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (screenOffOverlay.visibility == View.VISIBLE) setScreenDim(false)
                else if (macSplitOverlay.visibility == View.VISIBLE) exitMacSplitMode()
                else if (trackpadLandscapeOverlay.visibility == View.VISIBLE) exitLandscapeTrackpad()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        BridgeService.onMacFrame = { bmp ->
            macScreenImg.setImageBitmap(bmp)
            macPlaceholder.visibility = View.GONE
            macScreenImg.visibility = View.VISIBLE
            splitMacScreenImg.setImageBitmap(bmp)
            splitMacPlaceholder.visibility = View.GONE
            splitMacScreenImg.visibility = View.VISIBLE
        }
        BridgeService.onFileSentAck = { name, ok, err ->
            val tv = transferStatusViews[name]
            if (tv != null) {
                tv.text = if (ok) "Sent ✓" else (err ?: "Failed")
                tv.setTextColor(Color.parseColor(if (ok) "#22A047" else "#D93025"))
            }
            statusText.text = if (ok) "Saved on Mac: $name" else "Transfer failed: $name"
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
            val disabled = BridgeService.setAccessibilityEnabled(this, false)
            restoreBrightnessAfterCast()
            updatePermissionBadges()
            statusText.text = if (disabled) "Mirroring stopped — Accessibility off for GPay"
                else "Mirroring stopped — brightness set to 50%"
        }
        findViewById<Button>(R.id.gpayPauseBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            startService(Intent(this, BridgeService::class.java).apply { action = BridgeService.ACTION_STOP_CAST })
            restoreBrightnessAfterCast()
            val disabled = BridgeService.setAccessibilityEnabled(this, false)
            updatePermissionBadges()
            if (disabled) {
                statusText.text = "Accessibility turned OFF — GPay is ready to use"
            } else {
                statusText.text = "Turn OFF MirrorLink in Accessibility for GPay"
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        findViewById<Button>(R.id.sendFilesBtn).setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }
        findViewById<View>(R.id.pickPhotosRow).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            filePickerLauncher.launch(arrayOf("image/*", "video/*"))
        }
        findViewById<View>(R.id.pickDocsRow).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            filePickerLauncher.launch(arrayOf("application/pdf", "text/*", "application/msword", "application/vnd.openxmlformats-officedocument.*"))
        }
        findViewById<View>(R.id.pickAllRow).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.macCastStartBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "start_mac_cast"))
        }
        findViewById<Button>(R.id.macCastStopBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "stop_mac_cast"))
            macScreenImg.visibility = View.GONE
            macPlaceholder.visibility = View.VISIBLE
            splitMacScreenImg.visibility = View.GONE
            splitMacPlaceholder.visibility = View.VISIBLE
        }
        findViewById<Button>(R.id.macHalfScreenBtn).setOnClickListener {
            enterMacSplitMode()
        }
        findViewById<Button>(R.id.splitExitBtn).setOnClickListener {
            exitMacSplitMode()
        }

        // Attach MacBook Air multi-touch gestures to both inline and landscape trackpads
        attachTrackpadGestures(findViewById(R.id.macTrackpad))
        attachTrackpadGestures(findViewById(R.id.fsTrackpad))
        attachTrackpadGestures(findViewById(R.id.splitTrackpad))

        findViewById<Button>(R.id.openLandscapeTrackpadBtn).setOnClickListener {
            enterLandscapeTrackpad()
        }
        findViewById<Button>(R.id.fsExitTrackpadBtn).setOnClickListener {
            exitLandscapeTrackpad()
        }
        findViewById<Button>(R.id.fsLeftClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click"))
        }
        findViewById<Button>(R.id.fsRightClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("right", true))
        }
        findViewById<Button>(R.id.fsMissionBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "mission_control"))
        }
        findViewById<Button>(R.id.fsSpaceLeftBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "space_left"))
        }
        findViewById<Button>(R.id.fsSpaceRightBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "space_right"))
        }
        findViewById<Button>(R.id.fsVolDownBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_down"))
        }
        findViewById<Button>(R.id.fsVolUpBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_up"))
        }
        findViewById<Button>(R.id.fsPlayPauseBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "play_pause"))
        }
        findViewById<Button>(R.id.fsMicBtn).setOnClickListener {
            try {
                voiceLauncher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak text to type on your Mac")
                })
            } catch (_: Exception) {
                statusText.text = "Voice recognition unavailable"
            }
        }
        findViewById<Button>(R.id.fsKeyboardBtn).setOnClickListener {
            val input = EditText(this).apply { hint = "Type text to Mac..." }
            AlertDialog.Builder(this)
                .setTitle("Send Text to Mac")
                .setView(input)
                .setPositiveButton("Send") { _, _ ->
                    val txt = input.text.toString()
                    if (txt.isNotEmpty()) BridgeService.sendMacControl(JSONObject().put("action", "text").put("text", txt))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        attachRepeatBackspace(findViewById(R.id.fsBackspaceBtn))
        findViewById<Button>(R.id.fsEnterBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "key").put("key", "enter"))
        }
        findViewById<Button>(R.id.fsLockBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "lock"))
        }

        val dragLockBtn = findViewById<Button>(R.id.dragLockBtn)
        val fsDragLockBtn = findViewById<Button>(R.id.fsDragLockBtn)
        val splitDragLockBtn = findViewById<Button>(R.id.splitDragLockBtn)
        fun syncDragLockUi() {
            dragLockBtn.text = if (dragLocked) "Drag: On" else "Drag: Off"
            dragLockBtn.setBackgroundResource(if (dragLocked) R.drawable.pill_primary else R.drawable.pill_secondary)
            dragLockBtn.setTextColor(if (dragLocked) Color.WHITE else Color.parseColor("#141416"))
            fsDragLockBtn.text = if (dragLocked) "Drag Lock: On" else "Drag Lock: Off"
            fsDragLockBtn.setBackgroundResource(if (dragLocked) R.drawable.pill_primary else R.drawable.pill_secondary)
            fsDragLockBtn.setTextColor(if (dragLocked) Color.WHITE else Color.parseColor("#0071E3"))
            splitDragLockBtn.text = if (dragLocked) "Drag: On" else "Drag: Off"
            splitDragLockBtn.setBackgroundResource(if (dragLocked) R.drawable.pill_primary else R.drawable.pill_secondary)
            splitDragLockBtn.setTextColor(if (dragLocked) Color.WHITE else Color.parseColor("#0071E3"))
        }
        val toggleDragLock = {
            dragLocked = !dragLocked
            BridgeService.sendMacControl(JSONObject().put("action", if (dragLocked) "down" else "up"))
            syncDragLockUi()
        }
        dragLockBtn.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); toggleDragLock() }
        fsDragLockBtn.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); toggleDragLock() }
        splitDragLockBtn.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); toggleDragLock() }

        findViewById<Button>(R.id.splitLeftClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click"))
        }
        findViewById<Button>(R.id.splitRightClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("right", true))
        }
        findViewById<Button>(R.id.splitMiddleClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "middle"))
        }
        findViewById<Button>(R.id.splitMissionBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "mission_control"))
        }
        findViewById<Button>(R.id.splitSpaceLeftBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "space_left"))
        }
        findViewById<Button>(R.id.splitSpaceRightBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", "space_right"))
        }
        findViewById<Button>(R.id.splitVolDownBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_down"))
        }
        findViewById<Button>(R.id.splitVolUpBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "vol_up"))
        }
        findViewById<Button>(R.id.splitPlayPauseBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "play_pause"))
        }
        findViewById<Button>(R.id.splitMicBtn).setOnClickListener {
            try {
                voiceLauncher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak text to type on your Mac")
                })
            } catch (_: Exception) {
                statusText.text = "Voice recognition unavailable"
            }
        }
        findViewById<Button>(R.id.splitKeyboardBtn).setOnClickListener {
            val input = EditText(this).apply { hint = "Type text to Mac..." }
            AlertDialog.Builder(this)
                .setTitle("Send Text to Mac")
                .setView(input)
                .setPositiveButton("Send") { _, _ ->
                    val txt = input.text.toString()
                    if (txt.isNotEmpty()) BridgeService.sendMacControl(JSONObject().put("action", "text").put("text", txt))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        attachRepeatBackspace(findViewById(R.id.splitBackspaceBtn))
        findViewById<Button>(R.id.splitEnterBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "key").put("key", "enter"))
        }
        findViewById<Button>(R.id.splitLockBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "lock"))
        }
        findViewById<Button>(R.id.middleClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "middle"))
        }
        findViewById<Button>(R.id.fsMiddleClickBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "middle"))
        }
        findViewById<Button>(R.id.rightClickBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "right"))
        }
        findViewById<Button>(R.id.scrollUpBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "scroll").put("dy", 80).put("dx", 0))
        }
        findViewById<Button>(R.id.scrollDownBtn).setOnClickListener {
            BridgeService.sendMacControl(JSONObject().put("action", "scroll").put("dy", -80).put("dx", 0))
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
        attachRepeatBackspace(findViewById(R.id.macBackBtn))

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

        // Permissions + live checkmarks
        accessBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        notifBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        // Clipboard Sync button & permission info
        val clipboardStatusText = findViewById<TextView>(R.id.clipboardStatusText)
        findViewById<Button>(R.id.sendClipboardBtn).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (!BridgeService.isConnected()) {
                clipboardStatusText.text = "Connect to your Mac first"
                statusText.text = "Connect to your Mac first"
                return@setOnClickListener
            }
            val sent = BridgeService.sendClipboardFromContext(this, force = true)
            if (sent.isNotEmpty()) {
                clipboardStatusText.text = "Sent ${sent.length} chars to Mac clipboard"
                statusText.text = "Clipboard sent to Mac (${sent.length} chars)"
            } else {
                clipboardStatusText.text = "Phone clipboard is empty (or blocked in background)"
            }
        }
        findViewById<Button>(R.id.clipboardPermBtn).setOnClickListener {
            val hasReadLogs = ContextCompat.checkSelfPermission(
                this,
                "android.permission.READ_LOGS"
            ) == PackageManager.PERMISSION_GRANTED
            val msg = if (hasReadLogs) {
                "Background clipboard permission is granted! Copy on either device and paste directly on the other."
            } else {
                "Two-way sync works automatically whenever MirrorLink is open or you tap 'Send Clipboard to Mac'. Android 10+ limits background clipboard reads."
            }
            AlertDialog.Builder(this)
                .setTitle("Clipboard Sync Permission")
                .setMessage(msg)
                .setPositiveButton("Open App Settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                }
                .setNegativeButton("Close", null)
                .show()
        }

        // Notification filter controls
        val skipOngoingSwitch = findViewById<SwitchCompat>(R.id.skipOngoingSwitch)
        val filterAppsSwitch = findViewById<SwitchCompat>(R.id.filterAppsSwitch)
        skipOngoingSwitch.isChecked = prefs.getBoolean("skip_ongoing_notifs", true)
        filterAppsSwitch.isChecked = prefs.getBoolean("filter_apps_only", false)

        skipOngoingSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("skip_ongoing_notifs", checked).apply()
        }
        filterAppsSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("filter_apps_only", checked).apply()
            updateSelectedAppsLabel()
        }
        findViewById<Button>(R.id.chooseNotifAppsBtn).setOnClickListener {
            showAppFilterDialog()
        }

        updatePermissionBadges()
        updateSelectedAppsLabel()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && BridgeService.isConnected()) {
            BridgeService.sendClipboardFromContext(this, force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (BridgeService.isConnectedToWifiClient(this)) {
            BridgeService.tryAutoEnableWirelessDebugging(this)
        }
        if (BridgeService.isConnected()) {
            BridgeService.sendClipboardFromContext(this, force = false)
        }
        updatePermissionBadges()
        updateSelectedAppsLabel()
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (MirrorAccessibilityService.instance != null) return true
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("$packageName/")
    }

    private fun isNotificationAccessEnabled(): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }

    private fun updatePermissionBadges() {
        val accOk = isAccessibilityEnabled()
        accessBtn.text = if (accOk) "✓ Mac Touch Control Enabled" else "Enable Mac Touch Control"
        accessBtn.setTextColor(Color.parseColor(if (accOk) "#22A047" else "#0071E3"))

        val notifOk = isNotificationAccessEnabled()
        notifBtn.text = if (notifOk) "✓ Notification Access Enabled" else "Enable Notification Access"
        notifBtn.setTextColor(Color.parseColor(if (notifOk) "#22A047" else "#0071E3"))
    }

    private fun updateSelectedAppsLabel() {
        val prefs = getSharedPreferences("mirrorlink", MODE_PRIVATE)
        val onlySelected = prefs.getBoolean("filter_apps_only", false)
        val allowed = prefs.getStringSet("allowed_notif_pkgs", emptySet()) ?: emptySet()
        selectedAppsCountText.text = if (onlySelected) {
            if (allowed.isEmpty()) "0 apps selected (none will be sent)"
            else "${allowed.size} app(s) allowed"
        } else {
            "All non-ongoing apps allowed"
        }
    }

    private data class NotifAppEntry(
        val pkg: String,
        val label: String,
        val sourceTag: String,
        val isDuplicateName: Boolean
    )

    private fun resolveAppSourceTag(info: ApplicationInfo): String {
        val pkg = info.packageName.lowercase()
        return when {
            pkg.startsWith("com.google.") -> "Google"
            pkg.startsWith("com.coloros.") || pkg.startsWith("com.oplus.") || pkg.startsWith("com.oppo.") || pkg.startsWith("com.heytap.") || pkg.startsWith("com.oneplus.") || pkg.startsWith("com.realme.") -> "System UI"
            pkg.startsWith("com.android.") -> "Android"
            pkg.startsWith("com.samsung.") -> "Samsung"
            pkg.startsWith("com.whatsapp") || pkg.startsWith("com.instagram") || pkg.startsWith("com.facebook") || pkg.startsWith("com.meta.") -> "Meta"
            pkg.startsWith("com.microsoft.") -> "Microsoft"
            (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 -> "System"
            else -> "App"
        }
    }

    private fun showAppFilterDialog() {
        val pm = packageManager
        val rawApps = pm.getInstalledApplications(0)
            .filter { it.packageName != packageName && pm.getLaunchIntentForPackage(it.packageName) != null }
            .distinctBy { it.packageName }
            .map { info -> Triple(info, pm.getApplicationLabel(info).toString().trim(), resolveAppSourceTag(info)) }

        if (rawApps.isEmpty()) {
            statusText.text = "No apps found to filter"
            return
        }

        val nameCounts = rawApps.groupingBy { it.second.lowercase() }.eachCount()
        val allApps = rawApps
            .map { (info, label, tag) ->
                NotifAppEntry(
                    pkg = info.packageName,
                    label = label,
                    sourceTag = tag,
                    isDuplicateName = (nameCounts[label.lowercase()] ?: 0) > 1
                )
            }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.pkg.lowercase() }))

        val prefs = getSharedPreferences("mirrorlink", MODE_PRIVATE)
        val currentAllowed = (prefs.getStringSet("allowed_notif_pkgs", emptySet()) ?: emptySet()).toMutableSet()
        val iconCache = mutableMapOf<String, Drawable?>()
        var showSelectedOnly = false
        var currentQuery = ""
        var filteredApps = allApps

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_notif_apps)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.86f).toInt()
            )
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply { dimAmount = 0.36f }
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        val subtitle = dialog.findViewById<TextView>(R.id.notifDialogSubtitle)
        val closeBtn = dialog.findViewById<Button>(R.id.notifDialogCloseBtn)
        val searchInput = dialog.findViewById<EditText>(R.id.notifSearchInput)
        val filterAllBtn = dialog.findViewById<Button>(R.id.notifFilterAllBtn)
        val filterSelectedBtn = dialog.findViewById<Button>(R.id.notifFilterSelectedBtn)
        val selectAllBtn = dialog.findViewById<Button>(R.id.notifSelectAllBtn)
        val clearAllBtn = dialog.findViewById<Button>(R.id.notifClearAllBtn)
        val listView = dialog.findViewById<ListView>(R.id.notifAppsListView)
        val emptyText = dialog.findViewById<TextView>(R.id.notifAppsEmptyText)
        val cancelBtn = dialog.findViewById<Button>(R.id.notifDialogCancelBtn)
        val saveBtn = dialog.findViewById<Button>(R.id.notifDialogSaveBtn)

        fun updateHeaderCounts() {
            val count = currentAllowed.size
            subtitle.text = if (count == 0) "No apps selected yet" else "$count app${if (count == 1) "" else "s"} allowed on your Mac"
            filterSelectedBtn.text = if (count > 0) "Selected ($count)" else "Selected"
            saveBtn.text = if (count > 0) "Save ($count)" else "Save"
        }

        fun syncFilterPills() {
            filterAllBtn.setBackgroundResource(if (!showSelectedOnly) R.drawable.pill_primary else R.drawable.pill_secondary)
            filterAllBtn.setTextColor(if (!showSelectedOnly) Color.WHITE else Color.parseColor("#141416"))
            filterSelectedBtn.setBackgroundResource(if (showSelectedOnly) R.drawable.pill_primary else R.drawable.pill_secondary)
            filterSelectedBtn.setTextColor(if (showSelectedOnly) Color.WHITE else Color.parseColor("#141416"))
        }

        val inflater = LayoutInflater.from(this)
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredApps.size
            override fun getItem(position: Int): NotifAppEntry = filteredApps[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: inflater.inflate(R.layout.item_notif_app, parent, false)
                val entry = filteredApps[position]
                val iconView = row.findViewById<ImageView>(R.id.appRowIcon)
                val nameView = row.findViewById<TextView>(R.id.appRowName)
                val badgeView = row.findViewById<TextView>(R.id.appRowBadge)
                val pkgView = row.findViewById<TextView>(R.id.appRowPkg)
                val sw = row.findViewById<SwitchCompat>(R.id.appRowSwitch)

                val icon = iconCache.getOrPut(entry.pkg) {
                    try {
                        pm.getApplicationIcon(entry.pkg)
                    } catch (_: Exception) {
                        null
                    }
                }
                if (icon != null) {
                    iconView.setImageDrawable(icon)
                } else {
                    iconView.setImageResource(android.R.drawable.sym_def_app_icon)
                }

                nameView.text = entry.label
                if (entry.isDuplicateName) {
                    badgeView.visibility = View.VISIBLE
                    badgeView.text = entry.sourceTag
                } else {
                    badgeView.visibility = View.GONE
                }
                pkgView.text = entry.pkg
                sw.isChecked = currentAllowed.contains(entry.pkg)
                return row
            }
        }
        listView.adapter = adapter

        fun applyFilter() {
            val q = currentQuery.trim().lowercase()
            filteredApps = allApps.filter { entry ->
                val matchesTab = !showSelectedOnly || currentAllowed.contains(entry.pkg)
                val matchesQuery = q.isEmpty() ||
                    entry.label.lowercase().contains(q) ||
                    entry.pkg.lowercase().contains(q) ||
                    entry.sourceTag.lowercase().contains(q)
                matchesTab && matchesQuery
            }
            emptyText.visibility = if (filteredApps.isEmpty()) View.VISIBLE else View.GONE
            listView.visibility = if (filteredApps.isEmpty()) View.GONE else View.VISIBLE
            adapter.notifyDataSetChanged()
            updateHeaderCounts()
        }

        listView.setOnItemClickListener { view, _, position, _ ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val entry = filteredApps[position]
            if (currentAllowed.contains(entry.pkg)) currentAllowed.remove(entry.pkg)
            else currentAllowed.add(entry.pkg)
            if (showSelectedOnly) {
                applyFilter()
            } else {
                adapter.notifyDataSetChanged()
                updateHeaderCounts()
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString() ?: ""
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        filterAllBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showSelectedOnly = false
            syncFilterPills()
            applyFilter()
        }
        filterSelectedBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showSelectedOnly = true
            syncFilterPills()
            applyFilter()
        }
        selectAllBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            filteredApps.forEach { currentAllowed.add(it.pkg) }
            applyFilter()
        }
        clearAllBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            currentAllowed.clear()
            applyFilter()
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        saveBtn.setOnClickListener {
            prefs.edit()
                .putStringSet("allowed_notif_pkgs", currentAllowed.toSet())
                .putBoolean("filter_apps_only", true)
                .apply()
            findViewById<SwitchCompat>(R.id.filterAppsSwitch).isChecked = true
            updateSelectedAppsLabel()
            statusText.text = "Updated notification filter (${currentAllowed.size} apps)"
            dialog.dismiss()
        }

        syncFilterPills()
        applyFilter()
        dialog.show()
    }

    private fun setScreenDim(dim: Boolean) {
        val lp = window.attributes
        if (dim) {
            if (!Settings.System.canWrite(this)) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                    statusText.text = "Allow 'Modify system settings' so Dim works over all apps"
                } catch (_: Exception) {}
            }
            if (screenOffOverlay.visibility != View.VISIBLE) {
                savedBrightness = lp.screenBrightness
            }
            lp.screenBrightness = 0.01f
            window.attributes = lp
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            screenOffOverlay.visibility = View.VISIBLE
        } else {
            lp.screenBrightness = if (savedBrightness > 0f) savedBrightness else -1f
            window.attributes = lp
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            screenOffOverlay.visibility = View.GONE
            if (Settings.System.canWrite(this)) {
                try {
                    val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                    if (cur <= 5) {
                        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun restoreBrightnessAfterCast() {
        screenOffOverlay.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        savedBrightness = 0.5f
        val lp = window.attributes
        lp.screenBrightness = 0.5f
        window.attributes = lp
        try {
            if (Settings.System.canWrite(this)) {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    128
                )
            }
        } catch (_: Exception) {}
    }

    private fun enterLandscapeTrackpad() {
        mainScrollView.visibility = View.GONE
        bottomTabBar.visibility = View.GONE
        trackpadLandscapeOverlay.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatBackspace(btn: Button) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val sendDel = {
            BridgeService.sendMacControl(JSONObject().put("action", "key").put("key", "backspace"))
        }
        val repeater = object : Runnable {
            override fun run() {
                sendDel()
                handler.postDelayed(this, 75L)
            }
        }
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    sendDel()
                    handler.postDelayed(repeater, 380L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(repeater)
                    true
                }
                else -> false
            }
        }
    }

    private fun enterMacSplitMode() {
        mainScrollView.visibility = View.GONE
        bottomTabBar.visibility = View.GONE
        trackpadLandscapeOverlay.visibility = View.GONE
        macSplitOverlay.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (splitMacScreenImg.visibility != View.VISIBLE) {
            BridgeService.sendMacControl(JSONObject().put("action", "start_mac_cast"))
        }
    }

    private fun exitMacSplitMode() {
        macSplitOverlay.visibility = View.GONE
        mainScrollView.visibility = View.VISIBLE
        bottomTabBar.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun exitLandscapeTrackpad() {
        trackpadLandscapeOverlay.visibility = View.GONE
        mainScrollView.visibility = View.VISIBLE
        bottomTabBar.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTrackpadGestures(view: View) {
        var lastX = 0f
        var lastY = 0f
        var startX = 0f
        var startY = 0f
        var downMs = 0L
        var maxPointers = 0
        var totalMove = 0f
        var gestureFired = false
        var lastTapUpMs = 0L
        var tapHoldDragging = false
        var remX = 0f
        var remY = 0f
        var sRemX = 0f
        var sRemY = 0f

        view.setOnTouchListener { v, event ->
            val count = event.pointerCount
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    lastX = event.x
                    lastY = event.y
                    startX = event.x
                    startY = event.y
                    val now = System.currentTimeMillis()
                    downMs = now
                    maxPointers = 1
                    totalMove = 0f
                    gestureFired = false
                    remX = 0f
                    remY = 0f
                    sRemX = 0f
                    sRemY = 0f
                    // KDE Connect-style double-tap & hold to drag windows / select text
                    if (!dragLocked && now - lastTapUpMs < 260L) {
                        tapHoldDragging = true
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        BridgeService.sendMacControl(JSONObject().put("action", "down"))
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (count > maxPointers) maxPointers = count
                    // Reset centroid so switching from 1 -> 2 -> 3 fingers doesn't jump
                    var cx = 0f
                    var cy = 0f
                    for (i in 0 until count) {
                        cx += event.getX(i)
                        cy += event.getY(i)
                    }
                    lastX = cx / count
                    lastY = cy / count
                    startX = lastX
                    startY = lastY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    var cx = 0f
                    var cy = 0f
                    for (i in 0 until count) {
                        cx += event.getX(i)
                        cy += event.getY(i)
                    }
                    cx /= count
                    cy /= count
                    val dx = cx - lastX
                    val dy = cy - lastY
                    lastX = cx
                    lastY = cy
                    totalMove += kotlin.math.hypot(dx, dy)

                    when (count) {
                        1 -> {
                            // Steady medium pointer sensitivity with sub-pixel accumulator
                            val speed = kotlin.math.hypot(dx, dy)
                            val accel = (1.1f + (speed * 0.03f)).coerceIn(1.1f, 2.0f)
                            remX += dx * accel
                            remY += dy * accel
                            val mx = remX.toInt()
                            val my = remY.toInt()
                            remX -= mx
                            remY -= my
                            if (mx != 0 || my != 0) {
                                BridgeService.sendMacControl(JSONObject().apply {
                                    put("action", "move")
                                    put("dx", mx)
                                    put("dy", my)
                                })
                            }
                        }
                        2 -> {
                            // Balanced smooth MacBook two-finger scrolling
                            sRemX += dx * 1.4f
                            sRemY += dy * 1.4f
                            val sx = sRemX.toInt()
                            val sy = sRemY.toInt()
                            sRemX -= sx
                            sRemY -= sy
                            if (sx != 0 || sy != 0) {
                                BridgeService.sendMacControl(JSONObject().apply {
                                    put("action", "scroll")
                                    put("dx", sx)
                                    put("dy", sy)
                                })
                            }
                        }
                        3 -> {
                            if (!gestureFired) {
                                val tdx = cx - startX
                                val tdy = cy - startY
                                val thresh = 70f
                                if (kotlin.math.abs(tdy) > thresh && kotlin.math.abs(tdy) > kotlin.math.abs(tdx)) {
                                    gestureFired = true
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    val name = if (tdy < 0) "mission_control" else "app_expose"
                                    BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", name))
                                } else if (kotlin.math.abs(tdx) > thresh && kotlin.math.abs(tdx) > kotlin.math.abs(tdy)) {
                                    gestureFired = true
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    val name = if (tdx < 0) "space_right" else "space_left"
                                    BridgeService.sendMacControl(JSONObject().put("action", "gesture").put("name", name))
                                }
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    val now = System.currentTimeMillis()
                    val dt = now - downMs
                    if (tapHoldDragging) {
                        BridgeService.sendMacControl(JSONObject().put("action", "up"))
                        tapHoldDragging = false
                        lastTapUpMs = 0L
                        return@setOnTouchListener true
                    }
                    if (!gestureFired && totalMove < 18f && dt < 280L) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        when (maxPointers) {
                            1 -> {
                                BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "left"))
                                lastTapUpMs = now
                            }
                            2 -> BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "right"))
                            3 -> BridgeService.sendMacControl(JSONObject().put("action", "click").put("button", "middle"))
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

    override fun onDestroy() {
        BridgeService.onStatusChange = null
        BridgeService.onConnectedChange = null
        BridgeService.onCastRequested = null
        BridgeService.onMacFrame = null
        BridgeService.onFileSentAck = null
        BridgeService.onScreenDimChanged = null
        BridgeService.onCastStopped = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }

    private fun addTransferRow(name: String, mime: String, sizeBytes: Long, initialStatus: String): TextView {
        filesEmptyText.visibility = View.GONE
        val (badgeLabel, badgeRes) = when {
            mime.startsWith("image/") || mime.startsWith("video/") -> Pair("IMG", R.drawable.file_tile_indigo)
            mime.contains("pdf") || name.endsWith(".pdf", true) -> Pair("PDF", R.drawable.file_tile_orange)
            else -> Pair("FILE", R.drawable.file_tile_blue)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
        }

        val badge = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setBackgroundResource(badgeRes)
            gravity = Gravity.CENTER
            text = badgeLabel
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val meta = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(11)
                marginEnd = dp(8)
            }
            orientation = LinearLayout.VERTICAL
        }

        val nameView = TextView(this).apply {
            text = name
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#141416"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }

        val sizeView = TextView(this).apply {
            text = formatSize(sizeBytes)
            textSize = 11f
            setTextColor(Color.parseColor("#66141416"))
        }

        val statusView = TextView(this).apply {
            text = initialStatus
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0071E3"))
        }

        meta.addView(nameView)
        meta.addView(sizeView)
        row.addView(badge)
        row.addView(meta)
        row.addView(statusView)

        if (filesTransferList.childCount > 0) {
            val divider = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    marginStart = dp(45)
                }
                setBackgroundColor(Color.parseColor("#14000000"))
            }
            filesTransferList.addView(divider, 0)
        }
        filesTransferList.addView(row, 0)
        transferStatusViews[name] = statusView
        return statusView
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        return Pair(name, size)
    }

    private fun sendFileToMac(uri: Uri) {
        val (name, size) = queryFileMeta(uri)
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val statusView = addTransferRow(name, mime, size, "Sending…")

        if (!BridgeService.isConnected()) {
            statusView.text = "Offline"
            statusView.setTextColor(Color.parseColor("#D93025"))
            statusText.text = "Connect to your Mac first"
            return
        }

        val transferId = UUID.randomUUID().toString().replace("-", "").take(16)
        statusText.text = "Sending $name (${formatSize(size)}) to Mac..."
        Thread {
            try {
                val started = BridgeService.sendJson(JSONObject().apply {
                    put("type", "file_start")
                    put("id", transferId)
                    put("name", name)
                    put("mime", mime)
                    put("size", size)
                })
                if (!started) throw IllegalStateException("Mac disconnected")

                val idBytes = transferId.toByteArray(Charsets.UTF_8)
                val headerSize = 2 + idBytes.size
                val buf = ByteArray(fileChunkBytes)
                var totalSent = 0L
                var lastPct = -1

                contentResolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break

                        // Backpressure: wait briefly if WebSocket send queue exceeds 2 MB
                        while (BridgeService.isConnected() && BridgeService.getQueueSize() > 2L * 1024L * 1024L) {
                            Thread.sleep(15L)
                        }
                        if (!BridgeService.isConnected()) throw IllegalStateException("Connection lost")

                        val packet = ByteArray(headerSize + read)
                        packet[0] = 0x04
                        packet[1] = idBytes.size.toByte()
                        System.arraycopy(idBytes, 0, packet, 2, idBytes.size)
                        System.arraycopy(buf, 0, packet, headerSize, read)

                        if (!BridgeService.sendBinary(packet)) {
                            throw IllegalStateException("Failed to send chunk")
                        }
                        totalSent += read

                        if (size > 0) {
                            val pct = ((totalSent * 100L) / size).toInt().coerceIn(0, 99)
                            if (pct != lastPct && (pct == 99 || pct - lastPct >= 2)) {
                                lastPct = pct
                                runOnUiThread {
                                    statusView.text = "$pct%"
                                    statusText.text = "Sending $name… $pct%"
                                }
                            }
                        } else if (totalSent % (2L * 1024L * 1024L) < fileChunkBytes) {
                            val snap = totalSent
                            runOnUiThread {
                                statusView.text = formatSize(snap)
                            }
                        }
                    }
                } ?: throw IllegalStateException("Cannot read file")

                BridgeService.sendJson(JSONObject().apply {
                    put("type", "file_end")
                    put("id", transferId)
                    put("name", name)
                    put("mime", mime)
                    put("size", totalSent)
                })
                runOnUiThread {
                    statusView.text = "Saving…"
                }
            } catch (e: Exception) {
                BridgeService.sendJson(JSONObject().apply {
                    put("type", "file_error")
                    put("id", transferId)
                    put("name", name)
                    put("error", e.message ?: "Transfer failed")
                })
                runOnUiThread {
                    statusView.text = "Error"
                    statusView.setTextColor(Color.parseColor("#D93025"))
                    statusText.text = "Send failed: ${e.message}"
                }
            }
        }.start()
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
                socket.soTimeout = 1500

                val query = "MIRRORLINK_DISCOVER".toByteArray()
                val targets = mutableSetOf<InetAddress>()
                targets.add(InetAddress.getByName("255.255.255.255"))
                try {
                    val en = NetworkInterface.getNetworkInterfaces()
                    while (en != null && en.hasMoreElements()) {
                        val ni = en.nextElement()
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                } catch (_: Exception) {}

                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                var received = false
                for (attempt in 0 until 3) {
                    for (t in targets) {
                        try {
                            socket.send(DatagramPacket(query, query.size, t, 8766))
                        } catch (_: Exception) {}
                    }
                    try {
                        socket.receive(reply)
                        received = true
                        break
                    } catch (_: Exception) {}
                }
                if (!received) throw java.net.SocketTimeoutException("No reply")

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
