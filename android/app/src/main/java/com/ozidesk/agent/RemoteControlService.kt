package com.ozidesk.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

class RemoteControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteControlService? = null
            private set

        val isRunning: Boolean
            get() = instance != null
    }

    private val tag = "OziDeskControl"
    private val mainHandler = Handler(Looper.getMainLooper())

    // Real-time continuous touch state (API 26+ StrokeDescription.continueStroke)
    private var isTouchActive = false
    private var strokeInFlight = false
    private var pendingUp = false
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastStrokeX = 0f
    private var lastStrokeY = 0f
    private var targetX = 0f
    private var targetY = 0f
    private var queuedDown: Pair<Float, Float>? = null
    private var queuedUp = false

    private var keepAwakeView: View? = null

    private val touchWatchdogRunnable = Runnable {
        if (isTouchActive) {
            Log.w(tag, "Touch watchdog triggered, releasing active touch")
            pendingUp = true
            queuedDown = null
            queuedUp = false
            if (!strokeInFlight) {
                pumpActiveTouch()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(tag, "RemoteControlService connected")
        if (OziDeskService.isServiceRunning) {
            setKeepScreenOn(true)
        }
        OziDeskService.notifyAccessibilityChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed for passive gesture injection
    }

    override fun onInterrupt() {
        cancelActiveTouch()
    }

    override fun onDestroy() {
        cancelActiveTouch()
        setKeepScreenOn(false)
        mainHandler.removeCallbacksAndMessages(null)
        instance = null
        OziDeskService.notifyAccessibilityChanged()
        super.onDestroy()
    }

    /**
     * Attaches or removes a 1x1 invisible TYPE_ACCESSIBILITY_OVERLAY window with FLAG_KEEP_SCREEN_ON.
     * This prevents the tablet from sleeping on all Android OEMs without needing SYSTEM_ALERT_WINDOW.
     */
    fun setKeepScreenOn(enabled: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { setKeepScreenOn(enabled) }
            return
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (enabled) {
            if (keepAwakeView != null) return
            try {
                val view = View(this).apply {
                    alpha = 0f
                    keepScreenOn = true
                }
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                wm.addView(view, params)
                keepAwakeView = view
                Log.i(tag, "Keep-screen-on overlay enabled")
            } catch (e: Exception) {
                Log.w(tag, "Failed to attach keep-screen-on overlay: ${e.message}")
            }
        } else {
            val view = keepAwakeView ?: return
            keepAwakeView = null
            try {
                wm.removeViewImmediate(view)
                Log.i(tag, "Keep-screen-on overlay removed")
            } catch (e: Exception) {
                Log.w(tag, "Failed to remove keep-screen-on overlay: ${e.message}")
            }
        }
    }

    fun cancelActiveTouch() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { cancelActiveTouch() }
            return
        }
        mainHandler.removeCallbacks(touchWatchdogRunnable)
        queuedDown = null
        queuedUp = false
        if (isTouchActive) {
            pendingUp = true
            if (!strokeInFlight) {
                pumpActiveTouch()
            }
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    fun handleInput(msg: JSONObject) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleInputOnMain(msg) }
        } else {
            handleInputOnMain(msg)
        }
    }

    private fun handleInputOnMain(msg: JSONObject) {
        val action = msg.optString("action", "")
        when (action) {
            "touch_down" -> {
                val (px, py) = normToPx(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5))
                onTouchDown(px, py)
            }
            "touch_move" -> {
                val (px, py) = normToPx(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5))
                onTouchMove(px, py)
            }
            "touch_up" -> {
                val (endX, endY) = normToPx(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5))
                onTouchUp(endX, endY)
            }
            "tap" -> {
                val (px, py) = normToPx(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5))
                val holdMs = msg.optLong("durationMs", 35L).coerceIn(20L, 1500L)
                dispatchTap(px, py, holdMs)
            }
            "scroll" -> {
                if (isTouchActive || strokeInFlight) return
                val x = msg.optDouble("x", 0.5)
                val y = msg.optDouble("y", 0.5)
                val dx = msg.optDouble("dx", 0.0)
                val dy = msg.optDouble("dy", 0.0)
                val (x1, y1) = normToPx(x, y)
                val (x2, y2) = normToPx((x + dx).coerceIn(0.02, 0.98), (y + dy).coerceIn(0.02, 0.98))
                dispatchPathGesture(listOf(x1 to y1, x2 to y2), 140L)
            }
            "text" -> {
                val text = msg.optString("text", "")
                if (text.isNotEmpty()) injectText(text)
            }
            "key" -> {
                handleKey(msg.optString("key", ""))
            }
            "system" -> {
                handleSystemCommand(msg.optString("cmd", ""))
            }
        }
    }

    private fun onTouchDown(px: Float, py: Float) {
        val x = px.coerceAtLeast(0f)
        val y = py.coerceAtLeast(0f)
        resetTouchWatchdog()

        if (strokeInFlight) {
            // Previous touch is still lifting off (e.g. fast double-tap) or active; queue this down
            queuedDown = x to y
            queuedUp = false
            if (isTouchActive && !pendingUp) {
                pendingUp = true
            }
            return
        }

        startFreshTouch(x, y)
    }

    private fun startFreshTouch(x: Float, y: Float) {
        isTouchActive = true
        pendingUp = false
        queuedDown = null
        queuedUp = false
        lastStrokeX = x
        lastStrokeY = y
        targetX = x
        targetY = y

        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 16L, true)
        dispatchContinuationStroke(stroke, isFinal = false)
    }

    private fun onTouchMove(px: Float, py: Float) {
        val x = px.coerceAtLeast(0f)
        val y = py.coerceAtLeast(0f)
        if (!isTouchActive) {
            if (queuedDown != null) {
                queuedDown = x to y
            }
            return
        }
        resetTouchWatchdog()
        targetX = x
        targetY = y
        if (!strokeInFlight) {
            pumpActiveTouch()
        }
    }

    private fun onTouchUp(px: Float, py: Float) {
        val x = px.coerceAtLeast(0f)
        val y = py.coerceAtLeast(0f)
        if (!isTouchActive) {
            if (queuedDown != null) {
                queuedUp = true
            }
            return
        }
        mainHandler.removeCallbacks(touchWatchdogRunnable)
        targetX = x
        targetY = y
        pendingUp = true
        if (!strokeInFlight) {
            pumpActiveTouch()
        }
    }

    private fun pumpActiveTouch() {
        val prev = activeStroke
        if (!isTouchActive || prev == null) {
            resetTouchState()
            consumeQueuedDown()
            return
        }

        val dx = targetX - lastStrokeX
        val dy = targetY - lastStrokeY
        val moved = (dx * dx + dy * dy) > 0.25f

        try {
            if (pendingUp) {
                val path = Path().apply {
                    moveTo(lastStrokeX, lastStrokeY)
                    if (moved) lineTo(targetX, targetY)
                }
                val dur = if (moved) 10L else 1L
                val finalStroke = prev.continueStroke(path, 0L, dur, false)
                lastStrokeX = targetX
                lastStrokeY = targetY
                dispatchContinuationStroke(finalStroke, isFinal = true)
            } else if (moved) {
                val path = Path().apply {
                    moveTo(lastStrokeX, lastStrokeY)
                    lineTo(targetX, targetY)
                }
                val nextStroke = prev.continueStroke(path, 0L, 16L, true)
                lastStrokeX = targetX
                lastStrokeY = targetY
                dispatchContinuationStroke(nextStroke, isFinal = false)
            } else {
                // Stationary hold: keeps finger pressed so Android native long-press (e.g. Termux text selection) triggers live
                val path = Path().apply { moveTo(lastStrokeX, lastStrokeY) }
                val holdStroke = prev.continueStroke(path, 0L, 40L, true)
                dispatchContinuationStroke(holdStroke, isFinal = false)
            }
        } catch (e: Exception) {
            Log.w(tag, "continueStroke failed: ${e.message}")
            resetTouchState()
            consumeQueuedDown()
        }
    }

    private fun dispatchContinuationStroke(
        stroke: GestureDescription.StrokeDescription,
        isFinal: Boolean
    ) {
        activeStroke = if (isFinal) null else stroke
        strokeInFlight = true
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                strokeInFlight = false
                if (isFinal) {
                    resetTouchState()
                    consumeQueuedDown()
                } else {
                    pumpActiveTouch()
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(tag, "Active touch gesture cancelled by system")
                resetTouchState()
                consumeQueuedDown()
            }
        }, mainHandler)

        if (!dispatched) {
            Log.w(tag, "dispatchGesture returned false")
            resetTouchState()
        }
    }

    private fun resetTouchState() {
        mainHandler.removeCallbacks(touchWatchdogRunnable)
        isTouchActive = false
        strokeInFlight = false
        pendingUp = false
        activeStroke = null
    }

    private fun consumeQueuedDown() {
        val next = queuedDown ?: return
        val shouldLiftImmediately = queuedUp
        queuedDown = null
        queuedUp = false
        resetTouchWatchdog()
        startFreshTouch(next.first, next.second)
        if (shouldLiftImmediately) {
            pendingUp = true
        }
    }

    private fun resetTouchWatchdog() {
        mainHandler.removeCallbacks(touchWatchdogRunnable)
        mainHandler.postDelayed(touchWatchdogRunnable, 20_000L)
    }

    private fun normToPx(nx: Double, ny: Double): Pair<Float, Float> {
        val (w, h) = getScreenSize()
        val x = (nx.coerceIn(0.0, 1.0) * (w - 1).coerceAtLeast(1)).toFloat()
        val y = (ny.coerceIn(0.0, 1.0) * (h - 1).coerceAtLeast(1)).toFloat()
        return x to y
    }

    private fun dispatchTap(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun dispatchPathGesture(points: List<Pair<Float, Float>>, durationMs: Long) {
        if (points.isEmpty()) return
        val path = Path()
        path.moveTo(points[0].first, points[0].second)
        for (i in 1 until points.size) {
            path.lineTo(points[i].first, points[i].second)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        // 1. System-wide input focus (works even when IME keyboard window is open)
        try {
            val globalFocus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (globalFocus != null) {
                globalFocus.refresh()
                if (globalFocus.isEditable || globalFocus.isFocusable) return globalFocus
            }
        } catch (_: Exception) {}

        // 2. Search all application windows (skips IME / system overlays)
        try {
            val appWindows = windows?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (appWindows != null) {
                for (win in appWindows) {
                    val root = win.root ?: continue
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        focused.refresh()
                        return focused
                    }
                }
                for (win in appWindows) {
                    val root = win.root ?: continue
                    val editableFocused = findEditableNode(root, requireFocused = true)
                    if (editableFocused != null) return editableFocused
                }
            }
        } catch (_: Exception) {}

        // 3. Fallback to rootInActiveWindow
        val activeRoot = rootInActiveWindow
        if (activeRoot != null) {
            val focused = activeRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) {
                focused.refresh()
                return focused
            }
            val editableFocused = findEditableNode(activeRoot, requireFocused = true)
            if (editableFocused != null) return editableFocused
            val anyEditable = findEditableNode(activeRoot, requireFocused = false)
            if (anyEditable != null) return anyEditable
        }

        // 4. Last resort: any visible editable node in application windows
        try {
            windows?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.forEach { win ->
                val root = win.root ?: return@forEach
                val anyEditable = findEditableNode(root, requireFocused = false)
                if (anyEditable != null) return anyEditable
            }
        } catch (_: Exception) {}

        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?, requireFocused: Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser && (!requireFocused || node.isFocused)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val res = findEditableNode(node.getChild(i), requireFocused)
            if (res != null) return res
        }
        return null
    }

    private fun injectText(textToInsert: String) {
        val node = findFocusedInputNode()
        if (node == null) {
            Log.w(tag, "injectText: no focused input node found, copying to clipboard")
            copyToClipboard(textToInsert)
            return
        }

        node.refresh()
        val isHint = node.isShowingHintText ||
            (node.text != null && node.hintText != null && node.text.toString() == node.hintText.toString())
        val currentText = if (!isHint && node.text != null) node.text.toString() else ""

        val selStart = node.textSelectionStart.takeIf { it >= 0 } ?: currentText.length
        val selEnd = node.textSelectionEnd.takeIf { it >= 0 } ?: currentText.length
        val start = minOf(selStart, selEnd).coerceIn(0, currentText.length)
        val end = maxOf(selStart, selEnd).coerceIn(0, currentText.length)

        val updated = StringBuilder(currentText)
            .replace(start, end, textToInsert)
            .toString()

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val newCursor = start + textToInsert.length
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        } else {
            // Fallback for WebViews / Chrome / custom editors
            copyToClipboard(textToInsert)
            val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            Log.d(tag, "injectText fallback paste=$pasted for class=${node.className}")
        }
    }

    private fun handleKey(key: String) {
        val node = findFocusedInputNode() ?: return
        when (key) {
            "Backspace" -> {
                val current = node.text?.toString() ?: ""
                if (current.isEmpty()) return
                val selStart = node.textSelectionStart.takeIf { it >= 0 } ?: current.length
                val selEnd = node.textSelectionEnd.takeIf { it >= 0 } ?: current.length
                val start = minOf(selStart, selEnd).coerceIn(0, current.length)
                val end = maxOf(selStart, selEnd).coerceIn(0, current.length)

                val (delStart, delEnd) = if (start != end) {
                    start to end
                } else if (start > 0) {
                    (start - 1) to start
                } else {
                    return
                }

                val updated = StringBuilder(current).delete(delStart, delEnd).toString()
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
                }
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, delStart)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, delStart)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }
            }
            "Enter" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val sent = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    if (!sent) injectText("\n")
                } else {
                    injectText("\n")
                }
            }
            "SelectAll" -> {
                val len = node.text?.length ?: 0
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            "Copy" -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
            "Paste" -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            "Escape" -> performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun handleSystemCommand(cmd: String) {
        when (cmd) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "power" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            }
            "vol_up" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            }
            "vol_down" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            }
            "wake" -> wakeScreen()
        }
    }

    @Suppress("DEPRECATION")
    fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "oziDesk:WakeScreen"
            )
            wl.acquire(3000L)
        } catch (e: Exception) {
            Log.w(tag, "wakeScreen failed: ${e.message}")
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("oziDesk", text))
    }
}
