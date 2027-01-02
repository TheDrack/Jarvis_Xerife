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
import com.thedrack.jarvismobile.remote.UnifiedVoice
import kotlin.concurrent.thread

/**
 * DOT: falar com o agente sem abrir tela.
 *
 * Escuta local da wake word "Hey Jarvis" (openWakeWord no aparelho) em
 * serviço de primeiro plano tipo microfone, com notificação visível e
 * ações Falar/Pausar/Retomar/Parar (paridade MuseDive: Talk/Pause/Stop
 * visíveis; aqui Pausar mantém o serviço sem ouvir, Parar encerra). Nenhum áudio sai do celular antes da wake word: os
 * frames vivem só em RAM e são sobrescritos. Depois da wake word, o
 * comando é transcrito (SpeechRecognizer pt-BR), o parser determinístico
 * executa método local quando casa, mídia executa no projetor pelo canal
 * LAN pareado ([DotProjectorClient], mesmo protocolo do Remote) e só o
 * que o projetor não reconhece cai para o cérebro no Render via
 * [JarvisApi]; a resposta é falada neste aparelho (um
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
    // Supervisão em executor próprio: a espera pela correção do Muse
    // nunca pode bloquear a fila de comandos de voz.
    private val supervisionIo = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var capturing = false
    private var engine: OpenWakeWordEngine? = null
    private var voice: VoiceInput? = null
    private var speech: TextToSpeech? = null
    @Volatile private var speechReady = false
    private var pendingSensitive: Pair<String, Long>? = null
    @Volatile private var turnStartedAt: Long = 0L
    @Volatile private var pendingTalk = false
    @Volatile private var pendingRepeat: String? = null
    // Assistente virtual movel (02/01/2027).
    @Volatile private var lastRoutineCheck = 0L
    @Volatile private var followUpChain = 0
    @Volatile private var followUpActive = false
    @Volatile private var recordingMacro: String? = null
    private val recordedSteps = mutableListOf<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Stop real: encerra escuta, captura e serviço.
                paused = false
                isPaused = false
                capturing = false
                pendingSensitive = null
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                paused = true
                isPaused = true
                notify("DOT pausado — não está ouvindo")
                return START_STICKY
            }
            ACTION_RESUME -> {
                paused = false
                isPaused = false
                notify("Ouvindo \"Hey Jarvis\" — nenhum áudio sai do celular")
                return START_STICKY
            }
            ACTION_TALK -> {
                if (running && !paused && !capturing) {
                    onWake()
                    return START_STICKY
                }
                if (paused) {
                    notify("DOT pausado — toque em Retomar para falar")
                    return START_STICKY
                }
                // Serviço parado: sobe e fala assim que a escuta armar.
                pendingTalk = true
            }
            ACTION_CONFIRM -> return resolvePendingAction(confirmed = true)
            ACTION_CANCEL -> return resolvePendingAction(confirmed = false)
            ACTION_REPEAT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isBlank()) return START_NOT_STICKY
                if (running && !paused && !capturing) {
                    capturing = true
                    turnStartedAt = System.currentTimeMillis()
                    route(text)
                    return START_STICKY
                }
                if (paused) {
                    notify("DOT pausado — toque em Retomar para repetir")
                    return START_STICKY
                }
                pendingRepeat = text
            }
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
            if (pendingTalk) {
                pendingTalk = false
                main.postDelayed({ if (running && !paused && !capturing) onWake() }, 900)
            }
            pendingRepeat?.let { text ->
                pendingRepeat = null
                main.postDelayed({
                    if (running && !paused && !capturing) {
                        capturing = true
                        turnStartedAt = System.currentTimeMillis()
                        route(text)
                    }
                }, 900)
            }
            setRunningPref(true)
            initSpeech()
            // Retry da supervisão: registro que não subiu numa
            // sessão anterior tenta de novo ao ligar o DOT.
            supervisionIo.execute { drainPendingSupervision() }
            thread(name = "dot-wake") { listenLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        paused = false
        isRunning = false
        isPaused = false
        setRunningPref(false)
        voice?.release()
        speech?.shutdown()
        engine?.close()
        io.shutdownNow()
        supervisionIo.shutdownNow()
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
                if (paused) {
                    if (recording) {
                        runCatching { recorder.stop() }
                        recording = false
                    }
                    Thread.sleep(120)
                    continue
                }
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
                val now = System.currentTimeMillis()
                if (now - lastRoutineCheck >= 1_000L) {
                    lastRoutineCheck = now
                    if (!capturing) checkRoutine(now)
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

    private fun onWake(fromFollowUp: Boolean = false) {
        capturing = true
        turnStartedAt = System.currentTimeMillis()
        if (!fromFollowUp) {
            followUpChain = 0
            followUpActive = false
        } else {
            followUpActive = true
        }
        // Sinal sonoro curto: ele sabe que foi ouvido sem olhar a tela.
        runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 60)
                .startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        }
        notify("Ouvindo o comando…")
        main.postDelayed({
            val v = voice
            if (v == null || !v.available) {
                finishTurn("", "reconhecedor indisponível", "Reconhecimento de voz indisponível neste aparelho.", agent = "nenhum", outcome = "falhou")
                return@postDelayed
            }
            v.listen(
                onPartialText = {},
                onFinalText = { heard -> route(heard) },
                onFailure = { error -> finishTurn("", "falha de reconhecimento", error, agent = "nenhum", outcome = "falhou") }
            )
        }, 450)
    }

    private fun route(rawHeard: String) {
        // O STT às vezes transcreve a própria wake word junto do comando.
        val heard = DotParser.stripWakePrefix(rawHeard)
        // Confirmação pendente de escopo sensível tem prioridade e expira.
        if (pendingSensitive != null) {
            resolvePendingSensitive(heard)
            return
        }
        // Conversa continua: "para" ou "nao" encerra sem cair no cerebro.
        if (followUpActive && DotParser.isRefusal(heard)) {
            finishTurn(heard, "conversa encerrada", "Certo.", agent = "local", outcome = "recusado")
            return
        }
        if (handleAssistantMeta(heard)) return
        // Memoria local: apelidos e comandos ensinados trocam antes do parser.
        val expanded = VoiceMemory.applyAliases(
            heard, AssistantStore(this).aliases()
        )
        val intent = DotParser.parse(expanded)
        // Modo criança: fora da allowlist, recusa declarada.
        val store = AssistantStore(this)
        if (store.childMode() && !VoiceChildMode.isAllowed(intent)) {
            finishTurn(
                heard, "modo criança", VoiceChildMode.BLOCKED_REASON,
                agent = "local", outcome = "recusado"
            )
            return
        }
        // Pack de comandos (Supabase): a frase do pack manda no
        // roteiro, antes do parser fixo.
        if (packKeyOnProjector(expanded, heard)) return
        when (intent) {
            is DotIntent.Volume -> {
                val answer = applyVolume(intent)
                finishTurn(
                    heard, "volume local", answer, agent = "local",
                    postcondition = answer
                )
            }
            DotIntent.Mute -> {
                val audio = getSystemService(AudioManager::class.java)
                audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0
                )
                finishTurn(
                    heard, "mudo local", "Som desligado.", agent = "local",
                    postcondition = "stream de música mutado neste aparelho"
                )
            }
            is DotIntent.Sensitive -> {
                pendingSensitive = intent.text to System.currentTimeMillis()
                speakThenCapture(
                    if (intent.scope == "power" &&
                        "power" in DotParser.fold(intent.text)
                    ) {
                        "Desligar no Power pode pedir o botão físico " +
                            "para religar. Confirma?"
                    } else {
                        "Isso é sensível. Confirma?"
                    }
                )
                DotVoiceStore(this).append(heard, "sensível:${intent.scope}", "aguardando confirmação")
            }
            is DotIntent.Media ->
                mediaOnProjector(intent.text, heard, "mídia no projetor")
            is DotIntent.Projector ->
                mediaOnProjector(
                    intent.text, heard, "comando pré-pronto no projetor",
                    power = DotParser.isWakePhrase(intent.text)
                )
            is DotIntent.MediaAndVolume -> {
                val volumeAnswer = applyVolume(intent.volume)
                mediaOnProjector(
                    intent.text, heard,
                    "mídia no projetor + volume local ($volumeAnswer)"
                )
            }
            DotIntent.Status -> statusOnProjector(heard)
            is DotIntent.Agent ->
                // Voz única: frase que o parser do Controle reconhece
                // executa pelo mesmo caminho LAN dele, sem Render.
                // Só fala livre cai no cérebro.
                if (UnifiedVoice.isPrebuiltCommand(intent.text)) {
                    mediaOnProjector(
                        intent.text, heard,
                        "comando do controle: " +
                            UnifiedVoice.describe(intent.text)
                    )
                } else {
                    askAgent(intent.text, heard, "agente")
                }
        }
    }

    /**
     * Confirmacao pendente (fala "sim/nao" ou botao da notificacao).
     */
    private fun resolvePendingSensitive(heard: String) {
        val pending = pendingSensitive ?: return
        pendingSensitive = null
        val fresh = System.currentTimeMillis() - pending.second < CONFIRM_WINDOW_MS
        when {
            fresh && DotParser.isConfirmation(heard) -> {
                val folded = DotParser.fold(pending.first)
                if ("deslig" in folded || "power" in folded ||
                    "apaga a tela" in folded || "liga o projetor" in folded ||
                    "sleep" in folded || "modo espera" in folded
                ) {
                    mediaOnProjector(
                        pending.first, heard,
                        "power confirmado no projetor", power = true
                    )
                } else {
                    askAgent(pending.first, heard, "sensível confirmado", sensitiveConfirmed = true)
                }
            }
            fresh && DotParser.isRefusal(heard) ->
                finishTurn(heard, "sensível recusado", "Cancelado.", agent = "local", outcome = "recusado")
            else ->
                finishTurn(heard, "sensível sem confirmação", "Não confirmei; nada foi feito.", agent = "local", outcome = "recusado")
        }
    }

    /** Botoes Confirmar/Cancelar da notificacao. */
    private fun resolvePendingAction(confirmed: Boolean): Int {
        if (pendingSensitive == null) {
            notify("Nada para confirmar agora")
            return START_STICKY
        }
        capturing = true
        turnStartedAt = System.currentTimeMillis()
        resolvePendingSensitive(if (confirmed) "sim" else "não")
        return START_STICKY
    }

    /**
     * Comandos do assistente local (02/01/2027): memoria, macros e
     * boletim nao precisam do cerebro. True = ja tratou o turno.
     */
    private fun handleAssistantMeta(heard: String): Boolean {
        val store = AssistantStore(this)
        val creating = recordingMacro
        if (creating != null) {
            if (VoiceMacros.parseRecordStop(heard)) {
                val steps = recordedSteps.toList()
                recordingMacro = null
                recordedSteps.clear()
                if (steps.isEmpty()) {
                    finishTurn(heard, "macro vazia", "Nenhum passo gravado; nada foi salvo.", agent = "local", outcome = "falhou")
                } else {
                    store.saveMacro(creating, steps)
                    finishTurn(heard, "macro $creating", "$creating salvo com ${steps.size} passos.", agent = "local")
                }
                return true
            }
            if (!VoiceMacros.isSafeStep(heard)) {
                finishTurn(heard, "passo sensivel recusado", "Esse passo e sensivel e nao entra em macro.", agent = "local", outcome = "recusado")
                return true
            }
            if (recordedSteps.size >= VoiceMacros.MAX_STEPS) {
                finishTurn(heard, "macro cheia", "A macro ja tem o maximo de passos. Diga fim da gravacao.", agent = "local", outcome = "falhou")
                return true
            }
            recordedSteps.add(DotParser.stripWakePrefix(heard))
            finishTurn(heard, "passo ${recordedSteps.size}", "Passo ${recordedSteps.size} gravado.", agent = "local")
            return true
        }
        if (store.childMode() &&
            (VoiceMacros.parseRecordStart(heard) != null ||
                VoiceMemory.parseEdit(heard) != null)
        ) {
            finishTurn(
                heard, "modo criança",
                "Modo criança: não posso mudar memória ou macros.",
                agent = "local", outcome = "recusado"
            )
            return true
        }
        VoiceMacros.parseRecordStart(heard)?.let { name ->
            recordingMacro = name
            recordedSteps.clear()
            finishTurn(heard, "gravar $name", "Gravando $name. Diga os comandos. Para terminar, diga fim da gravacao.", agent = "local")
            return true
        }
        when (val edit = VoiceMemory.parseEdit(heard)) {
            is VoiceMemoryEdit.Remember -> {
                store.rememberAlias(edit.alias, edit.value)
                store.removeUnknown(edit.alias)
                finishTurn(heard, "memoria local", "Guardei: ${edit.alias} e ${edit.value}.", agent = "local")
                return true
            }
            is VoiceMemoryEdit.Forget -> {
                store.forgetAlias(edit.alias)
                finishTurn(heard, "memoria local", "Esqueci ${edit.alias}.", agent = "local")
                return true
            }
            null -> {}
        }
        val macro = VoiceMacros.match(heard, store.macros(), packMacros())
        if (macro != null) {
            runMacro(macro, heard)
            return true
        }
        return false
    }

    /** Macros declaradas no pack de comandos (Supabase -> projetor). */
    private fun packMacros(): List<VoiceMacro> =
        CommandPack.macros(CommandPack.active(this))

    /**
     * Executa os passos da macro em ordem; para no primeiro que falhar.
     * Passo local usa apelido e comando do pack antes do projetor.
     */
    private fun runMacro(
        macro: VoiceMacro,
        heard: String,
        allowFollowUp: Boolean = true
    ) {
        io.execute {
            val client = DotProjectorClient(this)
            val pack = CommandPack.active(this)
            val aliases = AssistantStore(this).aliases()
            var executed = 0
            var failure: String? = null
            for ((index, step) in macro.steps.withIndex()) {
                // Pausa entre passos: espera N segundos / minutos.
                val waitMs = VoiceMacros.parseWaitMs(step)
                if (waitMs != null) {
                    try {
                        Thread.sleep(waitMs.coerceAtMost(15_000L))
                    } catch (_: InterruptedException) {
                        failure = "Passo ${index + 1} interrompido."
                        break
                    }
                    continue
                }
                val packSteps = macro.packSteps
                val err = if (packSteps != null) {
                    runPackCommand(
                        packSteps.optJSONObject(index),
                        client, queuedSpeech = true
                    )
                } else {
                    val expanded = VoiceMemory.applyAliases(step, aliases)
                    val cmd = CommandPack.commandForPhrase(pack, expanded)
                    if (cmd != null) {
                        runPackCommand(cmd, client, queuedSpeech = true)
                    } else {
                        val outcome = runCatching {
                            client.voiceCommand(expanded)
                        }.getOrElse {
                            DotProjectorContract.Outcome.Failed(
                                "falha inesperada no canal com o projetor"
                            )
                        }
                        when (outcome) {
                            is DotProjectorContract.Outcome.Executed -> null
                            DotProjectorContract.Outcome.NotRecognized ->
                                "nao reconhecido pelo projetor"
                            is DotProjectorContract.Outcome.Failed ->
                                "nao executou: ${outcome.reason}"
                        }
                    }
                }
                if (err != null) {
                    failure = "Passo ${index + 1} $err."
                    break
                }
                executed += 1
            }
            val answer = failure ?: "Feito: ${macro.name} com $executed passos."
            main.post {
                finishTurn(
                    heard, "macro ${macro.name}", answer,
                    agent = "macro",
                    outcome = if (failure == null) "ok" else "falhou",
                    postcondition = if (failure == null) "projetor executou $executed passos" else null,
                    allowFollowUp = allowFollowUp
                )
            }
        }
    }

    /**
     * Rotina por horario (02/01/2027): so roda com o DOT ligado e
     * visivel. Marca o dia antes de executar para nao repetir.
     */
    private fun checkRoutine(nowMs: Long) {
        val calendar = java.util.Calendar.getInstance()
        val nowHHmm = "%02d:%02d".format(
            calendar.get(java.util.Calendar.HOUR_OF_DAY),
            calendar.get(java.util.Calendar.MINUTE)
        )
        val today = "%04d-%02d-%02d".format(
            calendar.get(java.util.Calendar.YEAR),
            calendar.get(java.util.Calendar.MONTH) + 1,
            calendar.get(java.util.Calendar.DAY_OF_MONTH)
        )
        val store = AssistantStore(this)
        val routine = store.dueRoutine(nowHHmm, today) ?: return
        val macro = VoiceMacros.all(store.macros(), packMacros())
            .firstOrNull { it.name == routine.macro }
        store.markRoutineFired(routine.time, today)
        if (macro == null) {
            main.post {
                finishTurn(
                    "rotina ${routine.time}", "rotina sem macro",
                    "Rotina das ${routine.time} não rodou: ${routine.macro} não existe.",
                    agent = "local", outcome = "falhou", allowFollowUp = false
                )
            }
            return
        }
        capturing = true
        turnStartedAt = nowMs
        runMacro(macro, "rotina ${routine.time}", allowFollowUp = false)
    }

    /** Boletim rapido: pareamento e prova de canal, falado curto. */
    private fun statusOnProjector(heard: String) {
        io.execute {
            val client = DotProjectorClient(this)
            val any = client.isAnyPaired()
            val dot = client.isPaired()
            val remote = client.isRemotePaired()
            val channel = if (any) runCatching { client.testChannel() }
                .getOrDefault("canal sem prova agora") else "sem pareamento"
            val brief = if (any) runCatching { client.fetchBriefStatus() }
                .getOrNull() else null
            val answer = VoiceBrief.status(
                any, dot, remote, channel,
                lastOpenApp = brief?.first.orEmpty(),
                lastMessage = brief?.second.orEmpty()
            )
            main.post {
                finishTurn(
                    heard, "boletim do projetor", answer,
                    agent = "local",
                    outcome = if (VoiceBrief.channelProven(channel)) "ok" else "falhou",
                    postcondition = answer
                )
            }
        }
    }

    /**
     * Comando do pack de dados: frase -> tecla da allowlist pelo
     * mesmo canal LAN do controle. True = era do pack (executou ou
     * declarou o motivo); false = segue o fluxo normal.
     */
    private fun packKeyOnProjector(text: String, heard: String): Boolean {
        val pack = CommandPack.active(this)
        val cmd = CommandPack.commandForPhrase(pack, text) ?: return false
        io.execute {
            CommandPack.refresh(this) {
                DotProjectorClient(this).fetchCommandPackBody()
            }
            val err = runPackCommand(cmd, DotProjectorClient(this))
            main.post {
                if (err == null) {
                    finishTurn(
                        heard, "pack v${pack.version}: ${cmd.optString("acao")}",
                        "Feito.", agent = "command-pack",
                        outcome = "ok",
                        postcondition = "comando do pack executado"
                    )
                } else {
                    finishTurn(
                        heard, "pack v${pack.version}: ${cmd.optString("acao")}",
                        "Não executou: $err",
                        agent = "command-pack", outcome = "falhou"
                    )
                }
            }
        }
        return true
    }

    /**
     * Executa um comando do pack (enum fechado, sem power).
     * Devolve null quando executou; senão, o motivo exato.
     */
    private fun runPackCommand(
        cmd: org.json.JSONObject?,
        client: DotProjectorClient,
        queuedSpeech: Boolean = false
    ): String? {
        if (cmd == null) return "passo fora do enum"
        return when (cmd.optString("acao")) {
            "remote_key" -> {
                val wire = cmd.optString("tecla")
                val key = RemoteKey.fromWire(wire)
                    ?.takeIf { it.wire in CommandPack.ALLOWED_KEYS }
                if (key == null) "tecla fora da allowlist"
                else when (val o = client.sendRemoteKey(key)) {
                    is RemoteControlContract.Outcome.Executed -> null
                    is RemoteControlContract.Outcome.Failed -> o.reason
                }
            }
            "volume_set" -> {
                val pct = cmd.optInt("percent", -1)
                if (pct !in 0..100) "percent invalido" else {
                    applyVolume(DotIntent.Volume(null, pct))
                    null
                }
            }
            "speak" -> {
                val texto = cmd.optString("texto")
                if (texto.isBlank()) "texto invalido" else {
                    if (queuedSpeech) {
                        main.post { speakQueued(texto) }
                    } else {
                        main.post { speak(texto) }
                    }
                    null
                }
            }
            else -> "passo fora do enum"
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

    /**
     * Mídia pelo canal LAN pareado: o projetor executa com o parser
     * determinístico dele e devolve executed/reply_text. Executou =
     * sucesso com pós-condição. Não reconheceu = cérebro tenta, mas
     * sem execução a resposta declara o motivo. Não pareado/fora da
     * rede/escopo negado = motivo exato falado, sem roundtrip fingido.
     */
    private fun mediaOnProjector(
        text: String, heard: String, understood: String,
        power: Boolean = false
    ) {
        io.execute {
            val outcome = runCatching {
                val client = DotProjectorClient(this)
                // Power/Sleep só pela credencial remote autorizada;
                // DOT continua sem power por desenho.
                if (power) client.powerVoiceCommand(text)
                else client.voiceCommand(text)
            }
                .getOrElse {
                    DotProjectorContract.Outcome.Failed(
                        "falha inesperada no canal com o projetor"
                    )
                }
            when (outcome) {
                is DotProjectorContract.Outcome.Executed -> {
                    // Resposta curta: comando executado nao soma
                    // segundos de TTS (historico do Remote).
                    val answer = DotOutcome.shortReply(
                        outcome.replyText.ifBlank { "Feito no projetor." }
                    )
                    main.post {
                        finishTurn(
                            heard, understood, answer,
                            agent = "projetor-lan",
                            outcome = "ok",
                            postcondition = "projetor executou ${outcome.command}"
                        )
                    }
                }
                DotProjectorContract.Outcome.NotRecognized ->
                    if (power || UnifiedVoice.isPrebuiltCommand(text)) {
                        // Comando do controle não cai no cérebro:
                        // Render fora não vira 503 em comando local.
                        main.post {
                            finishTurn(
                                heard, understood,
                                "O projetor não reconheceu; nada foi feito.",
                                agent = "projetor-lan", outcome = "falhou"
                            )
                        }
                    } else {
                        // Aprendizado local: guarda a frase para o usuario
                        // ensinar como apelido/comando no painel DOT.
                        AssistantStore(this).addUnknown(text)
                        askAgent(text, heard, understood, mediaRequested = true)
                    }
                is DotProjectorContract.Outcome.Failed -> {
                    if (power || UnifiedVoice.isPrebuiltCommand(text)) {
                        // Cérebro não executa comando do controle:
                        // motivo exato do canal e fim, sem 503.
                        main.post {
                            finishTurn(
                                heard, understood,
                                "Não executou: ${outcome.reason}",
                                agent = "projetor-lan", outcome = "falhou"
                            )
                        }
                        return@execute
                    }
                    // Cérebro ainda pode responder a parte de conversa,
                    // mas a mídia não aconteceu: o motivo do canal
                    // entra no julgamento final, sem sucesso fingido.
                    askAgent(
                        text, heard, understood,
                        mediaRequested = true,
                        mediaFailureReason = outcome.reason
                    )
                }
            }
        }
    }

    private fun askAgent(
        text: String,
        heard: String,
        understood: String,
        sensitiveConfirmed: Boolean = false,
        mediaRequested: Boolean = false,
        mediaFailureReason: String? = null
    ) {
        io.execute {
            val reply = runCatching { JarvisApi.sendVoiceMessage(this, text) }
                .getOrElse {
                    VoiceReply(false, "", "Falha ao falar com o Jarvis.", "nenhum")
                }
            val rawAnswer = if (reply.success) reply.text
                else if (UnifiedVoice.isBrainUnavailable(reply.error)) {
                    // Fala livre com Render fora: declara cérebro
                    // indisponível; comando local segue vivo.
                    UnifiedVoice.brainUnavailableReply(reply.error)
                } else reply.error ?: "Sem resposta do Jarvis."
            // Ação proposta de volume executa local com pós-condição.
            // Mídia que chegou aqui não executou no projetor (não
            // reconhecida lá ou canal falhou): DotOutcome declara
            // falhou com o motivo exato e pós-condição nula.
            var postcondition: String? = null
            val action = reply.actionJson?.let {
                runCatching { org.json.JSONObject(it) }.getOrNull()
            }
            val actionType = action?.optString("tipo")?.takeIf { it.isNotBlank() }
            if (reply.success && actionType == "volume") {
                val params = action.optJSONObject("params")
                val level = params?.optInt("level", -1) ?: -1
                if (level in 0..100) {
                    postcondition = applyVolume(DotIntent.Volume(null, level))
                }
            }
            val verdict = DotOutcome.judge(
                success = reply.success,
                answer = rawAnswer,
                mediaRequested = mediaRequested,
                actionType = actionType,
                postcondition = postcondition,
                mediaFailureReason = mediaFailureReason
                    ?: if (mediaRequested) {
                        "o projetor não reconheceu o comando e o cérebro " +
                            "não executa mídia daqui"
                    } else null
            )
            main.post {
                finishTurn(
                    heard, understood, verdict.answer,
                    agent = reply.agent,
                    outcome = verdict.outcome,
                    actionJson = reply.actionJson,
                    // Falhou = sem pós-condição declarada, para a
                    // supervisão marcar em vez de ver sucesso.
                    postcondition = if (verdict.outcome == "ok") postcondition else null,
                    sensitiveConfirmed = sensitiveConfirmed
                )
            }
        }
    }

    /** Fala a pergunta e reabre a captura para a resposta (confirmação). */
    private fun speakThenCapture(question: String) {
        speak(question)
        // Botoes Confirmar/Cancelar aparecem na notificacao.
        notify(question)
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
                    finishTurn("", "sensível sem confirmação", "Não ouvi a confirmação; nada foi feito.", agent = "local", outcome = "recusado")
                }
            )
        }, 1_600)
    }

    /**
     * Fecha a solicitação: registro local três lados, fala a resposta e,
     * com consentimento ligado, sincroniza o registro redigido para a
     * supervisão do Muse acompanhar cada interação. Se o Muse corrigir,
     * a correção é falada de volta uma vez, declarando que foi ele.
     */
    private fun finishTurn(
        heard: String,
        understood: String,
        answer: String,
        agent: String = "local",
        outcome: String = "ok",
        actionJson: String? = null,
        postcondition: String? = null,
        sensitiveConfirmed: Boolean = false,
        allowFollowUp: Boolean = true
    ) {
        pendingSensitive = null
        val store = DotVoiceStore(this)
        if (heard.isNotBlank() || understood.isNotBlank()) {
            store.append(heard, understood, answer)
        }
        // Resposta curta e falada primeiro; o texto completo fica no
        // registro e na notificacao.
        val spoken = DotOutcome.shortReply(answer)
        speak(spoken)
        capturing = false
        // Transcrição visível na notificação única.
        UnifiedVoice.noteTranscript(heard, understood, answer)
        notify("Ouvindo \"Hey Jarvis\" — nenhum áudio sai do celular")
        val wasFollowUp = followUpActive
        followUpActive = false
        // Continuar a conversa sem repetir Hey Jarvis, com teto de turnos.
        val assistant = AssistantStore(this)
        val keepRecording = recordingMacro != null && outcome == "ok"
        val canContinue = keepRecording ||
            (allowFollowUp && assistant.followUpEnabled() &&
                VoiceFollowUp.shouldContinue(true, followUpChain, outcome))
        if (running && !paused && canContinue) {
            followUpChain = if (keepRecording) 0 else followUpChain + 1
            val chainAt = followUpChain
            main.postDelayed({
                if (running && !paused && !capturing && followUpChain == chainAt) {
                    onWake(fromFollowUp = true)
                }
            }, VoiceFollowUp.delayFor(spoken))
        } else if (wasFollowUp) {
            followUpChain = 0
        }
        if (!store.consentGiven() || DotContract.isPrivate(heard)) return
        if (heard.isBlank() && understood.isBlank()) return
        val clientRecordId = java.util.UUID.randomUUID().toString()
        val latencyMs = if (turnStartedAt > 0) {
            (System.currentTimeMillis() - turnStartedAt).toInt()
        } else null
        val record = org.json.JSONObject()
            .put("client_record_id", clientRecordId)
            .put("heard", DotContract.redact(heard))
            .put("understood", DotContract.redact(understood))
            .put("answered", DotContract.redact(answer))
            .put("agent", agent)
            .put("outcome", outcome)
            .put("sensitive_confirmed", sensitiveConfirmed)
        if (latencyMs != null) record.put("latency_ms", latencyMs)
        if (actionJson != null) {
            runCatching { record.put("action_proposed", org.json.JSONObject(actionJson)) }
        }
        if (postcondition != null) record.put("postcondition", DotContract.redact(postcondition))
        // Fila persistente primeiro: se o sync falhar (rede, sessão,
        // servidor), o registro espera no aparelho e o próximo
        // finishTurn/início do serviço tenta de novo. Só sai da
        // fila com aceite do servidor (idempotente por correlation).
        store.enqueuePending(record)
        supervisionIo.execute {
            val acceptedIds = drainPendingSupervision()
            if (clientRecordId !in acceptedIds) return@execute
            // Correção do Muse: consulta espaçada, fala uma vez só.
            // Sem fingir tempo real: se demorar, a fala declara a origem.
            for (delayMs in longArrayOf(25_000, 60_000, 180_000)) {
                runCatching { Thread.sleep(delayMs) }
                    .onFailure { return@execute }
                if (!running) return@execute
                val correction = runCatching {
                    JarvisApi.fetchDotCorrection(this, clientRecordId)
                }.getOrNull()
                if (!correction.isNullOrBlank()) {
                    store.append(heard, "correção do Muse", correction)
                    main.post { speak(correction) }
                    return@execute
                }
            }
        }
    }

    /**
     * Drena a fila de supervisão em ordem, no executor próprio.
     * Para no primeiro registro sem aceite (preserva ordem; retry no
     * próximo finishTurn ou início do serviço). Consentimento
     * revogado apaga a fila em vez de enviar. Retorna os ids aceitos
     * nesta passada.
     */
    private fun drainPendingSupervision(): Set<String> {
        val store = DotVoiceStore(this)
        if (!store.consentGiven()) {
            store.clearPending()
            return emptySet()
        }
        val accepted = mutableSetOf<String>()
        for (record in store.pendingRecords()) {
            if (!store.consentGiven()) {
                store.clearPending()
                break
            }
            val ok = runCatching { JarvisApi.syncDotRecord(this, record) }
                .getOrDefault(false)
            if (!ok) break
            val id = record.optString("client_record_id")
            store.removePending(id)
            accepted.add(id)
        }
        return accepted
    }

    private fun speak(text: String) {
        speakWith(text, TextToSpeech.QUEUE_FLUSH)
    }

    /** Fala de passo de macro: entra na fila sem cortar a fala anterior. */
    private fun speakQueued(text: String) {
        speakWith(text, TextToSpeech.QUEUE_ADD)
    }

    private fun speakWith(text: String, queueMode: Int) {
        if (!speechReady) return
        val params = android.os.Bundle().apply {
            putInt(
                TextToSpeech.Engine.KEY_PARAM_STREAM,
                AudioManager.STREAM_MUSIC
            )
        }
        speech?.speak(text, queueMode, params, "dot-reply")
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
        fun serviceIntent(requestCode: Int, action: String): PendingIntent =
            PendingIntent.getService(
                this, requestCode,
                Intent(this, DotService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val transcript = UnifiedVoice.transcriptText()
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle("DOT Jarvis")
            .setContentText(if (transcript.isBlank()) text else transcript)
            .setStyle(
                Notification.BigTextStyle()
                    .bigText(if (transcript.isBlank()) text else transcript)
            )
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Falar", serviceIntent(3, ACTION_TALK)).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (paused) "Retomar" else "Pausar",
                    serviceIntent(4, if (paused) ACTION_RESUME else ACTION_PAUSE)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(null, "Parar", serviceIntent(1, ACTION_STOP)).build()
            )
        if (pendingSensitive != null) {
            builder.addAction(
                Notification.Action.Builder(
                    null, "Confirmar", serviceIntent(5, ACTION_CONFIRM)
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    null, "Cancelar", serviceIntent(6, ACTION_CANCEL)
                ).build()
            )
        }
        return builder.build()
    }

    private fun setRunningPref(on: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_RUNNING, on).apply()
    }

    companion object {
        const val ACTION_STOP = "com.thedrack.jarvismobile.DOT_STOP"
        const val ACTION_PAUSE = "com.thedrack.jarvismobile.DOT_PAUSE"
        const val ACTION_RESUME = "com.thedrack.jarvismobile.DOT_RESUME"
        const val ACTION_TALK = "com.thedrack.jarvismobile.DOT_TALK"
        const val ACTION_CONFIRM = "com.thedrack.jarvismobile.DOT_CONFIRM"
        const val ACTION_CANCEL = "com.thedrack.jarvismobile.DOT_CANCEL"
        const val ACTION_REPEAT = "com.thedrack.jarvismobile.DOT_REPEAT"
        const val EXTRA_TEXT = "text"
        private const val CHANNEL = "dot"
        private const val NOTIF_ID = 18766
        private const val CONFIRM_WINDOW_MS = 30_000L
        private const val PREFS = "jarvis_session"
        private const val KEY_RUNNING = "dot_listening"

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var isPaused: Boolean = false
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

        /** Repetir um comando da tela DOT sem passar pela wake word. */
        fun repeat(context: Context, text: String) {
            val intent = Intent(context, DotService::class.java)
                .setAction(ACTION_REPEAT)
                .putExtra(EXTRA_TEXT, text)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        /** Falar agora (avatar flutuante/notificação), sem wake word. */
        fun talk(context: Context) {
            val intent = Intent(context, DotService::class.java).setAction(ACTION_TALK)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}
