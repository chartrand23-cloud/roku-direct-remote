package com.louchart.directremote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * v3.30: home-screen widget — the sunset remote on the home
 * screen, so the TV can be controlled without opening the app.
 * (Android only allows the system media card on the lock
 * screen itself; a widget is where a custom look is allowed,
 * and Samsung may also offer it on the lock screen.)
 *
 * Every button broadcasts its ECP key name back here; the key
 * is posted to the TV address saved in the "tv_ip" preference
 * (the TV the app last connected to).
 */
class RemoteWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_WIDGET_KEY) return
        val key = intent.getStringExtra(EXTRA_KEY) ?: return
        val ip = context.getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
            .getString("tv_ip", null)?.trim()
        if (ip.isNullOrEmpty()) return
        val pending = goAsync()
        thread {
            try {
                // v3.31: power toggles — ask the TV its power
                // mode, then send PowerOff or PowerOn to match.
                val actualKey = if (key != "PowerToggle") key else {
                    val powerMode = try {
                        val conn = URL("http://$ip:8060/query/device-info")
                            .openConnection() as HttpURLConnection
                        conn.connectTimeout = 3000
                        conn.readTimeout = 3000
                        conn.requestMethod = "GET"
                        if (conn.responseCode != 200) null
                        else Regex("<power-mode>([^<]+)</power-mode>")
                            .find(conn.inputStream.bufferedReader().readText())
                            ?.groupValues?.get(1)
                    } catch (e: Exception) { null }
                    if (powerMode == "PowerOn") "PowerOff" else "PowerOn"
                }
                val conn = URL("http://$ip:8060/keypress/$actualKey")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
                conn.responseCode
                conn.disconnect()
            } catch (e: Exception) {
                // TV unreachable — nothing useful to do from a widget.
            } finally {
                pending.finish()
            }
        }
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_remote)
        val buttons = mapOf(
            R.id.widgetPower to "PowerToggle",
            R.id.widgetHome to "Home",
            R.id.widgetBack to "Back",
            R.id.widgetUp to "Up",
            R.id.widgetLeft to "Left",
            R.id.widgetOk to "Select",
            R.id.widgetRight to "Right",
            R.id.widgetDown to "Down",
            R.id.widgetVolDown to "VolumeDown",
            R.id.widgetMute to "VolumeMute",
            R.id.widgetVolUp to "VolumeUp",
            R.id.widgetRev to "Rev",
            R.id.widgetPlay to "Play",
            R.id.widgetFwd to "Fwd"
        )
        for ((viewId, key) in buttons) {
            val intent = Intent(context, RemoteWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_KEY
                putExtra(EXTRA_KEY, key)
            }
            val pending = PendingIntent.getBroadcast(
                context, viewId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(viewId, pending)
        }
        // Tapping the title opens the full app.
        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widgetTitle, openIntent)
        return views
    }

    companion object {
        private const val ACTION_WIDGET_KEY =
            "com.louchart.directremote.WIDGET_KEY"
        private const val EXTRA_KEY = "key"
    }
}
