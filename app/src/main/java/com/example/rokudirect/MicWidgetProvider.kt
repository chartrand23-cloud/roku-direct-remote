package com.example.rokudirect

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews

/**
 * v3.48: mic-only home-screen widget — one big button that
 * opens the app and starts voice listening right away, so a
 * voice command ("softer", "put on YouTube", "search for
 * Dune") is one tap from the home screen. The full remote
 * widget (RemoteWidgetProvider) is untouched.
 *
 * Speech recognition needs a foreground activity, so the tap
 * launches MainActivity with ACTION_START_VOICE; MainActivity
 * handles it in handleRemoteIntent by calling startVoice().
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
        val intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_START_VOICE
            // Distinct data URI so this PendingIntent never
            // collides with the full widget's plain open-app
            // PendingIntent (extras alone don't distinguish
            // PendingIntents).
            data = Uri.parse("directremote://mic")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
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
