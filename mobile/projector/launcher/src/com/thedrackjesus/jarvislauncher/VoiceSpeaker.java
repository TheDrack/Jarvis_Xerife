package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Fala do Jarvis no projetor: TextToSpeech do sistema, pt-BR com
 * fallback de locale, inicializacao preguicosa (so na primeira
 * fala), fila propria com utteranceId e callbacks alimentando a
 * AgentStateMachine compartilhada.
 *
 * Decisoes de seguranca/convivencia:
 * - STREAM_MUSIC no volume atual do usuario: nunca altera volume,
 *   nunca pede audio focus, nunca faz duck. Duck brigaria com o
 *   pula-anuncios do AdSkipper (que abaixa/restaura o mesmo stream)
 *   e restauracao garantida nao existe se o processo morrer.
 * - Motor ausente/falhando vira estado de erro explicito
 *   (init_state=error, last_error) + log, sem crash e sem travar
 *   botao nenhum: tudo roda numa HandlerThread propria e nenhuma
 *   chamada bloqueia a thread do LanServer.
 * - Log guarda so tamanho/fonte/ids, nunca o texto falado.
 * - Watchdog por utterance: se o callback de fim nunca chegar
 *   (motor travado), o estado volta a idle sozinho.
 */
final class VoiceSpeaker {
    private VoiceSpeaker() {}

    /** Cooldown antes de tentar reinicializar apos falha do motor. */
    private static final long INIT_RETRY_COOLDOWN_MS = 30000L;
    /** Estimativa generosa de duracao por caractere p/ o watchdog. */
    private static final long WATCHDOG_MS_PER_CHAR = 120L;
    private static final long WATCHDOG_BASE_MS = 15000L;
    private static final long WATCHDOG_MAX_MS = 150000L;

    static final AgentStateMachine STATES =
            new AgentStateMachine(System.currentTimeMillis());

    private static final Object LOCK = new Object();
    private static HandlerThread thread;
    private static Handler handler;
    private static TextToSpeech tts;
    private static Context appContext;

    // init_state: not_initialized | initializing | ready | error
    private static volatile String initState = "not_initialized";
    private static volatile String lastError = "";
    private static volatile String engine = "";
    private static volatile String localeTag = "";
    private static volatile long lastInitFailMs;
    private static volatile String currentUtteranceId = "";
    private static volatile long utteranceSeq;

    private static final class Pending {
        final String id;
        final String text;
        final String source;

        Pending(String id, String text, String source) {
            this.id = id;
            this.text = text;
            this.source = source;
        }
    }

    private static final Deque<Pending> QUEUE = new ArrayDeque<Pending>();

    static final class SpeakResult {
        final boolean ok;
        final String utteranceId;
        final String status;   // speaking|queued|queued_pending_init|error
        final String error;    // null se ok
        final int queueDepth;

        SpeakResult(boolean ok, String utteranceId, String status,
                    String error, int queueDepth) {
            this.ok = ok;
            this.utteranceId = utteranceId;
            this.status = status;
            this.error = error;
            this.queueDepth = queueDepth;
        }
    }

    /**
     * Enfileira uma fala ja validada pelo VoiceGuard. Nao bloqueia:
     * se o motor ainda esta inicializando, a fala espera na fila e
     * sai quando ele ficar pronto (ou cai com log se ele falhar).
     * interrupt=true para a fala atual e limpa a fila antes.
     */
    static SpeakResult speak(Context ctx, String cleanText, String source,
                             boolean interrupt) {
        final Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if ("error".equals(initState)
                    && System.currentTimeMillis() - lastInitFailMs
                            < INIT_RETRY_COOLDOWN_MS) {
                return new SpeakResult(false, "", "error",
                        "tts_unavailable", QUEUE.size());
            }
            if (interrupt) {
                QUEUE.clear();
                stopCurrentLocked(app, "interrupt");
            }
            int depth = QUEUE.size()
                    + (currentUtteranceId.isEmpty() ? 0 : 1);
            if (depth >= VoiceGuard.MAX_SPEAK_QUEUE) {
                return new SpeakResult(false, "", "error",
                        "speak_queue_full", depth);
            }
            String id = "jarvis-voice-" + (++utteranceSeq);
            QUEUE.addLast(new Pending(id, cleanText, source));
            State.log(app, "voice_speak queued id=" + id
                    + " len=" + cleanText.length() + " source=" + source
                    + " interrupt=" + interrupt);
            ensureInitLocked(app);
            if ("ready".equals(initState)) {
                pumpLocked(app);
                boolean now = id.equals(currentUtteranceId);
                return new SpeakResult(true, id,
                        now ? "speaking" : "queued", null, QUEUE.size());
            }
            return new SpeakResult(true, id, "queued_pending_init",
                    null, QUEUE.size());
        }
    }

    /** Para a fala atual e limpa a fila. Idempotente. */
    static void stop(Context ctx) {
        synchronized (LOCK) {
            QUEUE.clear();
            stopCurrentLocked(ctx.getApplicationContext(), "stop");
        }
    }

    static boolean isSpeaking() {
        return !currentUtteranceId.isEmpty();
    }

    static int queueDepth() {
        synchronized (LOCK) {
            return QUEUE.size() + (currentUtteranceId.isEmpty() ? 0 : 1);
        }
    }

    /**
     * Status para a API LAN. Nao inicializa o motor (preguicoso):
     * antes da primeira fala, "available" vem da presenca de um
     * servico TTS no aparelho e engine/locale vem vazios.
     */
    static JSONObject statusJson(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        boolean ready = "ready".equals(initState);
        o.put("available", ready || enginePresent(ctx));
        o.put("initialized", !"not_initialized".equals(initState));
        o.put("ready", ready);
        o.put("init_state", initState);
        o.put("engine", engine);
        o.put("locale", localeTag);
        o.put("speaking", isSpeaking());
        o.put("queue_depth", queueDepth());
        o.put("current_utterance_id", currentUtteranceId);
        o.put("last_error", lastError);
        o.put("stream", "music");
        o.put("duck", false);
        return o;
    }

    private static volatile boolean enginePresentCache;
    private static volatile long enginePresentCacheMs;

    /** Ha algum motor TTS instalado? (sem inicializar nada; cache 60s
     *  porque o /status lite e o health check e nao pode pesar) */
    private static boolean enginePresent(Context ctx) {
        long now = System.currentTimeMillis();
        if (now - enginePresentCacheMs < 60000L
                && enginePresentCacheMs > 0) {
            return enginePresentCache;
        }
        boolean present = queryEnginePresent(ctx);
        enginePresentCache = present;
        enginePresentCacheMs = now;
        return present;
    }

    private static boolean queryEnginePresent(Context ctx) {
        try {
            Intent probe = new Intent(
                    "android.intent.action.TTS_SERVICE");
            List<ResolveInfo> found = ctx.getPackageManager()
                    .queryIntentServices(probe,
                            PackageManager.MATCH_DEFAULT_ONLY);
            return found != null && !found.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    // ---- internos: tudo sob LOCK, TTS so na HandlerThread ----

    private static void ensureThreadLocked() {
        if (handler != null) return;
        thread = new HandlerThread("jarvis-tts");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    private static void ensureInitLocked(final Context app) {
        if ("ready".equals(initState)
                || "initializing".equals(initState)) {
            return;
        }
        appContext = app;
        initState = "initializing";
        ensureThreadLocked();
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    TextToSpeech created = new TextToSpeech(app,
                            new TextToSpeech.OnInitListener() {
                                @Override
                                public void onInit(int status) {
                                    onEngineInit(app, status);
                                }
                            });
                    synchronized (LOCK) {
                        tts = created;
                    }
                } catch (Exception e) {
                    onEngineInitFailed(app,
                            "tts_create_" + e.getClass().getSimpleName());
                }
            }
        });
    }

    private static void onEngineInit(final Context app, int status) {
        synchronized (LOCK) {
            if (status != TextToSpeech.SUCCESS || tts == null) {
                onEngineInitFailedLocked(app, "tts_init_status_" + status);
                return;
            }
            try {
                engine = tts.getDefaultEngine() == null
                        ? "" : tts.getDefaultEngine();
                localeTag = pickLocaleLocked();
                tts.setOnUtteranceProgressListener(
                        new UtteranceProgressListener() {
                            @Override
                            public void onStart(String utteranceId) {
                                onUtteranceStart(app, utteranceId);
                            }

                            @Override
                            public void onDone(String utteranceId) {
                                onUtteranceEnd(app, utteranceId, null);
                            }

                            @Override
                            public void onError(String utteranceId) {
                                onUtteranceEnd(app, utteranceId,
                                        "tts_utterance_error");
                            }

                            @Override
                            public void onError(String utteranceId,
                                                int errorCode) {
                                onUtteranceEnd(app, utteranceId,
                                        "tts_utterance_error_" + errorCode);
                            }

                            @Override
                            public void onStop(String utteranceId,
                                               boolean interrupted) {
                                onUtteranceEnd(app, utteranceId, null);
                            }
                        });
                initState = "ready";
                lastError = "";
                State.log(app, "voice_tts ready engine=" + engine
                        + " locale=" + localeTag);
                pumpLocked(app);
            } catch (Exception e) {
                onEngineInitFailedLocked(app,
                        "tts_setup_" + e.getClass().getSimpleName());
            }
        }
    }

    /** pt-BR -> pt -> locale do aparelho -> en-US. */
    private static String pickLocaleLocked() {
        Locale[] candidates = {
                new Locale("pt", "BR"),
                new Locale("pt"),
                Locale.getDefault(),
                Locale.US,
        };
        for (Locale candidate : candidates) {
            if (candidate == null) continue;
            int result = tts.setLanguage(candidate);
            if (result == TextToSpeech.LANG_AVAILABLE
                    || result == TextToSpeech.LANG_COUNTRY_AVAILABLE
                    || result == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE) {
                Locale active = tts.getLanguage();
                return active == null ? candidate.toLanguageTag()
                        : active.toLanguageTag();
            }
        }
        // Nenhum locale aceito: fala com o padrao do motor mesmo
        // assim (melhor que mudo), mas registra o fato.
        lastError = "tts_locale_fallback_engine_default";
        Locale active = tts.getLanguage();
        return active == null ? "" : active.toLanguageTag();
    }

    private static void onEngineInitFailed(Context app, String error) {
        synchronized (LOCK) {
            onEngineInitFailedLocked(app, error);
        }
    }

    private static void onEngineInitFailedLocked(Context app,
                                                 String error) {
        initState = "error";
        lastError = error;
        lastInitFailMs = System.currentTimeMillis();
        int dropped = QUEUE.size();
        QUEUE.clear();
        currentUtteranceId = "";
        if (tts != null) {
            try {
                tts.shutdown();
            } catch (Exception ignored) {
            }
            tts = null;
        }
        STATES.forceIdle("tts_error", System.currentTimeMillis());
        State.log(app, "voice_tts error=" + error
                + " dropped_queued=" + dropped);
    }

    /** Despacha a proxima fala da fila se nada esta falando. */
    private static void pumpLocked(final Context app) {
        if (!"ready".equals(initState) || tts == null) return;
        if (!currentUtteranceId.isEmpty()) return;
        final Pending next = QUEUE.pollFirst();
        if (next == null) {
            if (STATES.current(System.currentTimeMillis())
                    == AgentState.SPEAKING) {
                STATES.transition(AgentState.IDLE, "tts_queue_empty");
            }
            return;
        }
        currentUtteranceId = next.id;
        ensureThreadLocked();
        handler.post(new Runnable() {
            @Override
            public void run() {
                int result;
                synchronized (LOCK) {
                    if (tts == null || !next.id.equals(currentUtteranceId)) {
                        return; // parado/interrompido antes de sair
                    }
                    Bundle params = new Bundle();
                    params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM,
                            AudioManager.STREAM_MUSIC);
                    // Sem KEY_PARAM_VOLUME: volume atual do usuario.
                    try {
                        result = tts.speak(next.text,
                                TextToSpeech.QUEUE_ADD, params, next.id);
                    } catch (Exception e) {
                        result = TextToSpeech.ERROR;
                    }
                }
                if (result != TextToSpeech.SUCCESS) {
                    onUtteranceEnd(app, next.id,
                            "tts_speak_rejected_" + result);
                } else {
                    armWatchdog(app, next);
                }
            }
        });
    }

    private static void armWatchdog(final Context app,
                                    final Pending pending) {
        long timeout = Math.min(WATCHDOG_MAX_MS, WATCHDOG_BASE_MS
                + pending.text.length() * WATCHDOG_MS_PER_CHAR);
        ensureThreadLocked();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (LOCK) {
                    if (!pending.id.equals(currentUtteranceId)) return;
                    State.log(app, "voice_tts watchdog id=" + pending.id);
                    lastError = "tts_watchdog_timeout";
                    currentUtteranceId = "";
                    if (tts != null) {
                        try {
                            tts.stop();
                        } catch (Exception ignored) {
                        }
                    }
                    pumpLocked(app);
                    if (QUEUE.isEmpty()) {
                        STATES.forceIdle("tts_watchdog",
                                System.currentTimeMillis());
                    }
                }
            }
        }, timeout);
    }

    private static void onUtteranceStart(Context app, String utteranceId) {
        synchronized (LOCK) {
            if (!utteranceId.equals(currentUtteranceId)) return;
            // speaking e dono do TTS: entra de qualquer estado que
            // nao seja ele mesmo, forcando via idle se preciso
            // (ex.: executing -> speaking ja e valido; listening ->
            // speaking idem; o unico caminho torto e TTL expirado).
            if (!STATES.transition(AgentState.SPEAKING, "tts_start")) {
                STATES.forceIdle("tts_start_reset",
                        System.currentTimeMillis());
                STATES.transition(AgentState.SPEAKING, "tts_start");
            }
            State.log(app, "voice_tts start id=" + utteranceId);
        }
    }

    private static void onUtteranceEnd(Context app, String utteranceId,
                                       String error) {
        synchronized (LOCK) {
            if (!utteranceId.equals(currentUtteranceId)) return;
            currentUtteranceId = "";
            if (error != null) {
                lastError = error;
                State.log(app, "voice_tts utterance_error id="
                        + utteranceId + " error=" + error);
            }
            if (!QUEUE.isEmpty()) {
                pumpLocked(app); // segue falando, estado fica speaking
                if (currentUtteranceId.isEmpty()
                        && STATES.current(System.currentTimeMillis())
                                == AgentState.SPEAKING) {
                    // Fila nao despachou (motor caiu): nao trava.
                    STATES.transition(AgentState.IDLE, "tts_queue_stalled");
                }
            } else if (STATES.current(System.currentTimeMillis())
                    == AgentState.SPEAKING) {
                STATES.transition(AgentState.IDLE,
                        error == null ? "tts_done" : "tts_error");
            }
        }
    }

    private static void stopCurrentLocked(Context app, String why) {
        boolean wasSpeaking = !currentUtteranceId.isEmpty();
        currentUtteranceId = "";
        if (tts != null && "ready".equals(initState)) {
            ensureThreadLocked();
            final TextToSpeech engineRef = tts;
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        engineRef.stop();
                    } catch (Exception ignored) {
                    }
                }
            });
        }
        if (wasSpeaking) {
            STATES.forceIdle("tts_" + why, System.currentTimeMillis());
            State.log(app, "voice_tts stopped why=" + why);
        }
    }
}
