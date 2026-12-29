package com.thedrack.jarvismobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * DOT: falar com o agente sem abrir tela.
 *
 * Escuta local da wake word "Hey Jarvis" (openWakeWord no aparelho) em
 * serviço de primeiro plano tipo microfone, com notificação visível e
 * ação de pausar. Nenhum áudio sai do celular antes da wake word: os
 * frames vivem só em RAM e são sobrescritos. Depois da wake word, o
 * comando é transcrito (SpeechRecognizer pt-BR), o parser determinístico
 * executa método local quando casa, mídia/agente caem para o cérebro no
 * Render via [JarvisApi] e a resposta é falada neste aparelho (um
 * aparelho fala por vez). Registro três lados só com consentimento,
 * redigido antes de qualquer sincronização ([DotVoiceStore]).
 *
 * Escopo sensível (power/pagamento/credencial/dispatch) nunca executa
 * direto: exige confirmação falada explícita; sem Voice ID nesta fatia,
 * qualquer outra resposta cancela (fail-closed).
 */
class DotService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var capturing = false
    private var engine: OpenWakeWordEngine? = null
    private var voice: VoiceInput? = null
    private var speech: TextToSpeech? = null
    @Volatile private var speechReady = false
    private var pendingSensitive: Pair<String, Long>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // Sem microfone concedido não há escuta: declara e para.
            setRunningPref(false)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(
            NOTIF_ID, buildNotification("Ouvindo \"Hey Jarvis\" — nenhum áudio sai do celular"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        )
        if (!running) {
            running = true
            isRunning = true
            setRunningPref(true)
            initSpeech()
            thread(name = "dot-wake") { listenLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        setRunningPref(false)
        voice?.release()
        speech?.shutdown()
        engine?.close()
        io.shutdownNow()
        super.onDestroy()
    }

    /** Falha fechada sem mentir estado: UI/tile param de dizer "ouvindo". */
    private fun failAndStop(message: String) {
        running = false
        capturing = false
        isRunning = false
        setRunningPref(false)
        notify(message)
        stopSelf()
    }

    private fun initSpeech() {
        main.post {
            voice = VoiceInput(this)
            speech = TextToSpeech(this) { status ->
                speechReady = status == TextToSpeech.SUCCESS
                if (speechReady) speech?.language = Locale("pt", "BR")
            }
        }
    }

    private fun listenLoop() {
        val eng = try {
            OpenWakeWordEngine(this).also { engine = it }
        } catch (error: Exception) {
            // Falha de modelo: declara na notificação e para. Sem fingir.
            failAndStop("DOT indisponível: ${error.message ?: error.javaClass.simpleName}")
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            WakePipeline.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, WakePipeline.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, WakePipeline.SAMPLE_RATE)
            )
        } catch (error: Exception) {
            failAndStop("DOT não conseguiu abrir o microfone.")
            stopSelf()
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            failAndStop("DOT não conseguiu abrir o microfone.")
            return
        }
        val frame = ShortArray(WakePipeline.CHUNK)
        var recording = false
        try {
            while (running) {
                if (capturing) {
                    // Entrega o microfone ao STT: enquanto o AudioRecord da
                    // wake word segura o mic, o SpeechRecognizer (outro
                    // processo) ouve silêncio e devolve "não entendi".
                    // Parar de ler não basta; tem que parar de gravar.
                    if (recording) {
                        runCatching { recorder.stop() }
                        recording = false
                    }
                    Thread.sleep(80)
                    continue
                }
                if (!recording) {
                    recorder.startRecording()
                    recording = true
                    eng.pipeline.reset()
                }
                val read = readFully(recorder, frame)
                if (read < frame.size) continue
                val score = try {
                    eng.pipeline.feed(frame)
                } catch (error: Exception) {
                    failAndStop("DOT falhou no motor de wake word e parou.")
                    return
                }
                if (score != null) {
                    eng.pipeline.reset()
                    onWake()
                }
            }
        } catch (error: Exception) {
            if (running) failAndStop("DOT não conseguiu usar o microfone.")
        } finally {
            if (recording) runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun readFully(recorder: AudioRecord, frame: ShortArray): Int {
        var offset = 0
        while (offset < frame.size && running && !capturing) {
            val read = recorder.read(frame, offset, frame.size - offset)
            if (read <= 0) return offset
            offset += read
        }
        return offset
    }

    private fun onWake() {
        capturing = true
        // Sinal sonoro curto: ele sabe que foi ouvido sem olhar a tela.
        runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 60)
                .startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        }
        notify("Ouvindo o comando…")
        main.postDelayed({
            val v = voice
            if (v == null || !v.available) {
                finishTurn("", "reconhecedor indisponível", "Reconhecimento de voz indisponível neste aparelho.")
                return@postDelayed
            }
            v.listen(
                onPartialText = {},
                onFinalText = { heard -> route(heard) },
                onFailure = { error -> finishTurn("", "falha de reconhecimento", error) }
            )
        }, 450)
    }

    private fun route(rawHeard: String) {
        // O STT às vezes transcreve a própria wake word junto do comando.
        val heard = DotParser.stripWakePrefix(rawHeard)
        // Confirmação pendente de escopo sensível tem prioridade e expira.
        val pending = pendingSensitive
        if (pending != null) {
            pendingSensitive = null
            val fresh = System.currentTimeMillis() - pending.second < CONFIRM_WINDOW_MS
            when {
                fresh && DotParser.isConfirmation(heard) ->
                    askAgent(pending.first, heard, "sensível confirmado")
                fresh && DotParser.isRefusal(heard) ->
                    finishTurn(heard, "sensível recusado", "Cancelado.")
                else ->
                    finishTurn(heard, "sensível sem confirmação", "Não confirmei; nada foi feito.")
            }
            return
        }
        when (val intent = DotParser.parse(heard)) {
            is DotIntent.Volume -> {
                val answer = applyVolume(intent)
                finishTurn(heard, "volume local", answer)
            }
            DotIntent.Mute -> {
                val audio = getSystemService(AudioManager::class.java)
                audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0
                )
                finishTurn(heard, "mudo local", "Som desligado.")
            }
            is DotIntent.Sensitive -> {
                pendingSensitive = intent.text to System.currentTimeMillis()
                speakThenCapture("Isso é sensível. Confirma?")
                DotVoiceStore(this).append(heard, "sensível:${intent.scope}", "aguardando confirmação")
            }
            is DotIntent.Media -> askAgent(intent.text, heard, "mídia via agente")
            is DotIntent.MediaAndVolume -> {
                val volumeAnswer = applyVolume(intent.volume)
                askAgent(intent.text, heard, "mídia via agente + volume local ($volumeAnswer)")
            }
            is DotIntent.Agent -> askAgent(intent.text, heard, "agente")
        }
    }

    private fun applyVolume(intent: DotIntent.Volume): String {
        val audio = getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (intent.percent != null) {
            val target = (max * intent.percent / 100).coerceIn(0, max)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            return "Volume em ${intent.percent} por cento."
        }
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = (current + (intent.deltaSteps ?: 0)).coerceIn(0, max)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        val pct = if (max > 0) target * 100 / max else 0
        return "Volume em $pct por cento."
    }

    private fun askAgent(text: String, heard: String, understood: String) {
        io.execute {
            val reply = runCatching { JarvisApi.sendMessage(this, text) }
                .getOrElse { ChatReply(false, "", "Falha ao falar com o Jarvis.") }
            val answer = if (reply.success) reply.text
                else reply.error ?: "Sem resposta do Jarvis."
            main.post { finishTurn(heard, understood, answer) }
        }
    }

    /** Fala a pergunta e reabre a captura para a resposta (confirmação). */
    private fun speakThenCapture(question: String) {
        speak(question)
        main.postDelayed({
            val v = voice
            if (v == null || !v.available) {
                pendingSensitive = null
                capturing = false
                notify("Ouvindo \"Hey Jarvis\"")
                return@postDelayed
            }
            v.listen(
                onPartialText = {},
                onFinalText = { heard -> route(heard) },
                onFailure = {
                    pendingSensitive = null
                    finishTurn("", "sensível sem confirmação", "Não ouvi a confirmação; nada foi feito.")
                }
            )
        }, 1_600)
    }

    private fun finishTurn(heard: String, understood: String, answer: String) {
        if (heard.isNotBlank() || understood.isNotBlank()) {
            DotVoiceStore(this).append(heard, understood, answer)
        }
        speak(answer)
        capturing = false
        notify("Ouvindo \"Hey Jarvis\" — nenhum áudio sai do celular")
    }

    private fun speak(text: String) {
        if (!speechReady) return
        val params = android.os.Bundle().apply {
            putInt(
                TextToSpeech.Engine.KEY_PARAM_STREAM,
                AudioManager.STREAM_MUSIC
            )
        }
        speech?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "dot-reply")
    }

    private fun notify(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "DOT Jarvis", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("DOT Jarvis")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Pausar", stopIntent).build()
            )
            .build()
    }

    private fun setRunningPref(on: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_RUNNING, on).apply()
    }

    companion object {
        const val ACTION_STOP = "com.thedrack.jarvismobile.DOT_STOP"
        private const val CHANNEL = "dot"
        private const val NOTIF_ID = 18766
        private const val CONFIRM_WINDOW_MS = 30_000L
        private const val PREFS = "jarvis_session"
        private const val KEY_RUNNING = "dot_listening"

        @Volatile var isRunning: Boolean = false
            private set

        fun isListening(context: Context): Boolean =
            isRunning || context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_RUNNING, false)

        fun start(context: Context) {
            val intent = Intent(context, DotService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DotService::class.java))
        }
    }
}
