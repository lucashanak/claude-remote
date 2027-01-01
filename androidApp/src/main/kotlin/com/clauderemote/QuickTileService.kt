package com.clauderemote

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.clauderemote.session.QuickTarget

/**
 * A quick-settings tile that collapses the shade and opens the app on [target].
 *
 * Android 14+ (API 34) accepts only the PendingIntent form of startActivityAndCollapse for an app targeting 34+
 * (targetSdk is 35); older releases have only the Intent form. On a locked secure device the launch waits for the
 * unlock (unlockAndRun), otherwise a tap on the lock screen would do nothing.
 */
abstract class QuickTileService(private val target: QuickTarget, private val requestCode: Int) : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        // Shown as ACTIVE: the default INACTIVE greys the tile out on some OEM themes, as if it did not work.
        qsTile?.apply { state = Tile.STATE_ACTIVE; updateTile() }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { open() } else open()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val intent = MainActivity.quickAccessIntent(this, target)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this, requestCode, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}

/** "Jarvis": his tab, or the attach to the running session; when he does not run, the notice and the Velín (all decided in App). */
class JarvisTileService : QuickTileService(QuickTarget.JARVIS, 0x4A41) // "JA"

/**
 * "Diktovat": the app opens listening for the voice assistant. The microphone is opened by the app once it is on the screen, not
 * by this service: Android gives it to nothing in the background, and the app asks for the permission when it is missing.
 */
class DictateTileService : QuickTileService(QuickTarget.DICTATE, 0x4449) // "DI"
