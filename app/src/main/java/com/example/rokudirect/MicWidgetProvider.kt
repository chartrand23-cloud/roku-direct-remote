package com.example.rokudirect

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews

/**
 * v3.48: mic-only widget — one big button, so a voice
 * command ("softer", "put on YouTube", "search for Dune")
 * is one tap away. The full remote widget
 * (RemoteWidgetProvider) is untouched.
 *
 * v3.49 launched a showWhenLocked activity, but Samsung
 * still demanded the passcode before showing it from the
 * Good Lock lock-screen widget. v3.50: the tap opens no
 * activity at all — the PendingIntent starts
 * VoiceListenService, a microphone-type foreground
 * service, which listens behind a notification and runs
 * the command with the phone still locked. A widget tap
 * is a user interaction, so starting the service this way
 * is allowed from the background / lock screen.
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

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_mic)
        val intent = Intent(context, VoiceListenService::class.java).apply {
            // Distinct data URI so this PendingIntent never
            // collides with the full widget's plain open-app
            // PendingIntent (extras alone don't distinguish
            // PendingIntents).
            data = Uri.parse("directremote://mic")
        }
        val pending = PendingIntent.getForegroundService(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widgetMicButton, pending)
        return views
    }

    companion object {
        private const val REQUEST_CODE = 4801
    }
}
