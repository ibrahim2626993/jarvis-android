package com.jarvis.assistant

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.BatteryManager
import android.widget.RemoteViews
import android.widget.Toast

class JarvisWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE_SENTINEL = "com.jarvis.assistant.WIDGET_TOGGLE_SENTINEL"
        const val ACTION_REFRESH = "com.jarvis.assistant.WIDGET_REFRESH"
        const val EXTRA_OPEN_SCAN = "extra_open_scan"

        fun refreshAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, JarvisWidgetProvider::class.java))
            ids.forEach { updateOne(ctx, mgr, it) }
        }

        private fun updateOne(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val views = RemoteViews(ctx.packageName, R.layout.widget_jarvis)
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
            val icon = if (bm.isCharging) "⚡" else "🔋"
            val active = JarvisService.isRunning && !JarvisService.isPaused

            val status = when {
                active -> "● NÖBET AKTİF"
                JarvisService.isRunning -> "● DURAKLATILDI"
                else -> "● HAZIR"
            }
            views.setTextViewText(R.id.w_status, status)
            views.setTextColor(R.id.w_status, Color.parseColor(if (active) "#00E676" else "#80DEEA"))
            views.setTextViewText(R.id.w_battery, "$icon $pct%")
            views.setTextViewText(R.id.w_btn_sentinel, if (active) "⏹ DURDUR" else "🛡 NÖBET")

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openApp = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val openMic = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
            }
            val openCam = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_OPEN_SCAN, true)
            }
            val toggle = Intent(ctx, JarvisWidgetProvider::class.java).setAction(ACTION_TOGGLE_SENTINEL)

            views.setOnClickPendingIntent(R.id.w_header, PendingIntent.getActivity(ctx, 901, openApp, flags))
            views.setOnClickPendingIntent(R.id.w_btn_mic, PendingIntent.getActivity(ctx, 902, openMic, flags))
            views.setOnClickPendingIntent(R.id.w_btn_cam, PendingIntent.getActivity(ctx, 903, openCam, flags))
            views.setOnClickPendingIntent(R.id.w_btn_sentinel, PendingIntent.getBroadcast(ctx, 904, toggle, flags))
            mgr.updateAppWidget(id, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { updateOne(context, appWidgetManager, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> refreshAll(context)
            ACTION_TOGGLE_SENTINEL -> {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(context, "Mikrofon izni için J.A.R.V.I.S.'i açın.", Toast.LENGTH_SHORT).show()
                    context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                }
                try {
                    if (JarvisService.isRunning) {
                        context.stopService(Intent(context, JarvisService::class.java))
                    } else {
                        context.startForegroundService(Intent(context, JarvisService::class.java).setAction(JarvisService.ACTION_START))
                    }
                } catch (_: Exception) {
                    context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                refreshAll(context)
            }
        }
    }
}
