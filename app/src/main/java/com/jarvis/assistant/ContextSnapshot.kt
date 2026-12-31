package com.jarvis.assistant

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ContextSnapshot {
    @Volatile var remoteSummaryProvider: (Context) -> String = { "" }

    fun build(ctx: Context): String {
        val time = SimpleDateFormat("EEE dd.MM HH:mm", Locale("tr", "TR")).format(Date())
        val bm = try { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        val pct = if (bm != null) {
            val l = bm.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = bm.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            if (l >= 0) (l * 100) / s else -1
        } else -1
        val st = bm?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL

        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val vol = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val wifi = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } catch (_: Exception) { false }

        val bt = try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
        } catch (_: Exception) { false }

        val fgApp = try {
            JarvisAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString().orEmpty()
                .substringAfterLast('.').take(16)
        } catch (_: Exception) { "" }

        val rem = try { remoteSummaryProvider(ctx).trim().take(48) } catch (_: Exception) { "" }
        return buildString {
            append("[Durum: $time | Pil:%$pct(${if (chg) "sarj" else "pil"}) | Ses:%$vol | WiFi:${if (wifi) "ok" else "yok"} | BT:${if (bt) "ok" else "yok"}")
            if (fgApp.isNotBlank()) append(" | App:$fgApp")
            if (rem.isNotBlank()) append(" | Uzak:$rem")
            append("]")
        }
    }
}
