// REFERENCIA PORTAVEL -- nao compilado neste pacote (sem build, sem rede).
// Tile de Configuracoes Rapidas do Modo Gamer: um toque liga, um toque
// restaura. Subtitulo honesto: se faltou grant (ex.: DND), o tile diz.
package br.jarvis.dot.reference

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class GamerTileService : TileService() {
    private val controller by lazy { GamerModeController(applicationContext) }

    /** Grants unicos concedidos por ele nas telas do sistema. */
    private fun grants(): Set<String> {
        // TODO(port): ler estado real (dnd_policy via
        // NotificationManager.isNotificationPolicyAccessGranted,
        // usage_access via AppOps, bateria/autostart HyperOS).
        return emptySet()
    }

    override fun onStartListening() { refresh() }

    override fun onClick() {
        // Sem unlock forcado: ligar/restaurar nao e acao sensivel e ele
        // esta no meio do jogo; nada aqui pede credencial.
        val result = if (controller.isOn) controller.turnOff()
                     else controller.turnOn(grants())
        refresh(result)
    }

    private fun refresh(result: GamerModeController.Result? = null) {
        val tile = qsTile ?: return
        tile.state = if (controller.isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Modo Gamer"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                result != null && !result.ok -> "falhou: toque p/ tentar de novo"
                controller.isOn && result?.skipped?.isNotEmpty() == true ->
                    "ligado (sem ${result.skipped.first().first}: falta permissão)"
                controller.isOn -> "ligado: Jarvis quieto, ligações passam"
                else -> "desligado"
            }
        }
        tile.updateTile()
    }
}
