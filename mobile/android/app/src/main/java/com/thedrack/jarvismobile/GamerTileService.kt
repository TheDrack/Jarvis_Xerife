package com.thedrack.jarvismobile

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Tile de um toque do Modo Gamer nas Configurações Rápidas. */
class GamerTileService : TileService() {
    override fun onStartListening() = refresh()

    override fun onClick() {
        val controller = GamerModeController(this)
        if (controller.isOn()) controller.turnOff() else controller.turnOn()
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = GamerModeController.isOn(this)
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Jarvis Gamer"
        tile.contentDescription =
            if (on) "Modo Gamer ligado" else "Modo Gamer desligado"
        tile.icon = Icon.createWithResource(this, R.mipmap.ic_launcher)
        tile.updateTile()
    }
}
