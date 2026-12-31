package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.AudioManager;

import org.json.JSONObject;

/**
 * Abertura automatica de playlist/video do YouTube, sem toque manual.
 *
 * Caso real (22/12/2026): atalho "Musicas boas" com o YouTube no
 * perfil Kids abriu tela preta por 2+ min. O Comandante ordenou
 * automatizar. Fluxo:
 * 1) Dispatch do deep link recriando a tela (CLEAR_TASK).
 * 2) Monitor leve (captura consentida + audio) por tentativa:
 *    tocando = pronto; pagina parada = OK uma vez; tela preta
 *    persistente ou perfil Kids = recuperacao.
 * 3) Recuperacao (max. 2 ciclos, sem loop): force-stop do YouTube
 *    pela reserva ADB loopback, reabre o app, se cair no Kids executa
 *    a receita de troca de perfil provada ao vivo em 22/12/2026
 *    (LEFT LEFT UP UP UP abre "Quem esta assistindo?", RIGHT RIGHT
 *    foca o perfil adulto seguinte ao Kids, OK), confere pelo frame
 *    que saiu do Kids e reabre o link.
 * 4) Status honesto em linguagem leiga no /status
 *    (youtube_auto_state/message), que o Remote mostra ao usuario.
 *
 * Sem captura ativa, o monitor usa so o sinal de audio e o timeout:
 * ainda recupera tela travada, mas nao enxerga Kids/pagina parada.
 * A URL fica so em memoria/prefs privadas do launcher; nunca em log.
 *
 * ObservationRef (anti-TOCTOU): a decisao de apertar OK e a receita de
 * troca de perfil sao planejadas sobre um frame; antes de enviar a
 * tecla, o frame e reconferido (id + hash). Mudou = reobservar, nao
 * agir sobre a tela antiga. Sem captura, degrada com registro no log
 * e segue pelo audio/timeout — nunca trava botao esperando frame.
 */
final class YoutubeAutoOpen {
    private static final String YT = "com.google.android.youtube.tv";
    private static final String PREFS = "jarvis_youtube_auto";

    static volatile String state = "idle";
    // idle|abrindo|trocando_perfil|tocando|erro
    static volatile String message = "";
    static volatile long stateTs;
    private static volatile boolean running;
    private static volatile String pendingUrl = "";
    private static volatile String pendingLabel = "";

    private YoutubeAutoOpen() {}

    private static void setState(Context ctx, String s, String msg) {
        state = s;
        message = msg;
        stateTs = System.currentTimeMillis();
        State.log(ctx, "youtube_auto " + s);
    }

    /** Chamado pelo LanServer ao despachar playlist/link do YouTube. */
    static synchronized void start(Context ctx, String url, String label) {
        pendingUrl = url;
        pendingLabel = label == null ? "YouTube" : label;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("last_url", url)
                .putString("last_label", pendingLabel).apply();
        setState(ctx, "abrindo", "Abrindo " + pendingLabel + "…");
        if (running) return;
        running = true;
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { monitor(app); }
        }, "jarvis-youtube-auto");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Comando de perfil por voz (31/12/2026): abre o YouTube e,
     * no modo adult, executa a receita provada de sair do Kids
     * (LEFT LEFT UP UP UP, RIGHT RIGHT OK) so com frame Kids
     * confirmado ou, sem captura, declarando a degradacao no log
     * e no estado. kids/picker abrem "Quem esta assistindo?" sem
     * fingir escolha feita. Assincrono; estado em youtube_auto_*.
     */
    static boolean switchProfile(Context ctx, final String mode) {
        final Context app = ctx.getApplicationContext();
        Intent launch = app.getPackageManager()
                .getLeanbackLaunchIntentForPackage(YT);
        if (launch == null) {
            launch = app.getPackageManager()
                    .getLaunchIntentForPackage(YT);
        }
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(launch);
        setState(app, "trocando_perfil",
                "adult".equals(mode)
                        ? "Saindo do Kids pro seu perfil…"
                        : "Abrindo quem está assistindo…");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(5000L);
                    if ("adult".equals(mode)
                            && CaptureManager.isActive()
                            && !isKidsFrame()) {
                        setState(app, "tocando",
                                "Já estava fora do perfil Kids.");
                        State.log(app, "youtube_auto profile_adult"
                                + " already_adult=true");
                        return;
                    }
                    if ("adult".equals(mode)
                            && !CaptureManager.isActive()) {
                        State.log(app, "youtube_auto"
                                + " observation_degraded"
                                + " reason=capture_unavailable"
                                + " action=profile_adult_recipe");
                    }
                    int[] toPicker = {21, 21, 19, 19, 19};
                    for (int code : toPicker) {
                        key(app, code);
                        Thread.sleep(500L);
                    }
                    Thread.sleep(1500L);
                    if ("adult".equals(mode)) {
                        int[] toAdult = {22, 22, 23};
                        for (int code : toAdult) {
                            key(app, code);
                            Thread.sleep(500L);
                        }
                        Thread.sleep(3000L);
                        boolean stillKids = CaptureManager.isActive()
                                && isKidsFrame();
                        setState(app, stillKids ? "erro" : "tocando",
                                stillKids
                                        ? "Ainda está no Kids; confere "
                                                + "na tela."
                                        : "Perfil trocado.");
                        State.log(app, "youtube_auto profile_adult"
                                + " still_kids=" + stillKids);
                    } else {
                        setState(app, "tocando",
                                "Quem está assistindo aberto; "
                                        + "escolhe o perfil na tela.");
                        State.log(app, "youtube_auto profile_picker"
                                + " mode=" + mode);
                    }
                } catch (Exception e) {
                    setState(app, "erro",
                            "Não consegui trocar de perfil ("
                                    + e.getClass().getSimpleName()
                                    + ").");
                }
            }
        }, "jarvis-youtube-profile");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static JSONObject statusJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("youtube_auto_state", state);
        o.put("youtube_auto_message", message);
        o.put("youtube_auto_ts", stateTs);
        return o;
    }

    private static void monitor(Context ctx) {
        try {
            for (int cycle = 0; cycle < YoutubeAutoLogic.MAX_CYCLES;
                 cycle++) {
                int result = watchAttempt(ctx, cycle);
                if (result == YoutubeAutoLogic.DONE_PLAYING) {
                    setState(ctx, "tocando",
                            pendingLabel + " tocando ✓");
                    return;
                }
                if (result == YoutubeAutoLogic.FAIL) break;
                // RECOVER
                if (!recover(ctx)) break;
                dispatch(ctx, pendingUrl);
                setState(ctx, "abrindo",
                        "Abrindo " + pendingLabel + "…");
            }
            setState(ctx, "erro",
                    "Não consegui abrir sozinho. Abra o YouTube no "
                            + "projetor e toque no atalho de novo.");
        } catch (Exception e) {
            setState(ctx, "erro",
                    "Não consegui abrir sozinho ("
                            + e.getClass().getSimpleName() + ").");
        } finally {
            running = false;
        }
    }

    private static int watchAttempt(Context ctx, int cycle)
            throws Exception {
        long start = System.currentTimeMillis();
        long staticSince = 0L;
        boolean okPressed = false;
        boolean degradedLogged = false;
        int[] prevSample = null;
        while (true) {
            Thread.sleep(1000L);
            long elapsed = System.currentTimeMillis() - start;
            boolean playing = audioPlaying(ctx);
            double black = 0.0, kids = 0.0, motion = 0.0;
            boolean haveFrame = CaptureManager.isActive();
            if (!haveFrame && !degradedLogged) {
                degradedLogged = true;
                State.log(ctx, "youtube_auto observation_degraded"
                        + " reason=capture_unavailable cycle=" + cycle);
            }
            if (haveFrame) {
                Bitmap frame = CaptureManager.latestBitmapCopy();
                if (frame != null) {
                    try {
                        int[] sample = sample(frame, 0, frame.getWidth());
                        int[] sidebar = sample(frame, 0,
                                Math.max(8, frame.getWidth() / 14));
                        black = YoutubeAutoLogic.blackRatio(sample);
                        kids = YoutubeAutoLogic.kidsPurpleRatio(sidebar);
                        motion = YoutubeAutoLogic.motionRatio(
                                prevSample, sample);
                        prevSample = sample;
                    } finally {
                        frame.recycle();
                    }
                }
            }
            boolean content = !haveFrame
                    || black < YoutubeAutoLogic.BLACK_RATIO;
            if (content && motion <= YoutubeAutoLogic.MOTION_RATIO) {
                if (staticSince == 0L) {
                    staticSince = System.currentTimeMillis();
                }
            } else {
                staticSince = 0L;
            }
            long staticMs = staticSince == 0L ? 0L
                    : System.currentTimeMillis() - staticSince;
            int decision = YoutubeAutoLogic.decide(playing, black, kids,
                    motion, elapsed, haveFrame ? staticMs : 0L,
                    cycle, okPressed);
            if (decision == YoutubeAutoLogic.PRESS_OK) {
                // Anti-TOCTOU: o OK foi planejado sobre a pagina
                // parada deste frame. Reconferir o frame (id + hash)
                // antes da tecla; se a tela mudou (ex.: comecou a
                // tocar), reobservar em vez de apertar OK no video.
                ObservationRef planned = CaptureManager.observationRef(
                        "youtube-auto-press-ok", "key_ok");
                if (planned != null) {
                    Thread.sleep(350L);
                    ObservationRef current = CaptureManager
                            .observationRef("youtube-auto-press-ok",
                                    "key_ok");
                    if (current != null
                            && !ObservationRef.stillValid(planned, current)) {
                        State.log(ctx, "youtube_auto observation_changed"
                                + " action=press_ok reobserve"
                                + " before=" + planned.shortHash()
                                + " after=" + current.shortHash());
                        staticSince = 0L;
                        prevSample = null;
                        continue;
                    }
                    if (current == null) {
                        State.log(ctx, "youtube_auto observation_degraded"
                                + " reason=capture_lost action=press_ok");
                    }
                }
                okPressed = true;
                key(ctx, 23);
                if (planned != null) {
                    ObservationRef after = CaptureManager.observationRef(
                            "youtube-auto-press-ok-after", "key_ok");
                    State.log(ctx, "youtube_auto press_ok"
                            + " before=" + planned.shortHash()
                            + " after=" + (after == null ? "none"
                                    : after.shortHash()));
                }
                staticSince = 0L;
                continue;
            }
            if (decision != YoutubeAutoLogic.WAIT) return decision;
        }
    }

    /** Force-stop + reabre + troca de perfil se cair no Kids. */
    private static boolean recover(Context ctx) throws Exception {
        setState(ctx, "trocando_perfil",
                "O YouTube travou ou está no perfil Kids. "
                        + "Trocando de perfil…");
        InputHelperBootstrap.adbReserve(ctx, "am force-stop " + YT);
        Thread.sleep(1500L);
        Intent launch = ctx.getPackageManager()
                .getLeanbackLaunchIntentForPackage(YT);
        if (launch == null) {
            launch = ctx.getPackageManager()
                    .getLaunchIntentForPackage(YT);
        }
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        ctx.startActivity(launch);
        Thread.sleep(7000L);
        if (!CaptureManager.isActive()) {
            // Sem captura nao da para enxergar o Kids: degrada com
            // registro e segue (comportamento anterior), sem travar.
            State.log(ctx, "youtube_auto observation_degraded"
                    + " reason=capture_unavailable"
                    + " action=profile_switch_check");
            return true;
        }
        if (!isKidsFrame()) return true;
        // Anti-TOCTOU: a receita de troca foi planejada sobre o frame
        // Kids. Reconferir (id + hash) antes das teclas; se mudou,
        // reobservar: saiu do Kids = nada a trocar; continua Kids =
        // novo plano sobre o frame atual.
        ObservationRef planned = CaptureManager.observationRef(
                "youtube-auto-profile-switch", "key_sequence");
        if (planned != null) {
            Thread.sleep(350L);
            ObservationRef current = CaptureManager.observationRef(
                    "youtube-auto-profile-switch", "key_sequence");
            if (current != null
                    && !ObservationRef.stillValid(planned, current)) {
                State.log(ctx, "youtube_auto observation_changed"
                        + " action=profile_switch reobserve"
                        + " before=" + planned.shortHash()
                        + " after=" + current.shortHash());
                if (!isKidsFrame()) return true;
            }
        }
        // Receita provada ao vivo em 22/12/2026 no HY320.
        int[] toPicker = {21, 21, 19, 19, 19}; // LEFT LEFT UP UP UP
        for (int code : toPicker) {
            key(ctx, code);
            Thread.sleep(500L);
        }
        Thread.sleep(1500L);
        int[] toAdult = {22, 22, 23}; // RIGHT RIGHT OK
        for (int code : toAdult) {
            key(ctx, code);
            Thread.sleep(500L);
        }
        Thread.sleep(7000L);
        ObservationRef after = CaptureManager.observationRef(
                "youtube-auto-profile-switch-after", "key_sequence");
        State.log(ctx, "youtube_auto profile_switch"
                + " before=" + (planned == null ? "none"
                        : planned.shortHash())
                + " after=" + (after == null ? "none" : after.shortHash()));
        return !isKidsFrame();
    }

    private static boolean isKidsFrame() {
        if (!CaptureManager.isActive()) return false;
        Bitmap frame = CaptureManager.latestBitmapCopy();
        if (frame == null) return false;
        try {
            int[] sidebar = sample(frame, 0,
                    Math.max(8, frame.getWidth() / 14));
            return YoutubeAutoLogic.kidsPurpleRatio(sidebar)
                    > YoutubeAutoLogic.KIDS_PURPLE_RATIO;
        } finally {
            frame.recycle();
        }
    }

    private static void dispatch(Context ctx, String url) {
        if (url.contains("/playlist?")) {
            MainActivity.dispatchOpenYoutubePlaylist(ctx, url);
        } else {
            MainActivity.dispatchOpenLink(ctx, url, pendingLabel, YT);
        }
    }

    private static boolean audioPlaying(Context ctx) {
        try {
            AudioManager am = (AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Exception e) {
            return false;
        }
    }

    private static void key(Context ctx, int code) {
        if (!AdSkipper.helperSend(ctx, "KEY " + code)) {
            InputHelperBootstrap.adbReserve(ctx,
                    "input keyevent " + code);
        }
    }

    /** Amostra esparsa de pixels da faixa [x0,x1) do frame. */
    private static int[] sample(Bitmap frame, int x0, int x1) {
        int w = frame.getWidth(), h = frame.getHeight();
        int stepX = Math.max(1, (x1 - x0) / 24);
        int stepY = Math.max(1, h / 18);
        java.util.ArrayList<Integer> out =
                new java.util.ArrayList<Integer>();
        for (int y = stepY / 2; y < h; y += stepY) {
            for (int x = x0 + stepX / 2; x < x1 && x < w; x += stepX) {
                out.add(frame.getPixel(x, y));
            }
        }
        int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        return arr;
    }
}
