package com.louchart.directremote

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

// v3.33: Quick Settings tile — a "Direct Remote" button in the
// pull-down shade. Tapping it opens the app. Declared in the
// manifest with BIND_QUICK_SETTINGS_TILE; the user adds it from
// the Quick Settings edit screen. minSdk is 26, so TileService
// (API 24+) is always available.
class RemoteTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        // Not a toggle: it just opens the app, so it never
        // shows as "on".
        qsTile?.let { tile ->
            tile.state = Tile.STATE_INACTIVE
            // Tile.setLabel is API 29+; older phones use the
            // manifest label.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.label = "Direct Remote"
            }
            tile.icon = Icon.createWithResource(this, R.drawable.ic_play_pause)
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+: the Intent version of
            // startActivityAndCollapse is deprecated and
            // throws; a PendingIntent is required.
            val pending = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
