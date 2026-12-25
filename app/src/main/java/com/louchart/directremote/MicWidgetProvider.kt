package com.louchart.directremote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * v3.48: mic-only widget — one big button, so a voice
 * command ("softer", "put on YouTube", "search for Dune")
 * is one tap away. The full remote widget
 * (RemoteWidgetProvider) is untouched.
 *
 * v3.49 launched a showWhenLocked activity, but Samsung
 * still demanded the passcode before showing it from the
 * Good Lock lock-screen widget. v3.50 opened no activity —
 * its PendingIntent.getForegroundService started
 * VoiceListenService directly — but Louis's Galaxy still
 * demanded unlock from the lock screen. The full remote
 * widget's buttons work locked, and they use
 * PendingIntent.getBroadcast back to their provider.
 * v3.51 mirrors that proven route: the tap broadcasts
 * ACTION_MIC_WIDGET here, and onReceive starts
 * VoiceListenService, the microphone-type foreground
 * service that listens behind a notification and runs the
 * command with the phone still locked.
 */
class MicWidgetProvider : AppWidgetProvider() {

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
        // APPWIDGET_UPDATE and friends still go through the
        // normal AppWidgetProvider handling.
        super.onReceive(context, intent)
        if (intent.action != ACTION_MIC_WIDGET) return
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, VoiceListenService::class.java)
            )
        } catch (e: Exception) {
            Toast.makeText(
                context,
                "Couldn't start voice listening",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_mic)
        val intent = Intent(context, MicWidgetProvider::class.java).apply {
            action = ACTION_MIC_WIDGET
            // Distinct data URI so this PendingIntent never
            // collides with the full widget's broadcasts or
            // its plain open-app PendingIntent (extras alone
            // don't distinguish PendingIntents).
            data = Uri.parse("directremote://mic")
        }
        val pending = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widgetMicButton, pending)
        return views
    }

    companion object {
        private const val REQUEST_CODE = 4801
        private const val ACTION_MIC_WIDGET =
            "com.louchart.directremote.ACTION_MIC_WIDGET"
    }
}
