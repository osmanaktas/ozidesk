package com.ozidesk.agent

import android.content.Context
import android.os.Build
import kotlin.random.Random

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("ozidesk_prefs", Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            var id = prefs.getString("device_id", null)
            if (id.isNullOrBlank()) {
                val p1 = Random.nextInt(100, 999)
                val p2 = Random.nextInt(100, 999)
                val p3 = Random.nextInt(100, 999)
                id = "$p1-$p2-$p3"
                prefs.edit().putString("device_id", id).apply()
            }
            return id
        }
        set(value) {
            prefs.edit().putString("device_id", value.trim()).apply()
        }

    var serverUrl: String
        get() = prefs.getString("server_url", "ws://127.0.0.1:8787") ?: "ws://127.0.0.1:8787"
        set(value) {
            val cleaned = value.trim().trimEnd('/')
            prefs.edit().putString("server_url", cleaned).apply()
        }

    var deviceName: String
        get() = prefs.getString("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
            ?: "${Build.MANUFACTURER} ${Build.MODEL}"
        set(value) {
            prefs.edit().putString("device_name", value.trim()).apply()
        }

    var pin: String
        get() = prefs.getString("pin", "") ?: ""
        set(value) {
            prefs.edit().putString("pin", value.trim()).apply()
        }

    fun getAgentWebSocketUrl(): String {
        val raw = serverUrl.trim().trimEnd('/')
        val wsBase = when {
            raw.startsWith("wss://", ignoreCase = true) -> raw
            raw.startsWith("ws://", ignoreCase = true) -> raw
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.removePrefix("https://")
            raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.removePrefix("http://")
            else -> "wss://$raw"
        }
        return if (wsBase.endsWith("/ws/agent")) wsBase else "$wsBase/ws/agent"
    }
}
