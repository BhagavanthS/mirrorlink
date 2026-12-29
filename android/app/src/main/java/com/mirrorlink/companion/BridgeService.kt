package com.mirrorlink.companion

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.os.PowerManager
import androidx.core.content.ContextCompat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import android.net.Uri

class BridgeService : Service() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastClipboard = ""
    private var currentIp = ""
    private var currentPort = 8765
    private var stopped = false
    private var isSocketOpen = false
    private var isConnecting = false
    private var retryAttempt = 0
    private val retryRunnable = Runnable { connect() }
    private lateinit var clipboardManager: ClipboardManager

    private data class IncomingFile(
        val id: String,
        val name: String,
        val mime: String,
        val size: Long,
        val uri: Uri?,
        val file: File?,
        val stream: OutputStream,
        var received: Long = 0L
    )
    private val incomingFiles = mutableMapOf<String, IncomingFile>()

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var lastFrameMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    @Volatile private var audioStreaming = false
    @Volatile private var phoneAudioEnabled = true
    private var mutedByMirrorLink = false
    private var savedMusicVolume = -1
    private var macAudioTrack: AudioTrack? = null
    @Volatile private var macAudioOnPhone = false
    @Volatile private var wasCasting = false
    private var savedSysBrightness = -1
    private var savedSysBrightnessMode = -1
    private var isDimmed = false

    companion object {
        const val ACTION_CONNECT = "connect"
        const val ACTION_START_CAST = "start_cast"
        const val ACTION_STOP_CAST = "stop_cast"

        private var activeSocket: WebSocket? = null
        var onStatusChange: ((String) -> Unit)? = null
        var onConnectedChange: ((Boolean) -> Unit)? = null
        var onCastRequested: (() -> Unit)? = null
        var onMacFrame: ((Bitmap) -> Unit)? = null
        var onFileSentAck: ((String, Boolean, String?) -> Unit)? = null
        var onScreenDimChanged: ((Boolean) -> Unit)? = null
        var onCastStopped: (() -> Unit)? = null

        fun isConnected(): Boolean = activeSocket != null

        fun sendBinary(bytes: ByteArray): Boolean {
            val ws = activeSocket ?: return false
            return try {
                ws.send(bytes.toByteString())
            } catch (_: Exception) {
                false
            }
        }

        fun getQueueSize(): Long = activeSocket?.queueSize() ?: 0L

        fun isConnectedToWifiClient(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            } catch (_: Exception) {
                false
            }
        }

        fun isWirelessDebugEnabled(context: Context): Boolean {
            return try {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
            } catch (_: Exception) {
                false
            }
        }

        fun tryAutoEnableWirelessDebugging(context: Context): Boolean {
            if (!isConnectedToWifiClient(context)) return false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return try {
                Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                true
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Automatically toggles MirrorLink's own AccessibilityService when WRITE_SECURE_SETTINGS
         * is granted via ADB. Preserves all other enabled accessibility services.
         */
        fun setAccessibilityEnabled(context: Context, enabled: Boolean): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return try {
                val component = "${context.packageName}/${MirrorAccessibilityService::class.java.name}"
                val current = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                val items = current.split(':')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != component && !it.startsWith("${context.packageName}/.") }
                    .toMutableList()
                if (enabled) {
                    items.add(component)
                }
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    items.joinToString(":")
                )
                Settings.Secure.putInt(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    if (items.isNotEmpty()) 1 else 0
                )
                true
            } catch (_: Exception) {
                false
            }
        }

        fun sendJson(obj: JSONObject): Boolean {
            val ws = activeSocket ?: return false
            return try {
                ws.send(obj.toString())
            } catch (_: Exception) {
                false
            }
        }

        fun sendMacControl(obj: JSONObject) {
            obj.put("type", "mac_control")
            sendJson(obj)
        }

        fun sendClipboardFromContext(context: Context, force: Boolean = false): String {
            return try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
                if (text.isEmpty()) return ""
                sendJson(JSONObject().apply {
                    put("type", "clipboard")
                    put("text", text)
                    put("force", force)
                })
                text
            } catch (_: Exception) {
                ""
            }
        }
    }

    private fun updateStatus(msg: String) {
        mainHandler.post { onStatusChange?.invoke(msg) }
    }

    private fun updateConnected(connected: Boolean) {
        mainHandler.post { onConnectedChange?.invoke(connected) }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        try {
            val text = clipboardManager.primaryClip?.getItemAt(0)?.text?.toString()
                ?: return@OnPrimaryClipChangedListener
            if (text.isNotEmpty() && text != lastClipboard) {
                lastClipboard = text
                sendJson(JSONObject().apply {
                    put("type", "clipboard")
                    put("text", text)
                })
            }
        } catch (_: Exception) {}
    }

    private fun sendBatteryNow() {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        if (level >= 0 && scale > 0) {
            sendJson(JSONObject().apply {
                put("type", "battery")
                put("level", (level * 100) / scale)
                put("charging", charging)
            })
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = sendBatteryNow()
    }

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        createNotificationChannel()
        startForegroundCompat("MirrorLink ready", false)
    }

    private fun startForegroundCompat(text: String, forMediaProjection: Boolean) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29 && forMediaProjection) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopped = false
        when (intent?.action) {
            ACTION_START_CAST -> {
                val resultCode = intent.getIntExtra("result_code", Activity.RESULT_CANCELED)
                val data = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra("result_data", Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>("result_data")
                }
                if (resultCode == Activity.RESULT_OK && data != null) {
                    try {
                        startForegroundCompat("Mirroring screen to Mac", true)
                        startScreenCapture(resultCode, data)
                    } catch (e: Exception) {
                        updateStatus("Mirror error: ${e.message}")
                    }
                } else {
                    updateStatus("Screen capture permission missing")
                }
            }
            ACTION_STOP_CAST -> stopScreenCapture()
            else -> {
                val ip = intent?.getStringExtra("mac_ip")
                if (!ip.isNullOrEmpty()) {
                    val port = intent.getIntExtra("mac_port", 8765)
                    val sameTarget = ip == currentIp && port == currentPort
                    currentIp = ip
                    currentPort = port
                    if (!sameTarget || (!isSocketOpen && !isConnecting)) {
                        retryAttempt = 0
                        connect()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun scheduleReconnect(reason: String) {
        if (stopped || currentIp.isEmpty()) return
        mainHandler.removeCallbacks(retryRunnable)
        val delays = longArrayOf(800L, 1500L, 2500L, 4000L)
        val delay = delays[retryAttempt.coerceAtMost(delays.lastIndex)]
        retryAttempt++
        updateStatus("$reason — retrying in ${delay / 1000.0}s...")
        mainHandler.postDelayed(retryRunnable, delay)
    }

    private fun connect() {
        if (stopped || currentIp.isEmpty()) return
        mainHandler.removeCallbacks(retryRunnable)
        val prev = activeSocket
        activeSocket = null
        isSocketOpen = false
        isConnecting = true
        try { prev?.cancel() } catch (_: Exception) {}
        updateStatus("Connecting to $currentIp:$currentPort...")
        val req = Request.Builder().url("ws://$currentIp:$currentPort").build()
        var createdSocket: WebSocket? = null
        createdSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket) {
                    try { webSocket.cancel() } catch (_: Exception) {}
                    return
                }
                isConnecting = false
                isSocketOpen = true
                retryAttempt = 0
                updateConnected(true)
                updateStatus("Connected to Mac ($currentIp)")
                val onWifi = isConnectedToWifiClient(this@BridgeService)
                if (onWifi) {
                    tryAutoEnableWirelessDebugging(this@BridgeService)
                }
                sendJson(JSONObject().apply {
                    put("type", "hello")
                    put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("controlEnabled", MirrorAccessibilityService.instance != null)
                    put("onWifi", onWifi)
                    put("wirelessDebugEnabled", isWirelessDebugEnabled(this@BridgeService))
                })
                sendBatteryNow()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "clipboard" -> {
                            val content = obj.optString("text")
                            if (content.isNotEmpty() && content != lastClipboard) {
                                lastClipboard = content
                                mainHandler.post {
                                    try {
                                        clipboardManager.setPrimaryClip(ClipData.newPlainText("MirrorLink", content))
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                        "control" -> handleControl(obj)
                        "start_cast_request" -> mainHandler.post { onCastRequested?.invoke() }
                        "stop_cast_request" -> mainHandler.post { stopScreenCapture() }
                        "audio_option" -> {
                            phoneAudioEnabled = obj.optBoolean("phoneAudioOnMac", true)
                            macAudioOnPhone = obj.optBoolean("macAudioOnPhone", false)
                            if (!macAudioOnPhone) stopMacAudioTrack()
                            if (phoneAudioEnabled && mediaProjection != null) startAudioCapture(mediaProjection!!)
                            else if (!phoneAudioEnabled) stopAudioCapture()
                        }
                        "file" -> saveReceivedFile(obj.optString("name"), obj.optString("data"))
                        "file_start" -> startIncomingFile(obj)
                        "file_end" -> finishIncomingFile(obj.optString("id"), obj.optString("name"))
                        "file_error" -> abortIncomingFile(obj.optString("id"))
                        "file_sent_ack" -> {
                            val ackName = obj.optString("name")
                            val ok = obj.optBoolean("ok", true)
                            val err = if (ok) null else obj.optString("error", "Failed")
                            mainHandler.post { onFileSentAck?.invoke(ackName, ok, err) }
                        }
                        "mac_frame" -> {
                            val data = obj.optString("data")
                            if (data.isNotEmpty()) {
                                val bytes = Base64.decode(data, Base64.DEFAULT)
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (bmp != null) mainHandler.post { onMacFrame?.invoke(bmp) }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== activeSocket || bytes.size < 2) return
                when (bytes[0].toInt() and 0xFF) {
                    0x03 -> playMacAudioPcm(bytes.substring(1).toByteArray())
                    0x05 -> writeIncomingChunk(bytes.toByteArray())
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                activeSocket = null
                isSocketOpen = false
                isConnecting = false
                closeAllIncomingFiles()
                updateConnected(false)
                if (!stopped) {
                    scheduleReconnect("Disconnected")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeSocket) return
                activeSocket = null
                isSocketOpen = false
                isConnecting = false
                closeAllIncomingFiles()
                updateConnected(false)
                if (!stopped) {
                    scheduleReconnect("Connection failed: ${t.message ?: "check Wi-Fi"}")
                }
            }
        })
        activeSocket = createdSocket
    }

    private fun applySystemDim(dim: Boolean) {
        try {
            if (!Settings.System.canWrite(this)) {
                updateStatus("Enable 'Modify system settings' for MirrorLink to dim screen")
                return
            }
            if (dim) {
                if (!isDimmed) {
                    savedSysBrightness = Settings.System.getInt(
                        contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128
                    )
                    savedSysBrightnessMode = Settings.System.getInt(
                        contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                    isDimmed = true
                }
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 1)
                updateStatus("Phone dimmed (hardware brightness min)")
            } else {
                val target = if (savedSysBrightness in 1..255) savedSysBrightness else 128
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
                if (savedSysBrightnessMode >= 0) {
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        savedSysBrightnessMode
                    )
                }
                isDimmed = false
                updateStatus("Phone screen restored")
            }
        } catch (e: Exception) {
            updateStatus("Brightness error: ${e.message}")
        }
    }

    private fun handleControl(obj: JSONObject) {
        val action = obj.optString("action")
        if (action == "screen_dim") {
            val dim = obj.optBoolean("on", false)
            applySystemDim(dim)
            mainHandler.post { onScreenDimChanged?.invoke(dim) }
            return
        }
        val acc = MirrorAccessibilityService.instance ?: return
        when (action) {
            "tap" -> acc.performTap(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
            "long_press" -> acc.performLongPress(
                obj.optDouble("x", 0.5).toFloat(),
                obj.optDouble("y", 0.5).toFloat(),
                obj.optLong("duration", 650L)
            )
            "pinch" -> acc.performPinch(
                obj.optDouble("x", 0.5).toFloat(),
                obj.optDouble("y", 0.5).toFloat(),
                obj.optBoolean("zoomIn", true)
            )
            "swipe" -> acc.performSwipe(
                obj.optDouble("x1", 0.5).toFloat(),
                obj.optDouble("y1", 0.5).toFloat(),
                obj.optDouble("x2", 0.5).toFloat(),
                obj.optDouble("y2", 0.5).toFloat(),
                obj.optLong("duration", 220L)
            )
            "back" -> acc.pressBack()
            "home" -> acc.pressHome()
            "recents" -> acc.pressRecents()
            "notifications" -> acc.openNotifications()
            "open_app" -> {
                val pkg = obj.optString("package")
                if (pkg.isNotEmpty()) {
                    try {
                        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                        if (launchIntent != null) {
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            startActivity(launchIntent)
                            updateStatus("Opened $pkg")
                        }
                    } catch (_: Exception) {}
                }
            }
            "search" -> {
                try {
                    val searchIntent = Intent(android.app.SearchManager.INTENT_ACTION_GLOBAL_SEARCH).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(searchIntent)
                } catch (_: Exception) {
                    acc.pressHome()
                }
            }
            "mac_kbd_mode" -> acc.setSoftKeyboardHidden(obj.optBoolean("on", false))
            "text" -> acc.inputText(obj.optString("text"))
            "key" -> when (obj.optString("key")) {
                "backspace" -> acc.pressBackspace()
                "forward_delete" -> acc.pressForwardDelete()
                "arrow_left", "arrow_right", "arrow_up", "arrow_down", "home", "end" -> acc.moveCursor(obj.optString("key"))
                "select_all" -> acc.selectAll()
                "enter" -> acc.pressEnter()
                "escape" -> acc.pressBack()
            }
        }
    }

    private fun saveReceivedFile(name: String, base64Data: String) {
        if (name.isEmpty() || base64Data.isEmpty()) return
        try {
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MirrorLink")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MirrorLink")
                dir.mkdirs()
                FileOutputStream(File(dir, name)).use { it.write(bytes) }
            }
            sendJson(JSONObject().apply {
                put("type", "file_ack")
                put("name", name)
            })
        } catch (_: Exception) {}
    }

    private fun startIncomingFile(obj: JSONObject) {
        val id = obj.optString("id")
        val name = obj.optString("name", "file_${System.currentTimeMillis()}")
        val mime = obj.optString("mime", "application/octet-stream")
        val size = obj.optLong("size", 0L)
        if (id.isEmpty() || name.isEmpty()) return
        abortIncomingFile(id)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MirrorLink")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed")
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Cannot open output stream")
                incomingFiles[id] = IncomingFile(id, name, mime, size, uri, null, out)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MirrorLink")
                dir.mkdirs()
                val file = File(dir, name)
                incomingFiles[id] = IncomingFile(id, name, mime, size, null, file, FileOutputStream(file))
            }
            updateStatus("Receiving $name...")
        } catch (e: Exception) {
            updateStatus("Receive error: ${e.message}")
            sendJson(JSONObject().apply {
                put("type", "file_error")
                put("id", id)
                put("name", name)
                put("error", e.message ?: "Cannot create file")
            })
        }
    }

    private fun writeIncomingChunk(packet: ByteArray) {
        if (packet.size < 3) return
        val idLen = packet[1].toInt() and 0xFF
        if (packet.size < 2 + idLen) return
        val id = String(packet, 2, idLen, Charsets.UTF_8)
        val entry = incomingFiles[id] ?: return
        val dataOffset = 2 + idLen
        val dataLen = packet.size - dataOffset
        if (dataLen <= 0) return
        try {
            entry.stream.write(packet, dataOffset, dataLen)
            entry.received += dataLen
        } catch (e: Exception) {
            abortIncomingFile(id)
            updateStatus("Receive failed: ${e.message}")
        }
    }

    private fun finishIncomingFile(id: String, name: String) {
        val entry = incomingFiles.remove(id) ?: return
        try {
            entry.stream.flush()
            entry.stream.close()
            sendJson(JSONObject().apply {
                put("type", "file_ack")
                put("id", id)
                put("name", entry.name)
            })
            updateStatus("Saved on phone: ${entry.name}")
        } catch (e: Exception) {
            try { entry.stream.close() } catch (_: Exception) {}
            updateStatus("Save error for $name: ${e.message}")
        }
    }

    private fun abortIncomingFile(id: String) {
        val entry = incomingFiles.remove(id) ?: return
        try { entry.stream.close() } catch (_: Exception) {}
        try { entry.uri?.let { contentResolver.delete(it, null, null) } } catch (_: Exception) {}
        try { entry.file?.delete() } catch (_: Exception) {}
    }

    private fun closeAllIncomingFiles() {
        val keys = incomingFiles.keys.toList()
        for (k in keys) abortIncomingFile(k)
    }

    private fun getRealScreenSizeAndDpi(): Triple<Int, Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Triple(b.width(), b.height(), dm.densityDpi)
        } else {
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        stopScreenCapture(notifyStop = false)
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection returned null")
        mediaProjection = projection

        captureThread = HandlerThread("MirrorCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopScreenCapture() }
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, captureHandler)

        val (screenW, screenH, densityDpi) = getRealScreenSizeAndDpi()
        val targetW = 540
        val targetH = ((screenH.toFloat() / screenW.toFloat()) * targetW)
            .toInt()
            .coerceAtLeast(640)

        imageReader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val now = System.currentTimeMillis()
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (now - lastFrameMs < 55) return@setOnImageAvailableListener
                val ws = activeSocket ?: return@setOnImageAvailableListener
                lastFrameMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = (rowStride - pixelStride * targetW).coerceAtLeast(0)

                val bitmapW = targetW + rowPadding / pixelStride
                val bitmap = Bitmap.createBitmap(bitmapW, targetH, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = if (bitmapW != targetW) {
                    Bitmap.createBitmap(bitmap, 0, 0, targetW, targetH)
                } else {
                    bitmap
                }

                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 58, out)
                ws.send(out.toByteArray().toByteString())
                if (cropped !== bitmap) cropped.recycle()
                bitmap.recycle()
            } catch (e: Exception) {
                updateStatus("Frame error: ${e.message}")
            } finally {
                image.close()
            }
        }, captureHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "MirrorLink",
            targetW,
            targetH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            captureHandler
        )
        wasCasting = true
        setAccessibilityEnabled(this, true)
        acquireWakeLock()
        if (phoneAudioEnabled) startAudioCapture(projection)
        sendJson(JSONObject().apply {
            put("type", "cast_state")
            put("casting", true)
        })
        updateStatus("Mirroring live to Mac")
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MirrorLink::CastWakeLock").apply {
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29 || audioStreaming) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            updateStatus("Allow microphone permission for YouTube audio")
            return
        }
        try {
            val sampleRate = 24000
            val channelMask = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(2400)
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return
            }
            audioRecord = record
            audioStreaming = true
            record.startRecording()
            if (!macAudioOnPhone) {
                mutePhoneSpeakerForMirror()
            }
            audioThread = Thread {
                val pcm = ByteArray(2400)
                val packet = ByteArray(pcm.size + 1)
                packet[0] = 0x02
                while (audioStreaming) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        val ws = activeSocket ?: continue
                        System.arraycopy(pcm, 0, packet, 1, read)
                        ws.send(packet.copyOf(read + 1).toByteString())
                    }
                }
            }.apply { start() }
        } catch (_: Exception) {
            stopAudioCapture()
        }
    }

    private fun mutePhoneSpeakerForMirror() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            if (!mutedByMirrorLink) {
                savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                mutedByMirrorLink = true
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        } catch (_: Exception) {}
    }

    private fun restorePhoneSpeakerAfterMirror() {
        if (!mutedByMirrorLink) return
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            if (savedMusicVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
            }
        } catch (_: Exception) {}
        mutedByMirrorLink = false
        savedMusicVolume = -1
    }

    private fun playMacAudioPcm(pcm: ByteArray) {
        if (!macAudioOnPhone || pcm.isEmpty()) return
        try {
            var track = macAudioTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                val sampleRate = 24000
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4800)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                macAudioTrack = track
            }
            track.write(pcm, 0, pcm.size)
        } catch (_: Exception) {
            stopMacAudioTrack()
        }
    }

    private fun stopMacAudioTrack() {
        try { macAudioTrack?.stop() } catch (_: Exception) {}
        try { macAudioTrack?.release() } catch (_: Exception) {}
        macAudioTrack = null
    }

    private fun stopAudioCapture() {
        audioStreaming = false
        restorePhoneSpeakerAfterMirror()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        audioThread = null
    }

    private fun restoreSystemBrightnessTo50() {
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

    private fun stopScreenCapture(notifyStop: Boolean = true) {
        val hadCast = wasCasting
        if (notifyStop) wasCasting = false
        stopAudioCapture()
        releaseWakeLock()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projectionCallback?.let { mediaProjection?.unregisterCallback(it) } } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { captureThread?.quitSafely() } catch (_: Exception) {}
        virtualDisplay = null
        imageReader = null
        projectionCallback = null
        mediaProjection = null
        captureThread = null
        captureHandler = null
        if (notifyStop && hadCast) {
            setAccessibilityEnabled(this, false)
            restoreSystemBrightnessTo50()
            mainHandler.post { onCastStopped?.invoke() }
        }
        sendJson(JSONObject().apply {
            put("type", "cast_state")
            put("casting", false)
        })
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel("mirrorlink", "MirrorLink", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, "mirrorlink")
            .setContentTitle("MirrorLink")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
    }

    override fun onDestroy() {
        stopped = true
        stopMacAudioTrack()
        stopScreenCapture()
        mainHandler.removeCallbacksAndMessages(null)
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        mainHandler.removeCallbacks(retryRunnable)
        closeAllIncomingFiles()
        activeSocket?.close(1000, "Stopped")
        activeSocket = null
        isSocketOpen = false
        isConnecting = false
        updateConnected(false)
        updateStatus("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
