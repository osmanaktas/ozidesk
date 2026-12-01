package com.ozidesk.agent

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Lightweight remote InputMethodService (IME) so PC keyboard input works universally
 * across Termux, terminals, games, WebViews, Flutter apps, and standard Android fields.
 * Automatically restores the device's normal keyboard when no PC session is active.
 */
class OziDeskImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: OziDeskImeService? = null
            private set
    }

    private val tag = "OziDeskIME"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var inputSessionActive: Boolean = false

    val isInputReady: Boolean
        get() = inputSessionActive && currentInputConnection != null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(tag, "OziDeskImeService created")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inputSessionActive = true
        // If no PC viewer is actively streaming, switch back to the device's normal keyboard
        if (!OziDeskService.isStreaming) {
            restorePreviousKeyboardIfIdle()
        }
    }

    override fun onFinishInput() {
        inputSessionActive = false
        super.onFinishInput()
    }

    fun restorePreviousKeyboardIfIdle() {
        mainHandler.post {
            if (OziDeskService.isStreaming) return@post
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    switchToPreviousInputMethod()
                } else {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    @Suppress("DEPRECATION")
                    imm.switchToLastInputMethod(window?.window?.attributes?.token)
                }
            } catch (e: Exception) {
                Log.w(tag, "Could not switch to previous IME: ${e.message}")
            }
        }
    }

    override fun onCreateInputView(): View {
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (6 * density).toInt()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#121722"))
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER_VERTICAL
        }

        val label = TextView(this).apply {
            text = "oziDesk PC Keyboard Active"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val switchBtn = TextView(this).apply {
            text = "Switch Keyboard"
            setTextColor(Color.parseColor("#3B82F6"))
            textSize = 12f
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
            setOnClickListener {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && switchToPreviousInputMethod()) {
                        return@setOnClickListener
                    }
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                } catch (_: Exception) {}
            }
        }

        row.addView(label)
        row.addView(switchBtn)
        return row
    }

    /**
     * Handles keyboard input directly via currentInputConnection.
     * Invokes onResult(false) if the input connection is inactive or rejects the input,
     * allowing the caller to fall back to AccessibilityService (e.g. for Search bars).
     */
    fun handleKeyboardInput(msg: JSONObject, onResult: (Boolean) -> Unit) {
        mainHandler.post {
            val conn = currentInputConnection
            if (!inputSessionActive || conn == null) {
                onResult(false)
                return@post
            }

            val handled = when (msg.optString("action")) {
                "text" -> {
                    val text = msg.optString("text", "")
                    if (text.isNotEmpty()) {
                        conn.commitText(text, 1)
                    } else {
                        true
                    }
                }
                "key" -> {
                    val key = msg.optString("key", "")
                    val keyCode = mapSpecialKey(key)
                    if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                        sendKey(conn, keyCode, 0)
                    } else if (key == "SelectAll") {
                        sendKey(conn, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
                    } else if (key == "Copy") {
                        sendKey(conn, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
                    } else if (key == "Paste") {
                        sendKey(conn, KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
                    } else {
                        false
                    }
                }
                "ctrl_key" -> {
                    val ch = msg.optString("key", "").lowercase()
                    val code = mapAlphaKey(ch)
                    if (code != KeyEvent.KEYCODE_UNKNOWN) {
                        sendKey(conn, code, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
                    } else {
                        false
                    }
                }
                else -> false
            }
            onResult(handled)
        }
    }

    private fun sendKey(conn: android.view.inputmethod.InputConnection, keyCode: Int, metaState: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        val up = conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
        return down || up
    }

    private fun mapSpecialKey(key: String): Int = when (key) {
        "Enter" -> KeyEvent.KEYCODE_ENTER
        "Backspace" -> KeyEvent.KEYCODE_DEL
        "Delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "Tab" -> KeyEvent.KEYCODE_TAB
        "Escape" -> KeyEvent.KEYCODE_ESCAPE
        "ArrowUp" -> KeyEvent.KEYCODE_DPAD_UP
        "ArrowDown" -> KeyEvent.KEYCODE_DPAD_DOWN
        "ArrowLeft" -> KeyEvent.KEYCODE_DPAD_LEFT
        "ArrowRight" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "Home" -> KeyEvent.KEYCODE_MOVE_HOME
        "End" -> KeyEvent.KEYCODE_MOVE_END
        "PageUp" -> KeyEvent.KEYCODE_PAGE_UP
        "PageDown" -> KeyEvent.KEYCODE_PAGE_DOWN
        else -> KeyEvent.KEYCODE_UNKNOWN
    }

    private fun mapAlphaKey(ch: String): Int {
        if (ch.length != 1) return KeyEvent.KEYCODE_UNKNOWN
        val c = ch[0]
        if (c in 'a'..'z') {
            return KeyEvent.KEYCODE_A + (c - 'a')
        }
        return KeyEvent.KEYCODE_UNKNOWN
    }
}
