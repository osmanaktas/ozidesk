package com.ozidesk.agent

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class OziDeskService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.ozidesk.agent.ACTION_CONNECT"
        const val ACTION_START_PROJECTION = "com.ozidesk.agent.ACTION_START_PROJECTION"
        const val ACTION_STOP = "com.ozidesk.agent.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SERVER_URL = "server_url"

        private const val CHANNEL_ID = "ozidesk_service_channel"
        private const val NOTIF_ID = 4801

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var isConnectedToServer: Boolean = false
            private set

        @Volatile
        var hasScreenPermission: Boolean = false
            private set

        @Volatile
        var isStreaming: Boolean = false
            private set

        @Volatile
        var statusListener: (() -> Unit)? = null

        @Volatile
        private var activeInstance: OziDeskService? = null

        fun notifyAccessibilityChanged() {
            activeInstance?.sendStatusUpdate()
            statusListener?.invoke()
        }
    }

    private val tag = "OziDeskService"
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var config: ConfigStore

    private val okHttp = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var mediaProjection: MediaProjection? = null
    private var encoder: ScreenEncoder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null

    private var currentMaxSize = 960
    private var currentBitrate = 2_500_000
    private var currentFps = 30
    private var lastDisplayWidth = 0
    private var lastDisplayHeight = 0

    private val isDestroyed = AtomicBoolean(false)
    private var reconnectDelayMs = 2000L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.w(tag, "MediaProjection stopped by system")
            stopEncoder()
            mediaProjection = null
            hasScreenPermission = false
            sendStatusUpdate()
            notifyUi()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val (w, h, _) = getDisplayMetrics()
            if ((w != lastDisplayWidth || h != lastDisplayHeight) && encoder != null) {
                Log.i(tag, "Display rotated/changed to ${w}x${h}, restarting encoder")
                mainHandler.postDelayed({
                    if (encoder != null && mediaProjection != null) {
                        startEncoder(currentMaxSize, currentBitrate, currentFps)
                    }
                }, 250)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        isServiceRunning = true
        config = ConfigStore(this)
        createNotificationChannel()

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, mainHandler)

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "oziDesk:KeepAlive").apply {
                setReferenceCounted(false)
                acquire()
            }
            @Suppress("DEPRECATION")
            screenWakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "oziDesk:KeepScreenOn"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(tag, "Failed to acquire wake lock: ${e.message}")
        }

        RemoteControlService.instance?.setKeepScreenOn(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_CONNECT

        if (action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        intent?.getStringExtra(EXTRA_SERVER_URL)?.let { url ->
            if (url.isNotBlank()) config.serverUrl = url
        }

        if (action == ACTION_START_PROJECTION) {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                ?: Activity.RESULT_CANCELED
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            startAsForeground(withMediaProjection = true)

            if (resultCode == Activity.RESULT_OK && resultData != null) {
                try {
                    stopEncoder()
                    mediaProjection?.unregisterCallback(projectionCallback)
                    mediaProjection?.stop()

                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    mediaProjection = mpm.getMediaProjection(resultCode, resultData)?.apply {
                        registerCallback(projectionCallback, mainHandler)
                    }
                    hasScreenPermission = mediaProjection != null
                    Log.i(tag, "MediaProjection acquired successfully")
                } catch (e: Exception) {
                    Log.e(tag, "Failed to acquire MediaProjection", e)
                    hasScreenPermission = false
                }
            }
        } else {
            startAsForeground(withMediaProjection = hasScreenPermission)
        }

        connectWebSocket(forceReconnect = (action == ACTION_CONNECT && webSocket != null))
        sendStatusUpdate()
        notifyUi()
        return START_STICKY
    }

    private fun startAsForeground(withMediaProjection: Boolean) {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIF_ID, notif, fgsType)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun connectWebSocket(forceReconnect: Boolean = false) {
        if (isDestroyed.get()) return
        if (!forceReconnect && webSocket != null) return

        mainHandler.removeCallbacks(reconnectRunnable)
        try { webSocket?.close(1000, "reconnect") } catch (_: Exception) {}
        webSocket = null

        val url = config.getAgentWebSocketUrl()
        Log.i(tag, "Connecting to $url ...")
        val request = Request.Builder().url(url).build()

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (webSocket !== ws) return
                isConnectedToServer = true
                reconnectDelayMs = 2000L
                Log.i(tag, "WebSocket connected to $url")
                sendRegister(ws)
                updateNotification()
                notifyUi()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleServerMessage(text)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                onSocketLost("Closed: $reason")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                onSocketLost("Failure: ${t.message}")
            }
        })
    }

    private fun onSocketLost(reason: String) {
        Log.w(tag, "WebSocket disconnected ($reason)")
        isConnectedToServer = false
        webSocket = null
        RemoteControlService.instance?.cancelActiveTouch()
        stopEncoder()
        updateNotification()
        notifyUi()
        scheduleReconnect()
    }

    private val reconnectRunnable = Runnable {
        if (!isDestroyed.get() && webSocket == null) {
            connectWebSocket()
        }
    }

    private fun scheduleReconnect() {
        if (isDestroyed.get()) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, reconnectDelayMs)
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(10_000L)
    }

    private fun sendRegister(ws: WebSocket) {
        val (w, h, _) = getDisplayMetrics()
        val msg = JSONObject().apply {
            put("type", "register")
            put("deviceId", config.deviceId)
            put("name", config.deviceName)
            put("model", Build.MODEL)
            put("manufacturer", Build.MANUFACTURER)
            put("androidVersion", Build.VERSION.RELEASE)
            put("width", w)
            put("height", h)
            put("battery", getBatteryLevel())
            put("accessibilityReady", RemoteControlService.isRunning)
            put("screenReady", hasScreenPermission)
            put("streaming", encoder != null)
            put("pin", config.pin)
        }
        ws.send(msg.toString())
    }

    fun sendStatusUpdate() {
        val ws = webSocket ?: return
        val (w, h, _) = getDisplayMetrics()
        val msg = JSONObject().apply {
            put("type", "status")
            put("width", w)
            put("height", h)
            put("battery", getBatteryLevel())
            put("accessibilityReady", RemoteControlService.isRunning)
            put("screenReady", hasScreenPermission)
            put("streaming", encoder != null)
        }
        ws.send(msg.toString())
    }

    private fun handleServerMessage(text: String) {
        val msg = try { JSONObject(text) } catch (_: Exception) { return }
        when (msg.optString("type")) {
            "start_stream" -> {
                val maxSize = msg.optInt("maxSize", 960)
                val bitrate = msg.optInt("bitrate", 2_500_000)
                val fps = msg.optInt("fps", 30)
                mainHandler.post { startEncoder(maxSize, bitrate, fps) }
            }
            "stop_stream" -> {
                mainHandler.post { stopEncoder() }
            }
            "stream_config" -> {
                val maxSize = msg.optInt("maxSize", currentMaxSize)
                val bitrate = msg.optInt("bitrate", currentBitrate)
                val fps = msg.optInt("fps", currentFps)
                mainHandler.post { startEncoder(maxSize, bitrate, fps) }
            }
            "request_keyframe" -> {
                encoder?.requestKeyframe()
            }
            "input" -> {
                val action = msg.optString("action", "")
                if (action == "text" || action == "key" || action == "ctrl_key") {
                    val ime = OziDeskImeService.instance
                    if (ime != null && ime.isInputReady) {
                        ime.handleKeyboardInput(msg) { handled ->
                            if (!handled) {
                                RemoteControlService.instance?.handleInput(msg)
                            }
                        }
                    } else {
                        RemoteControlService.instance?.handleInput(msg)
                    }
                } else {
                    RemoteControlService.instance?.handleInput(msg)
                }
            }
            "ping" -> {
                val pong = JSONObject().apply {
                    put("type", "pong")
                    put("ts", msg.optLong("ts", 0L))
                }
                webSocket?.send(pong.toString())
            }
        }
    }

    private fun startEncoder(maxSize: Int, bitrate: Int, fps: Int) {
        currentMaxSize = maxSize
        currentBitrate = bitrate
        currentFps = fps

        val mp = mediaProjection
        if (mp == null) {
            webSocket?.send(JSONObject().apply {
                put("type", "error")
                put("message", "Screen capture permission not granted yet. Tap Start in the oziDesk app.")
            }.toString())
            return
        }

        stopEncoder()
        RemoteControlService.instance?.wakeScreen()
        RemoteControlService.instance?.setKeepScreenOn(true)

        val (w, h, dpi) = getDisplayMetrics()
        lastDisplayWidth = w
        lastDisplayHeight = h

        val enc = ScreenEncoder(
            mediaProjection = mp,
            displayWidth = w,
            displayHeight = h,
            densityDpi = dpi,
            maxSize = maxSize,
            bitrate = bitrate,
            fps = fps,
            onVideoInfo = { encW, encH, encFps ->
                val info = JSONObject().apply {
                    put("type", "video_info")
                    put("width", encW)
                    put("height", encH)
                    put("fps", encFps)
                }
                webSocket?.send(info.toString())
                sendStatusUpdate()
            },
            onFrame = { bytes ->
                val ws = webSocket ?: return@ScreenEncoder
                // Drop delta frames if upload queue is congested (>2MB) to preserve low latency
                if (bytes[0] == 0x03.toByte() && ws.queueSize() > 2_000_000L) {
                    return@ScreenEncoder
                }
                ws.send(bytes.toByteString(0, bytes.size))
            },
            onError = { errMsg ->
                webSocket?.send(JSONObject().apply {
                    put("type", "error")
                    put("message", errMsg)
                }.toString())
            }
        )
        encoder = enc
        isStreaming = true
        enc.start()
        updateNotification()
    }

    private fun stopEncoder() {
        encoder?.stop()
        encoder = null
        isStreaming = false
        RemoteControlService.instance?.cancelActiveTouch()
        OziDeskImeService.instance?.restorePreviousKeyboardIfIdle()
        sendStatusUpdate()
        updateNotification()
    }

    private fun getDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    private fun getBatteryLevel(): Int {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) {
            -1
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "oziDesk Remote Access",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background service for automatic remote access"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val statusText = when {
            encoder != null -> "Live Screen Streaming • ID: ${config.deviceId}"
            isConnectedToServer && hasScreenPermission -> "Online & Ready for Remote Control • ID: ${config.deviceId}"
            isConnectedToServer -> "Connected (Awaiting screen permission) • ID: ${config.deviceId}"
            else -> "Connecting to server... • ID: ${config.deviceId}"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("oziDesk Active")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun notifyUi() {
        mainHandler.post { statusListener?.invoke() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroyed.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {}

        stopEncoder()
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        hasScreenPermission = false

        try { webSocket?.close(1000, "service_stopped") } catch (_: Exception) {}
        webSocket = null

        RemoteControlService.instance?.cancelActiveTouch()
        RemoteControlService.instance?.setKeepScreenOn(false)

        try { if (screenWakeLock?.isHeld == true) screenWakeLock?.release() } catch (_: Exception) {}
        screenWakeLock = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        isConnectedToServer = false
        isServiceRunning = false
        activeInstance = null
        notifyUi()
        super.onDestroy()
    }
}
