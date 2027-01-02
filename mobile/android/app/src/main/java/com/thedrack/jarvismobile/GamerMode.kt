package com.thedrack.jarvismobile

import android.app.NotificationManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/**
 * Modo Gamer do DOT: para o operador jogar no celular sem travar nem lag.
 *
 * Sem root e sem acessibilidade, o que o Jarvis controla de verdade:
 * arruma a própria casa (flag `gamer_mode_on` pausa polling/sync próprios
 * que a consultam), WifiLock de baixa latência (rádio não dorme entre
 * pacotes), WakeLock parcial só durante o jogo e Não Perturbe exceto
 * ligações quando o acesso foi concedido. Um toque liga com snapshot;
 * outro restaura o estado anterior exato. Sem grant, a ação é pulada e
 * declarada em [Result.skipped], nunca presumida.
 *
 * Limite honesto: não mata app de terceiro, não fixa clock de CPU/GPU,
 * não força banda Wi-Fi e não faz QoS no roteador da operadora.
 */
class GamerModeController(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val wifi = ctx.getSystemService(WifiManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val notifications = ctx.getSystemService(NotificationManager::class.java)

    data class Result(
        val ok: Boolean,
        val on: Boolean,
        val applied: List<String>,
        val skipped: List<Pair<String, String>>
    )

    fun isOn(): Boolean = prefs.getBoolean(KEY_ON, false)

    fun turnOn(): Result {
        if (isOn()) return Result(true, true, listOf("já ligado"), emptyList())
        val applied = mutableListOf<String>()
        val skipped = mutableListOf<Pair<String, String>>()
        // Snapshot antes do primeiro efeito: restauração exata na saída.
        prefs.edit()
            .putInt(KEY_PREV_FILTER, notifications.currentInterruptionFilter)
            .putBoolean(KEY_ON, true)
            .apply()
        applied += "processos próprios pausados (flag gamer_mode_on)"
        runCatching {
            val lock = wifi.createWifiLock(WIFI_LOCK_MODE, "jarvis:gamer")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
            applied += "WifiLock de baixa latência"
        }.onFailure { skipped += "wifi_lock" to (it.message ?: it.javaClass.simpleName) }
        runCatching {
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:gamer")
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
            applied += "WakeLock parcial (sessão de jogo)"
        }.onFailure { skipped += "wake_lock" to (it.message ?: it.javaClass.simpleName) }
        if (notifications.isNotificationPolicyAccessGranted) {
            runCatching {
                notifications.setInterruptionFilter(
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                )
                applied += "Não Perturbe exceto ligações"
            }.onFailure { skipped += "dnd" to (it.message ?: it.javaClass.simpleName) }
        } else {
            skipped += "dnd" to "acesso ao Não Perturbe não concedido (gate de um toque)"
        }
        return Result(true, true, applied, skipped)
    }

    fun turnOff(): Result {
        if (!isOn()) return Result(true, false, listOf("já desligado"), emptyList())
        val applied = mutableListOf<String>()
        val skipped = mutableListOf<Pair<String, String>>()
        runCatching {
            wifiLock?.takeIf { it.isHeld }?.release()
            wifiLock = null
            applied += "WifiLock liberado"
        }.onFailure { skipped += "wifi_lock" to (it.message ?: it.javaClass.simpleName) }
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            applied += "WakeLock liberado"
        }.onFailure { skipped += "wake_lock" to (it.message ?: it.javaClass.simpleName) }
        if (notifications.isNotificationPolicyAccessGranted) {
            runCatching {
                notifications.setInterruptionFilter(
                    prefs.getInt(
                        KEY_PREV_FILTER,
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    )
                )
                applied += "Não Perturbe restaurado"
            }.onFailure { skipped += "dnd" to (it.message ?: it.javaClass.simpleName) }
        }
        prefs.edit().putBoolean(KEY_ON, false).apply()
        applied += "processos próprios retomados"
        return Result(true, false, applied, skipped)
    }

    companion object {
        private const val PREFS = "jarvis_session"
        private const val KEY_ON = "gamer_mode_on"
        private const val KEY_PREV_FILTER = "gamer_prev_dnd_filter"
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L
        private val WIFI_LOCK_MODE: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }

        // Locks vivem no processo; se ele morrer, o Android os libera.
        @Volatile private var wifiLock: WifiManager.WifiLock? = null
        @Volatile private var wakeLock: PowerManager.WakeLock? = null

        /** Outros jobs próprios consultam antes de polling/sync pesado. */
        fun isOn(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ON, false)
    }
}
