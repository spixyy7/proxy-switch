package app.proxyswitch

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** The same switch as in the app, in the quick settings: one tap turns switching off when something is wrong. */
class SwitchTile : TileService() {
    override fun onStartListening() {
        show()
    }

    override fun onClick() {
        if (Watch.enabled(this)) Watch.stop(this) else Watch.start(this)
        show()
    }

    private fun show() {
        val tile = qsTile ?: return
        val on = Watch.enabled(this)
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Proxy Switch"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = if (on) Texts.title(Watch.state.value.kind) else tr("Isključeno", "已关闭", "Off")
        tile.updateTile()
    }
}
