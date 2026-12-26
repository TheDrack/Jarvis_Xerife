package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import org.json.JSONObject;

/**
 * Fala do Jarvis (v4.75): o HY320 nao tem motor TTS, entao quem
 * sintetiza e o Remote no celular e o projetor reproduz o WAV.
 * Decisao do Comandante (26/12/2026, corrigida no mesmo dia):
 * roteamento EXCLUSIVO, um aparelho por vez. Celular disponivel
 * p/ falar (tela aberta) = so ele fala; tela fechada, o projetor
 * reproduz o audio sintetizado. Nunca os dois ao mesmo tempo.
 *
 * Fluxo: voice_speak enfileira texto (SynthQueue) declarando a
 * rota planejada pela presenca do Remote; o Remote busca em
 * GET /voice/queue e sintetiza; na rota phone toca so no celular,
 * na rota projector posta o WAV em POST /voice/audio e
 * aqui o AudioTrack toca no STREAM_MUSIC, no volume atual, sem
 * duck e sem pedir audio focus (nunca pausa o video; duck
 * brigaria com o pula-anuncios do AdSkipper). Sem presenca fresca
 * do Remote, voice_speak devolve erro honesto (no_remote /
 * tts_unavailable) em vez de fingir que falou.
 *
 * speaking (AgentStateMachine) cobre a saida ativa, seja qual for:
 * AudioTrack tocando (rota projector) ou utterance entregue ao
 * Remote na rota phone aguardando /voice/done. voice_stop limpa
 * as filas, para o projetor e incrementa stop_seq: e o sinal p/
 * o Remote parar a fala no celular (ele observa stop_seq nas
 * respostas de presenca/fila/status). Log guarda so
 * ids/tamanhos/rota, nunca o texto falado.
 */
final class VoiceSpeaker {
    private VoiceSpeaker() {}

    static final AgentStateMachine STATES =
            new AgentStateMachine(System.currentTimeMillis());

    private static final Object LOCK = new Object();
    private static final VoiceRoute.SynthQueue SYNTH =
            new VoiceRoute.SynthQueue();
    private static final VoiceRoute.AudioQueue AUDIO =
            new VoiceRoute.AudioQueue();
    /** Sufixo por boot: seq nao colide com dedup do Remote pos-restart. */
    private static final String BOOT_TAG =
            Long.toString(System.currentTimeMillis() / 1000L, 36);
    private static long utteranceSeq;
    private static volatile VoiceRoute.Presence presence;
    private static volatile String lastAudioError = "";
    private static volatile long lastPlayedAtMs;
    private static volatile String lastPlayedId = "";
    /** Utterance na rota phone entregue ao Remote, sem done ainda. */
    private static volatile String remoteSpeakingId = "";
    /** Incrementa a cada stop/interrupt: sinal p/ o Remote calar. */
    private static volatile long stopSeq;

    // Reproducao: uma thread so, espera/notifica em LOCK.
    private static Thread playThread;
    private static AudioTrack currentTrack;
    private static long playGeneration; // stop/interrupt invalida o atual
    private static Context appContext;

    static final class SpeakResult {
        final boolean ok;
        final String utteranceId;
        final String status;   // queued|error
        final String error;    // null se ok
        final String route;    // phone|projector|none (planejada)
        final int queueDepth;

        SpeakResult(boolean ok, String utteranceId, String status,
                    String error, String route, int queueDepth) {
            this.ok = ok;
            this.utteranceId = utteranceId;
            this.status = status;
            this.error = error;
            this.route = route;
            this.queueDepth = queueDepth;
        }
    }

    static final class AudioResult {
        final boolean ok;
        final boolean queued;
        final boolean duplicate;
        final String error;    // null se ok
        final int queueDepth;

        AudioResult(boolean ok, boolean queued, boolean duplicate,
                    String error, int queueDepth) {
            this.ok = ok;
            this.queued = queued;
            this.duplicate = duplicate;
            this.error = error;
            this.queueDepth = queueDepth;
        }
    }

    /**
     * Enfileira uma fala ja validada pelo VoiceGuard p/ o Remote
     * sintetizar. Nao bloqueia e nao finge: sem Remote presente
     * (ou sem TTS pronto nele) devolve erro honesto na hora.
     * interrupt=true para a reproducao e limpa as filas antes.
     */
    static SpeakResult speak(Context ctx, String cleanText, String source,
                             boolean interrupt) {
        final Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        VoiceRoute.Presence p = presence;
        String route = VoiceRoute.planRoute(p, now);
        if (route == null) {
            String error = VoiceRoute.routeError(p, now);
            SYNTH.noteError(error);
            SYNTH.noteRoute(VoiceRoute.ROUTE_NONE);
            State.log(app, "voice_speak rejected error=" + error
                    + " len=" + cleanText.length() + " source=" + source);
            return new SpeakResult(false, "", "error", error,
                    VoiceRoute.ROUTE_NONE, queueDepth());
        }
        synchronized (LOCK) {
            if (interrupt) {
                clearAllLocked(app, "interrupt");
            }
            if (SYNTH.depth() >= VoiceGuard.MAX_SPEAK_QUEUE) {
                return new SpeakResult(false, "", "error",
                        "speak_queue_full", route, queueDepth());
            }
            String id = "jarvis-voice-" + BOOT_TAG + "-"
                    + (++utteranceSeq);
            boolean added = SYNTH.enqueue(new VoiceRoute.SynthQueue.Entry(
                    id, cleanText, route, source, now),
                    VoiceGuard.MAX_SPEAK_QUEUE);
            if (!added) { // corrida improvavel; nao finge sucesso
                return new SpeakResult(false, "", "error",
                        "speak_queue_full", route, queueDepth());
            }
            SYNTH.noteRoute(route);
            State.log(app, "voice_speak queued id=" + id
                    + " len=" + cleanText.length() + " source=" + source
                    + " route=" + route + " interrupt=" + interrupt);
            return new SpeakResult(true, id, "queued", null, route,
                    queueDepth());
        }
    }

    /** Para a reproducao atual e limpa as duas filas. Idempotente. */
    static void stop(Context ctx) {
        synchronized (LOCK) {
            clearAllLocked(ctx.getApplicationContext(), "stop");
        }
    }

    /** Sob LOCK: limpa filas, derruba o track e volta a idle. */
    private static void clearAllLocked(Context app, String why) {
        int synthDropped = SYNTH.clear();
        int audioDropped = AUDIO.clearAll();
        remoteSpeakingId = "";
        stopSeq++;
        playGeneration++;
        AudioTrack track = currentTrack;
        currentTrack = null;
        if (track != null) {
            // pause+flush destrava o write bloqueante da thread de
            // reproducao; ela ve a geracao nova e sai sem tocar.
            try { track.pause(); } catch (Exception ignored) {}
            try { track.flush(); } catch (Exception ignored) {}
            try { track.stop(); } catch (Exception ignored) {}
            try { track.release(); } catch (Exception ignored) {}
        }
        if (STATES.current(System.currentTimeMillis())
                == AgentState.SPEAKING) {
            STATES.forceIdle("voice_" + why, System.currentTimeMillis());
        }
        if (synthDropped + audioDropped > 0 || track != null) {
            State.log(app, "voice stopped why=" + why
                    + " synth_dropped=" + synthDropped
                    + " audio_dropped=" + audioDropped);
        }
        LOCK.notifyAll();
    }

    /** Saida ativa falando: projetor tocando ou celular na rota phone. */
    static boolean isSpeaking() {
        return AUDIO.isPlaying() || !remoteSpeakingId.isEmpty();
    }

    static long stopSeq() {
        return stopSeq;
    }

    /** Utterances em voo: esperando sintese + audio na fila/tocando. */
    static int queueDepth() {
        return SYNTH.depth() + AUDIO.depth();
    }

    // ---- presenca / fila de sintese / done (rotas /voice/*) ----

    static VoiceRoute.Presence updatePresence(Context ctx,
            boolean screenOn, boolean foreground, boolean ttsReady,
            String remoteVersion) {
        VoiceRoute.Presence p = new VoiceRoute.Presence(screenOn,
                foreground, ttsReady,
                VoiceRoute.sanitizeVersion(remoteVersion),
                System.currentTimeMillis());
        boolean wasFresh = presence != null
                && presence.fresh(p.atMs);
        presence = p;
        if (!wasFresh) {
            State.log(ctx.getApplicationContext(),
                    "voice_presence remote screen_on=" + screenOn
                            + " foreground=" + foreground
                            + " tts_ready=" + ttsReady
                            + " version=" + p.remoteVersion);
        }
        return p;
    }

    static VoiceRoute.Presence presence() {
        return presence;
    }

    /** Proxima utterance p/ o Remote sintetizar; null = fila vazia. */
    static VoiceRoute.SynthQueue.Entry pollSynthQueue() {
        VoiceRoute.SynthQueue.Entry entry =
                SYNTH.poll(System.currentTimeMillis());
        reconcileRemoteSpeaking();
        if (entry != null
                && VoiceRoute.ROUTE_PHONE.equals(entry.routeHint)) {
            // Rota phone: quem fala e o celular; speaking reflete a
            // saida ativa ate o /voice/done (ou expiracao/stop).
            remoteSpeakingId = entry.id;
            enterSpeaking("voice_remote_start");
        }
        return entry;
    }

    /**
     * Se a utterance phone expirou sem done, speaking nao pode
     * ficar travado: reconcilia com a fila de sintese.
     */
    private static void reconcileRemoteSpeaking() {
        String id = remoteSpeakingId;
        if (id.isEmpty() || SYNTH.contains(id)) return;
        remoteSpeakingId = "";
        if (!AUDIO.isPlaying() && STATES.current(
                System.currentTimeMillis()) == AgentState.SPEAKING) {
            STATES.transition(AgentState.IDLE, "voice_remote_expired");
        }
    }

    /** Confirmacao do Remote; true se o id era conhecido. */
    static boolean synthDone(Context ctx, String utteranceId,
                             String route, boolean ok, String error) {
        boolean known = SYNTH.done(utteranceId, route, ok, error);
        if (utteranceId.equals(remoteSpeakingId)) {
            remoteSpeakingId = "";
            if (!AUDIO.isPlaying() && AUDIO.queuedCount() == 0
                    && STATES.current(System.currentTimeMillis())
                            == AgentState.SPEAKING) {
                STATES.transition(AgentState.IDLE, "voice_remote_done");
            }
        }
        State.log(ctx.getApplicationContext(), "voice_done id="
                + utteranceId + " route=" + route + " ok=" + ok
                + " known=" + known
                + (ok ? "" : " error=" + VoiceRoute.sanitizeErrorLabel(
                        error, "remote_synth_error")));
        return known;
    }

    /**
     * WAV sintetizado pelo Remote p/ tocar no projetor. Parse e
     * limites ja validados pelo chamador (LanServer); aqui entra
     * na fila unica com dedup por utteranceId e delay da chegada.
     */
    static AudioResult enqueueAudio(Context ctx, String utteranceId,
            byte[] wavBytes, VoiceRoute.Wav wav, int delayMs,
            String route) {
        final Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        VoiceRoute.AudioQueue.Enqueue result;
        synchronized (LOCK) {
            appContext = app;
            result = AUDIO.enqueue(new VoiceRoute.AudioQueue.Item(
                    utteranceId, wavBytes, wav, delayMs, route, now),
                    VoiceGuard.MAX_SPEAK_QUEUE);
            if (result == VoiceRoute.AudioQueue.Enqueue.QUEUED) {
                ensurePlayThreadLocked();
                LOCK.notifyAll();
            }
        }
        State.log(app, "voice_audio id=" + utteranceId
                + " bytes=" + wavBytes.length
                + " rate=" + wav.sampleRate
                + " duration_ms=" + wav.durationMs
                + " delay_ms=" + delayMs + " route=" + route
                + " result=" + result.name().toLowerCase(
                        java.util.Locale.ROOT));
        if (result == VoiceRoute.AudioQueue.Enqueue.FULL) {
            return new AudioResult(false, false, false,
                    "audio_queue_full", queueDepth());
        }
        boolean duplicate =
                result == VoiceRoute.AudioQueue.Enqueue.DUPLICATE;
        return new AudioResult(true, !duplicate, duplicate, null,
                queueDepth());
    }

    // ---- status ----

    static JSONObject presenceJson(long nowMs) throws Exception {
        JSONObject o = new JSONObject();
        VoiceRoute.Presence p = presence;
        o.put("present", p != null);
        o.put("fresh", p != null && p.fresh(nowMs));
        o.put("age_ms", p == null ? -1L : p.ageMs(nowMs));
        o.put("screen_on", p != null && p.screenOn);
        o.put("foreground", p != null && p.foreground);
        o.put("tts_ready", p != null && p.ttsReady);
        o.put("remote_version", p == null ? "" : p.remoteVersion);
        String planned = VoiceRoute.planRoute(p, nowMs);
        o.put("route_if_speak_now",
                planned == null ? VoiceRoute.ROUTE_NONE : planned);
        return o;
    }

    /**
     * Status de voz p/ a API LAN. Sem TTS local: "available" e o
     * Remote presente com TTS pronto (quem sintetiza e ele).
     */
    static JSONObject statusJson(Context ctx) throws Exception {
        long now = System.currentTimeMillis();
        SYNTH.sweep(now); // expiracao tambem fora do poll
        reconcileRemoteSpeaking();
        VoiceRoute.Presence p = presence;
        String planned = VoiceRoute.planRoute(p, now);
        JSONObject o = new JSONObject();
        o.put("available", planned != null);
        o.put("synthesizer", "remote");
        o.put("local_tts", false);
        o.put("route_if_speak_now",
                planned == null ? VoiceRoute.ROUTE_NONE : planned);
        o.put("last_route", SYNTH.lastRoute());
        o.put("speaking", isSpeaking());
        o.put("speaking_route", AUDIO.isPlaying()
                ? VoiceRoute.ROUTE_PROJECTOR
                : (!remoteSpeakingId.isEmpty()
                        ? VoiceRoute.ROUTE_PHONE
                        : VoiceRoute.ROUTE_NONE));
        o.put("stop_seq", stopSeq);
        o.put("playing_utterance_id", AUDIO.playingId());
        o.put("remote_speaking_utterance_id", remoteSpeakingId);
        o.put("queue_depth", queueDepth());
        o.put("synth_pending", SYNTH.pendingCount());
        o.put("synth_delivered", SYNTH.deliveredCount());
        o.put("audio_queued", AUDIO.queuedCount());
        o.put("synth_done_count", SYNTH.doneCount());
        o.put("synth_expired_count", SYNTH.expiredCount());
        o.put("last_played_utterance_id", lastPlayedId);
        o.put("last_played_at_ms", lastPlayedAtMs);
        String error = SYNTH.lastError();
        o.put("last_error", error.isEmpty() ? lastAudioError : error);
        o.put("presence", presenceJson(now));
        o.put("stream", "music");
        o.put("duck", false);
        o.put("audio_focus", false);
        return o;
    }

    // ---- thread de reproducao ----

    private static void ensurePlayThreadLocked() {
        if (playThread != null && playThread.isAlive()) return;
        playThread = new Thread(new Runnable() {
            @Override
            public void run() {
                playLoop();
            }
        }, "jarvis-voice-play");
        playThread.setDaemon(true);
        playThread.start();
    }

    private static void playLoop() {
        while (true) {
            VoiceRoute.AudioQueue.Item item;
            long generation;
            synchronized (LOCK) {
                while (true) {
                    VoiceRoute.AudioQueue.Item head = AUDIO.peek();
                    if (head == null) {
                        if (STATES.current(System.currentTimeMillis())
                                == AgentState.SPEAKING) {
                            STATES.transition(AgentState.IDLE,
                                    "voice_queue_empty");
                        }
                        try {
                            LOCK.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                        continue;
                    }
                    long waitMs = head.notBeforeMs
                            - System.currentTimeMillis();
                    if (waitMs > 0) {
                        // Silencio do delay nao e speaking.
                        if (!AUDIO.isPlaying() && STATES.current(
                                System.currentTimeMillis())
                                == AgentState.SPEAKING) {
                            STATES.transition(AgentState.IDLE,
                                    "voice_delay_wait");
                        }
                        try {
                            LOCK.wait(waitMs);
                        } catch (InterruptedException e) {
                            return;
                        }
                        continue; // reavalia: stop pode ter limpado
                    }
                    item = AUDIO.takeForPlay();
                    if (item == null) continue;
                    generation = playGeneration;
                    break;
                }
            }
            playItem(item, generation);
            synchronized (LOCK) {
                AUDIO.finishPlaying(item.id);
                if (generation == playGeneration) {
                    lastPlayedId = item.id;
                    lastPlayedAtMs = System.currentTimeMillis();
                }
                LOCK.notifyAll();
            }
        }
    }

    /** Toca um WAV inteiro (ou ate stop/interrupt). Sem focus/duck. */
    private static void playItem(VoiceRoute.AudioQueue.Item item,
                                 long generation) {
        Context app = appContext;
        AudioTrack track = null;
        try {
            int minBuffer = AudioTrack.getMinBufferSize(
                    item.wav.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) {
                throw new IllegalStateException(
                        "min_buffer_" + minBuffer);
            }
            int bufferSize = Math.max(minBuffer, 32768);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(item.wav.sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            track = new AudioTrack(attrs, format, bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException(
                        "track_state_" + track.getState());
            }
            synchronized (LOCK) {
                if (generation != playGeneration) return; // parado antes
                currentTrack = track;
            }
            enterSpeaking("voice_audio_start");
            track.play(); // volume atual do STREAM_MUSIC, sem mexer
            int offset = item.wav.dataOffset;
            int end = offset + item.wav.dataLength;
            while (offset < end) {
                synchronized (LOCK) {
                    if (generation != playGeneration) return;
                }
                int chunk = Math.min(16384, end - offset);
                int written = track.write(item.wavBytes, offset, chunk);
                if (written < 0) {
                    throw new IllegalStateException(
                            "write_" + written);
                }
                if (written == 0) {
                    // pause/flush do stop ou underrun: reavalia geracao
                    synchronized (LOCK) {
                        if (generation != playGeneration) return;
                    }
                    Thread.sleep(10L);
                    continue;
                }
                offset += written;
            }
            // Espera o hardware drenar (write != tocado), com teto.
            long deadline = System.currentTimeMillis()
                    + item.wav.durationMs + 5000L;
            while (System.currentTimeMillis() < deadline) {
                synchronized (LOCK) {
                    if (generation != playGeneration) return;
                }
                if (track.getPlaybackHeadPosition() >= item.wav.frames) {
                    break;
                }
                Thread.sleep(40L);
            }
            if (app != null) {
                State.log(app, "voice_audio played id=" + item.id
                        + " duration_ms=" + item.wav.durationMs
                        + " route=" + item.route);
            }
        } catch (Exception e) {
            synchronized (LOCK) {
                if (generation == playGeneration) {
                    lastAudioError = "audio_play_"
                            + e.getClass().getSimpleName()
                                    .toLowerCase(java.util.Locale.ROOT);
                    if (app != null) {
                        State.log(app, "voice_audio play_error id="
                                + item.id + " error=" + lastAudioError
                                + " detail=" + e.getMessage());
                    }
                }
            }
        } finally {
            synchronized (LOCK) {
                if (currentTrack == track) currentTrack = null;
            }
            if (track != null) {
                try { track.pause(); } catch (Exception ignored) {}
                try { track.flush(); } catch (Exception ignored) {}
                try { track.stop(); } catch (Exception ignored) {}
                try { track.release(); } catch (Exception ignored) {}
            }
        }
    }

    private static void enterSpeaking(String why) {
        if (!STATES.transition(AgentState.SPEAKING, why)) {
            STATES.forceIdle(why + "_reset",
                    System.currentTimeMillis());
            STATES.transition(AgentState.SPEAKING, why);
        }
    }
}
