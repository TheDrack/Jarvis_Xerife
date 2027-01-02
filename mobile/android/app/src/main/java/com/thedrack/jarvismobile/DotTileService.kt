package com.thedrack.jarvismobile

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Tile de um toque do DOT: pausar/retomar a escuta da wake word sem abrir
 * o app. Sem permissão de microfone o tile declara indisponível em vez de
 * fingir escuta.
 */
class DotTileService : TileService() {
    override fun onStartListening() = refresh()

    override fun onClick() {
        if (DotService.isListening(this)) {
            DotService.stop(this)
        } else if (hasMic()) {
            DotService.start(this)
        }
        // O estado real é relido no próximo refresh; não presumir sucesso.
        refresh()
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val tile = qsTile ?: return
        val on = DotService.isListening(this)
        tile.state = when {
            on -> Tile.STATE_ACTIVE
            hasMic() -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        tile.label = "Jarvis DOT"
        tile.contentDescription = when {
            on -> "DOT ouvindo Hey Jarvis; toque para pausar"
            hasMic() -> "DOT pausado; toque para ouvir Hey Jarvis"
            else -> "DOT sem permissão de microfone"
        }
        tile.icon = Icon.createWithResource(this, R.mipmap.ic_launcher)
        tile.updateTile()
    }
}
