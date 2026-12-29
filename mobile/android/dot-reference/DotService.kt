// REFERENCIA PORTAVEL -- nao compilado neste pacote (sem build, sem rede).
// Destino: Jarvis Mobile oficial (identidade/presenca/HUD/ancora), como
// servico DOT: falar com o agente sem abrir tela, por wake word, com
// registro de comandos/respostas acessivel ao Muse SO com consentimento.
// Espelha os contratos dot_voice_log.py + app/communication/dot/sync_queue.py; ao portar,
// ligar as interfaces abaixo as implementacoes reais do Mobile
// (openWakeWord/ONNX, STT local, TTS existente, fila persistida).
package br.jarvis.dot.reference

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import kotlin.concurrent.thread

/** Wake word local (ex.: openWakeWord). Audio nunca sai do celular. */
interface WakeWordEngine {
    /** Alimenta frames PCM16 16 kHz mono; retorna score 0..1. */
    fun feed(frame: ShortArray): Float
    fun reset()
}

/** STT local: recebe o trecho pos-wake, devolve texto (nunca audio p/ sync). */
interface LocalStt { fun transcribe(pcm: ShortArray): String }

/** Quem responde: metodo cristalizado > Muse > mini > fila (contrato). */
interface AgentRouter {
    data class Reply(val agent: String, val answered: String, val outcome: String)
    fun route(understood: String, heard: String): Reply
}

/** Voice ID fail-closed para escopo sensivel (power/dispatch/pagamento). */
interface VoiceIdGate { fun isOwner(pcm: ShortArray): Boolean }

/**
 * Fila de sync (semantica de app/communication/dot/sync_queue.py): so entra copia redigida,
 * id idempotente device+seq, correcao append-only, revogacao por tombstone.
 * O transporte (HTTPS/ledger) e injetado fora daqui; sem credencial no codigo.
 */
interface DotSyncQueue {
    fun enqueueRecord(redacted: Map<String, Any?>, seq: Long): Boolean
    fun revokeConsent()
}

object DotContract {
    const val WAKE_THRESHOLD = 0.5f        // dot_voice_log.WAKE_THRESHOLD
    const val WAKE_COOLDOWN_MS = 2_000L    // dot_voice_log.WAKE_COOLDOWN_S
    const val LOCAL_RETENTION_DAYS = 7     // registro local 7d/500
    const val LOCAL_MAX = 500
    const val SYNC_RETENTION_DAYS = 30
    val SENSITIVE_SCOPES = setOf("power", "agent.dispatch", "credential", "payment")
    const val PRIVATE_PHRASE = "isso não sobe"

    // Mesma redacao do contrato Python, aplicada ANTES de enfileirar:
    // o texto cru nunca entra na fila nem sai do celular.
    private val patterns = listOf(
        Regex("""(?i)\b(senha|password|token|chave|api[_-]?key|código de pareamento)\b\s*(?:é|eh|:|=)?\s*\S+""")
            to "$1 [redigido]",
        Regex("""\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b""") to "[cpf redigido]",
        Regex("""(?:\+?55\s?)?\(?\d{2}\)?\s?9\d{4}-?\d{4}\b""") to "[telefone redigido]",
        Regex("""\b[A-Za-z0-9_\-]{32,}\b""") to "[segredo redigido]",
    )
    fun redact(text: String): String =
        patterns.fold(text) { acc, (rx, repl) -> rx.replace(acc, repl) }
}

class DotService : Service() {
    // Injetados pelo Mobile ao portar (sem DI pesada: construtor manual).
    lateinit var wake: WakeWordEngine
    lateinit var stt: LocalStt
    lateinit var router: AgentRouter
    lateinit var voiceId: VoiceIdGate
    lateinit var syncQueue: DotSyncQueue
    /** Toggle explicito dele; OFF = nada sobe, nem retroativo. */
    var consentOn: () -> Boolean = { false }
    /** Seq monotonico persistido (chave de idempotencia da fila). */
    var nextSeq: () -> Long = { System.currentTimeMillis() }
    /** Registro local 7d/500 no celular (texto, 3 lados), sempre. */
    var localLog: (Map<String, Any?>) -> Unit = {}
    /** Um aparelho fala por vez (regra vigente): celular ou projetor. */
    var speak: (String) -> Unit = {}

    @Volatile private var running = false
    private var lastWakeMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+: FGS microfone exige RECORD_AUDIO concedido ANTES e
        // FOREGROUND_SERVICE_MICROPHONE no manifest; notificacao visivel
        // sempre, com acao de pausar (ele ve que o DOT esta ouvindo).
        startForeground(NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 29)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        if (!running) {
            running = true
            thread(name = "dot-wake") { listenLoop() }
        }
        return START_STICKY // HyperOS: autostart/bateria livre sao gates dele
    }

    override fun onDestroy() { running = false; super.onDestroy() }

    private fun listenLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 16_000))
        val frame = ShortArray(1_280) // 80 ms @16 kHz (janela openWakeWord)
        recorder.startRecording()
        try {
            while (running) {
                val read = recorder.read(frame, 0, frame.size)
                if (read <= 0) continue
                val conf = wake.feed(frame.copyOf(read))
                val now = System.currentTimeMillis()
                if (conf >= DotContract.WAKE_THRESHOLD &&
                    now - lastWakeMs >= DotContract.WAKE_COOLDOWN_MS) {
                    lastWakeMs = now
                    onWake(conf, recorder)
                    wake.reset()
                }
            }
        } finally {
            recorder.stop(); recorder.release()
        }
    }

    private fun onWake(conf: Float, recorder: AudioRecord) {
        // TODO(port): capturar enunciado ate silencio (VAD) com teto de
        // tempo; esqueleto le um trecho fixo para mostrar o fluxo.
        val utterance = ShortArray(16_000 * 5)
        recorder.read(utterance, 0, utterance.size)
        val heardRaw = stt.transcribe(utterance)
        val private = heardRaw.contains(DotContract.PRIVATE_PHRASE, ignoreCase = true)
        val heard = heardRaw.replace(DotContract.PRIVATE_PHRASE, "", ignoreCase = true).trim()

        // TODO(port): parser deterministico/cristalizado primeiro (metodo
        // automatico sem IA); escopo sensivel exige Voice ID fail-closed.
        val understood = "unknown" // intent ou id do metodo cristalizado
        val scope = "media"
        val reply = if (scope in DotContract.SENSITIVE_SCOPES && !voiceId.isOwner(utterance)) {
            AgentRouter.Reply("nenhum", "não confirmei sua voz para isso", "recusado")
        } else {
            router.route(understood, heard)
        }
        speak(reply.answered)

        val record = mapOf<String, Any?>(
            "ts" to System.currentTimeMillis() / 1000,
            "device" to "celular",
            "heard" to heard, "understood" to understood,
            "agent" to reply.agent, "answered" to reply.answered,
            "outcome" to reply.outcome, "wake_conf" to conf,
            "private" to private,
        )
        localLog(record) // local sempre (7d/500); sync so com consentimento
        if (consentOn() && !private) {
            val redacted = record.toMutableMap().apply {
                put("heard", DotContract.redact(heard))
                put("answered", DotContract.redact(reply.answered))
                remove("private") // privado nem tem coluna no servidor
            }
            syncQueue.enqueueRecord(redacted, nextSeq())
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "DOT Jarvis", NotificationManager.IMPORTANCE_LOW))
        // TODO(port): PendingIntent de pausar/parar + estado do consentimento.
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("DOT ouvindo a wake word")
            .setContentText("Toque para pausar")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "dot"
        private const val NOTIF_ID = 18765
    }
}
