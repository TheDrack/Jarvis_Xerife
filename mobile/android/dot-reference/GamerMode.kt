// REFERENCIA PORTAVEL -- nao compilado neste pacote (sem build, sem rede).
// Modo Gamer: ELE jogando no Redmi 12 sem travar/lag. Um toque liga,
// um toque restaura. Sem root, sem acessibilidade: so aquieta a casa do
// Jarvis, segura radio/CPU acordados e silencia interrupcoes com grants
// unicos dele. Espelha gamer_mode.py (plano) + app/communication/dot/gamer_executor.py
// (snapshot/rollback); degradacao sem permissao e declarada, nunca fingida.
// NAO promete: matar app de terceiro, governor de CPU/GPU, forcar banda
// Wi-Fi, QoS no roteador, medir FPS de outro app (gamer_mode.NOT_POSSIBLE).
package br.jarvis.dot.reference

import android.app.NotificationManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject

/** Adapter Android das acoes do plano; cada metodo = uma acao nomeada. */
class AndroidGamerAdapter(private val ctx: Context) {
    private val wifi = ctx.getSystemService(WifiManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // So processos do Jarvis: cancela trabalho agendado proprio por tag.
    // TODO(port): mapear cada job (ledger_poll, downloads, sync,
    // telemetry, voice_brain_prefetch, hud_render) as tags/filas reais e
    // guardar flag de pausa p/ loops em processo; resume reagenda.
    fun pauseOwn(job: String) { WorkManager.getInstance(ctx).cancelAllWorkByTag("jarvis:$job") }
    fun resumeOwn(job: String) { /* TODO(port): reagendar job */ }
    fun trimOwnCaches() { /* TODO(port): limpar caches proprios */ }
    fun releaseOwnMemory() { System.gc() } // sugestao, nao garantia

    fun wifiLockLowLatency() {
        // Baixa latencia p/ jogo online; nao forca banda/canal.
        wifiLock = wifi.createWifiLock(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "jarvis-gamer")
            .apply { setReferenceCounted(false); acquire() }
    }
    fun releaseWifiLock() { wifiLock?.takeIf { it.isHeld }?.release(); wifiLock = null }

    fun wakeLockPartial() {
        // Teto de seguranca: nunca drena bateria esquecido (auto-off antes).
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:gamer")
            .apply { setReferenceCounted(false); acquire(2 * 60 * 60 * 1000L) }
    }
    fun releaseWakeLock() { wakeLock?.takeIf { it.isHeld }?.release(); wakeLock = null }

    fun dndGranted(): Boolean = nm.isNotificationPolicyAccessGranted
    fun currentDndOn(): Boolean =
        nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

    /** Nao Perturbe exceto ligacoes. Exige grant unico dnd_policy. */
    fun dndOnExceptCalls() {
        check(dndGranted()) { "sem dnd_policy" }
        nm.setNotificationPolicy(NotificationManager.Policy(
            NotificationManager.Policy.PRIORITY_CATEGORY_CALLS,
            NotificationManager.Policy.PRIORITY_SENDERS_ANY,
            NotificationManager.Policy.PRIORITY_SENDERS_NONE))
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
    }

    /** Restaura o snapshot (filtro+policy anteriores), nunca toggle cego. */
    fun dndRestorePrevious(previousFilter: Int, previousPolicy: NotificationManager.Policy?) {
        if (!dndGranted()) return
        previousPolicy?.let { nm.setNotificationPolicy(it) }
        nm.setInterruptionFilter(previousFilter)
    }
    fun snapshotFilter(): Int = nm.currentInterruptionFilter
    fun snapshotPolicy(): NotificationManager.Policy? = nm.notificationPolicy
}

/**
 * Executor liga/restaura com snapshot persistido (sobrevive a processo
 * morto pelo HyperOS: ao reabrir, isOn continua true e restaura).
 * Plano vem do contrato; aqui so executa/registra/degrada honestamente.
 */
class GamerModeController(private val ctx: Context) {
    private val adapter = AndroidGamerAdapter(ctx)
    private val prefs = ctx.getSharedPreferences("gamer_mode", Context.MODE_PRIVATE)

    val isOn: Boolean get() = prefs.contains(KEY_SNAPSHOT)

    data class Result(val ok: Boolean, val state: String,
                      val skipped: List<Pair<String, String>>,
                      val warnings: List<String>)

    fun turnOn(grants: Set<String>): Result {
        if (isOn) return Result(true, "already_on", skipped(), warnings())
        val skipped = mutableListOf<Pair<String, String>>()
        val warnings = mutableListOf<String>()
        // Snapshot ANTES de qualquer efeito (filtro/policy DND anteriores).
        val snap = JSONObject()
            .put("started_ts", System.currentTimeMillis() / 1000)
            .put("prev_filter", adapter.snapshotFilter())
            .put("dnd_was_on", adapter.currentDndOn())
            .put("skipped", JSONArray())
            .put("warnings", JSONArray())
        // TODO(port): serializar policy anterior (categorias/senders).
        prefs.edit().putString(KEY_SNAPSHOT, snap.toString()).apply()

        val doneInverse = mutableListOf<() -> Unit>()
        try {
            for (job in OWN_JOBS) {
                adapter.pauseOwn(job)
                doneInverse += { adapter.resumeOwn(job) }
            }
            adapter.trimOwnCaches(); adapter.releaseOwnMemory()
            adapter.wifiLockLowLatency(); doneInverse += { adapter.releaseWifiLock() }
            adapter.wakeLockPartial(); doneInverse += { adapter.releaseWakeLock() }
            if ("dnd_policy" in grants && adapter.dndGranted()) {
                if (!adapter.currentDndOn()) {
                    adapter.dndOnExceptCalls()
                    doneInverse += {
                        adapter.dndRestorePrevious(
                            snap.getInt("prev_filter"), null)
                    }
                } // DND ja ligado por ele: nao mexe, nao desliga no restore
            } else {
                skipped += "dnd_on_except_calls" to "dnd_policy"
            }
            if ("usage_access" !in grants) {
                skipped += "auto_off_on_game_exit" to "usage_access"
                warnings += "sem usage_access: desligar é manual ou por timeout"
            }
            if ("battery_unrestricted" !in grants || "autostart" !in grants) {
                warnings += "HyperOS pode matar o Jarvis sem bateria livre + autostart"
            }
            // TODO(port): medir banda/ping/temp e avisar (nunca forcar):
            // 2.4 GHz, ping p95 > 50 ms, >= 42 C = gargalo declarado.
            snap.put("skipped", JSONArray(skipped.map { JSONArray(listOf(it.first, it.second)) }))
            snap.put("warnings", JSONArray(warnings))
            prefs.edit().putString(KEY_SNAPSHOT, snap.toString()).apply()
            return Result(true, "on", skipped, warnings)
        } catch (e: Exception) {
            // Rollback do que ja rodou, ordem inversa; falha declarada.
            var rollbackOk = true
            for (inverse in doneInverse.asReversed()) {
                try { inverse() } catch (_: Exception) { rollbackOk = false }
            }
            if (rollbackOk) prefs.edit().remove(KEY_SNAPSHOT).apply()
            return Result(false, "failed", skipped,
                warnings + "falha ao ligar: ${e.message}")
        }
    }

    fun turnOff(): Result {
        val raw = prefs.getString(KEY_SNAPSHOT, null)
            ?: return Result(true, "already_off", emptyList(), emptyList())
        val snap = JSONObject(raw)
        val failures = mutableListOf<String>()
        // Restaura em ordem inversa do ligar; passo que falha mantem o
        // snapshot p/ nova tentativa (nunca declara restaurado sem rodar).
        runCatching {
            if (!snap.getBoolean("dnd_was_on")) {
                adapter.dndRestorePrevious(snap.getInt("prev_filter"), null)
            }
        }.onFailure { failures += "dnd_restore_previous" }
        runCatching { adapter.releaseWakeLock() }
            .onFailure { failures += "release_wake_lock" }
        runCatching { adapter.releaseWifiLock() }
            .onFailure { failures += "release_wifi_lock" }
        for (job in OWN_JOBS.asReversed()) {
            runCatching { adapter.resumeOwn(job) }
                .onFailure { failures += "resume_own:$job" }
        }
        if (failures.isEmpty()) {
            prefs.edit().remove(KEY_SNAPSHOT).apply()
            return Result(true, "off", skipped(), warnings())
        }
        return Result(false, "failed", skipped(),
            warnings() + "restore pendente: ${failures.joinToString()}")
    }

    private fun skipped(): List<Pair<String, String>> = readPairs("skipped")
    private fun warnings(): List<String> {
        val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return emptyList()
        val arr = JSONObject(raw).optJSONArray("warnings") ?: return emptyList()
        return List(arr.length()) { arr.getString(it) }
    }
    private fun readPairs(key: String): List<Pair<String, String>> {
        val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return emptyList()
        val arr = JSONObject(raw).optJSONArray(key) ?: return emptyList()
        return List(arr.length()) {
            val p = arr.getJSONArray(it); p.getString(0) to p.getString(1)
        }
    }

    companion object {
        private const val KEY_SNAPSHOT = "snapshot"
        val OWN_JOBS = listOf("ledger_poll", "downloads", "sync",
            "telemetry", "voice_brain_prefetch", "hud_render")
    }
}
