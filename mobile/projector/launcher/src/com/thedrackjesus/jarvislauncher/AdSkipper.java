package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Pular anuncios do YouTube automaticamente, sem acessibilidade.
 *
 * Desenho leve para o RK3326 (sem OCR/modelo pesado):
 * 1) Percepcao: frame da captura MediaProjection ja consentida pelo
 *    usuario (CaptureManager). Sem captura ativa, nada e detectado e
 *    o status diz isso honestamente (capture_active=false).
 * 2) Deteccao visual barata em ROI, a cada ~700ms:
 *    - Botao "Pular anuncio/Skip ad": pilula clara (quase branca) no
 *      canto inferior direito, acima da barra de progresso. Procura
 *      cluster de pixels claros com caixa plausivel (largura/altura/
 *      preenchimento) e exige 2 frames seguidos com caixa parecida.
 *    - Anuncio em curso (ainda nao pulavel): barra de progresso
 *      amarela do YouTube na borda inferior.
 * 3) Acao: ao detectar anuncio, abaixa o volume de midia (duck) e
 *    guarda o volume anterior; ao aparecer o botao Pular, clica na
 *    coordenada detectada pelo helper shell loopback (UDP 18769,
 *    TAP), com reserva DPAD_CENTER (foco do YouTube TV costuma estar
 *    no Pular) e reserva ShellSession input. Cooldown entre cliques
 *    e teto de cliques por episodio evitam clique repetido/errado.
 * 4) Restauracao: anuncio sumiu por 3 checagens seguidas (ou apos
 *    pular), volume volta ao valor guardado. Se o usuario mexer no
 *    volume durante o duck, o valor novo dele vence (nao restaura
 *    por cima).
 * 5) Sessao de midia: tenta ler MediaSessionManager (pode ser negado
 *    sem NotificationListener; nesse caso so registra indisponivel).
 *    Serve como sinal auxiliar/log, nunca como unico gatilho.
 *
 * Seguranca: so age com captura ativa + deteccao visual confirmada;
 * nunca clica fora da ROI do Pular; desligavel por acao LAN
 * ad_skip_disable; estado/contadores no /status.
 */
final class AdSkipper {
    private static final String PREFS = "jarvis_ad_skip";
    private static final long TICK_MS = 700L;
    private static final long CLICK_COOLDOWN_MS = 8000L;
    private static final int MAX_CLICKS_PER_AD = 3;
    private static final int DUCK_VOLUME = 1;

    private static volatile boolean running;
    private static Thread thread;
    private static Context appContext;

    // Estado exposto no status/log.
    static volatile String state = "idle"; // idle|ad|skip_ready|skipped
    static volatile String lastEvent = "";
    static volatile long lastEventTs;
    static volatile int adsDetected;
    static volatile int skipsClicked;
    static volatile int lastSkipX = -1;
    static volatile int lastSkipY = -1;
    /** Estado do duck (puro, VolumeSet.DuckState). */
    private static final VolumeSet.DuckState DUCK =
            new VolumeSet.DuckState();

    static boolean ducked() { return DUCK.ducked(); }
    static volatile String mediaSession = "unknown";

    private AdSkipper() {}

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("enabled", true);
    }

    static void setEnabled(Context ctx, boolean on) {
        SharedPreferences p = ctx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        p.edit().putBoolean("enabled", on).commit();
        if (!on) restoreVolume(ctx, "disabled");
        State.log(ctx, "ad_skip enabled=" + on);
    }

    static synchronized void start(Context ctx) {
        appContext = ctx.getApplicationContext();
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "jarvis-ad-skip");
        thread.setDaemon(true);
        thread.start();
        State.log(appContext, "ad_skip loop started");
    }

    private static void loop() {
        int skipStreak = 0;
        int barStreak = 0;
        int clearStreak = 0;
        int clicksThisAd = 0;
        long lastClickTs = 0L;
        int[] lastBox = null;
        while (running) {
            try {
                Thread.sleep(TICK_MS);
                Context ctx = appContext;
                if (ctx == null || !enabled(ctx)) continue;
                if (!CaptureManager.isActive()) {
                    if (!"idle".equals(state)) {
                        state = "idle";
                        restoreVolume(ctx, "capture_inactive");
                    }
                    continue;
                }
                // Teto de seguranca: duck nunca passa de 60s.
                if (ducked() && System.currentTimeMillis() - duckedSince
                        > MAX_DUCK_MS) {
                    restoreVolume(ctx, "duck_timeout");
                    if (!"idle".equals(state)) state = "idle";
                }
                Bitmap frame = CaptureManager.latestBitmapCopy();
                if (frame == null) continue;
                AdSkipDetect.Detection d;
                try {
                    d = detect(frame);
                } finally {
                    frame.recycle();
                }
                updateMediaSession(ctx);
                long now = System.currentTimeMillis();
                if (d.skipBox != null) {
                    clearStreak = 0;
                    barStreak = 0;
                    if (lastBox != null && similar(lastBox, d.skipBox)) {
                        skipStreak++;
                    } else {
                        skipStreak = 1;
                    }
                    lastBox = d.skipBox;
                    if (!"ad".equals(state) && !"skip_ready".equals(state)) {
                        adsDetected++;
                        clicksThisAd = 0;
                        event(ctx, "ad_detected skip_ready");
                    }
                    state = "skip_ready";
                    // Duck so apos confirmacao (2 frames parecidos):
                    // forma clara passageira do conteudo nao abaixa
                    // o volume (falso positivo de 22/12/2026).
                    if (skipStreak >= 2) duckVolume(ctx);
                    if (skipStreak >= 2
                            && clicksThisAd < MAX_CLICKS_PER_AD
                            && now - lastClickTs >= CLICK_COOLDOWN_MS) {
                        int cx = (d.skipBox[0] + d.skipBox[2]) / 2;
                        int cy = (d.skipBox[1] + d.skipBox[3]) / 2;
                        boolean ok = clickSkip(ctx, cx, cy);
                        lastClickTs = now;
                        clicksThisAd++;
                        if (ok) {
                            skipsClicked++;
                            lastSkipX = cx;
                            lastSkipY = cy;
                            state = "skipped";
                            event(ctx, "skip_clicked " + cx + "," + cy);
                        } else {
                            event(ctx, "skip_click_failed " + cx + "," + cy);
                        }
                    }
                } else if (d.adBar) {
                    clearStreak = 0;
                    skipStreak = 0;
                    barStreak++;
                    lastBox = null;
                    if (barStreak >= 3
                            && !"ad".equals(state)
                            && !"skip_ready".equals(state)
                            && !"skipped".equals(state)) {
                        adsDetected++;
                        clicksThisAd = 0;
                        event(ctx, "ad_detected unskippable_yet");
                    }
                    if (barStreak >= 3 && !"skipped".equals(state)) {
                        state = "ad";
                        duckVolume(ctx);
                    }
                } else {
                    skipStreak = 0;
                    barStreak = 0;
                    lastBox = null;
                    clearStreak++;
                    if (clearStreak >= 3 && !"idle".equals(state)) {
                        state = "idle";
                        clicksThisAd = 0;
                        restoreVolume(ctx, "ad_ended");
                        event(ctx, "ad_ended volume_restored");
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                // Nunca derrubar o servico por causa do detector.
                try {
                    if (appContext != null) {
                        State.log(appContext, "ad_skip error "
                                + e.getClass().getSimpleName());
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private static void event(Context ctx, String what) {
        lastEvent = what;
        lastEventTs = System.currentTimeMillis();
        State.log(ctx, "ad_skip " + what);
    }

    private static boolean similar(int[] a, int[] b) {
        return Math.abs(a[0] - b[0]) < 40 && Math.abs(a[1] - b[1]) < 30
                && Math.abs(a[2] - b[2]) < 40
                && Math.abs(a[3] - b[3]) < 30;
    }

    // ---- deteccao visual (pura, em AdSkipDetect) ----

    static AdSkipDetect.Detection detect(Bitmap frame) {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int[] px = new int[w * h];
        frame.getPixels(px, 0, w, 0, 0, w, h);
        return AdSkipDetect.detectPixels(px, w, h);
    }

    // ---- volume ----

    private static long duckedSince;
    private static final long MAX_DUCK_MS = 60000L;

    private static synchronized void duckVolume(Context ctx) {
        try {
            AudioManager am = (AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int target = DUCK.onDuckTick(cur, DUCK_VOLUME);
            if (target < 0) return;
            am.setStreamVolume(AudioManager.STREAM_MUSIC,
                    target, 0);
            duckedSince = System.currentTimeMillis();
            event(ctx, "volume_ducked " + cur + "->" + target);
        } catch (Exception ignored) {}
    }

    private static synchronized void restoreVolume(Context ctx,
            String why) {
        try {
            AudioManager am = (AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int target = DUCK.onRestore(cur);
            if (target >= 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC,
                        target, 0);
                event(ctx, "volume_restored " + target
                        + " why=" + why);
            }
        } catch (Exception ignored) {}
    }

    /**
     * volume_set explicito do usuario (voz/LAN): se o duck do
     * anuncio esta ativo, o nivel pedido vira o alvo de
     * restauracao, para o fim do anuncio nao desfazer o pedido.
     * Retorna true se o duck estava ativo.
     */
    static synchronized boolean noteUserVolumeSet(Context ctx,
                                                  int level) {
        boolean wasDucked = DUCK.onUserSet(level);
        if (wasDucked) {
            event(ctx, "volume_set_during_duck target=" + level);
        }
        return wasDucked;
    }

    // ---- clique ----

    private static boolean clickSkip(Context ctx, int x, int y) {
        if (helperSend(ctx, "TAP " + x + " " + y + " 1")) return true;
        // Foco do YouTube TV costuma estar no botao Pular: OK confirma.
        if (helperSend(ctx, "KEY 23")) return true;
        try {
            ShellSession.JSONObjectExec r = ShellSession.exec(ctx,
                    "input tap " + x + " " + y, 5);
            if (r.exitCode == 0 && !r.timedOut) return true;
            r = ShellSession.exec(ctx, "input keyevent 23", 5);
            return r.exitCode == 0 && !r.timedOut;
        } catch (Exception e) {
            return false;
        }
    }

    /** Mesmo contrato do LanServer: helper vivo sem ACK = aceito,
     *  nunca duplicar na reserva. */
    static boolean helperSend(Context ctx, String msg) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            InetAddress loop = InetAddress.getByName("127.0.0.1");
            byte[] ping = (InputHelperBootstrap.authPrefix(ctx)
                    + "PING").getBytes(StandardCharsets.UTF_8);
            sock.setSoTimeout(400);
            sock.send(new DatagramPacket(ping, ping.length, loop, 18769));
            byte[] buf = new byte[64];
            sock.receive(new DatagramPacket(buf, buf.length));
            byte[] b = (InputHelperBootstrap.authPrefix(ctx) + msg)
                    .getBytes(StandardCharsets.UTF_8);
            sock.send(new DatagramPacket(b, b.length, loop, 18769));
            sock.setSoTimeout(2000);
            DatagramPacket reply = new DatagramPacket(buf, buf.length);
            try {
                sock.receive(reply);
                return new String(reply.getData(), 0, reply.getLength(),
                        StandardCharsets.UTF_8).startsWith("OK");
            } catch (java.net.SocketTimeoutException ackLost) {
                return true;
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (sock != null) sock.close();
        }
    }

    // ---- sessao de midia (sinal auxiliar) ----

    private static void updateMediaSession(Context ctx) {
        try {
            MediaSessionManager msm = (MediaSessionManager)
                    ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) { mediaSession = "unavailable"; return; }
            List<MediaController> sessions = msm.getActiveSessions(null);
            if (sessions == null || sessions.isEmpty()) {
                mediaSession = "none";
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (MediaController c : sessions) {
                PlaybackState ps = c.getPlaybackState();
                if (sb.length() > 0) sb.append(";");
                sb.append(c.getPackageName()).append(":")
                        .append(ps == null ? -1 : ps.getState());
            }
            mediaSession = sb.toString();
        } catch (SecurityException e) {
            mediaSession = "denied_no_notification_listener";
        } catch (Exception e) {
            mediaSession = "error_" + e.getClass().getSimpleName();
        }
    }

    static JSONObject statusJson(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ad_skip_enabled", enabled(ctx));
        o.put("ad_skip_state", state);
        o.put("ad_skip_capture_active", CaptureManager.isActive());
        o.put("ad_skip_ads_detected", adsDetected);
        o.put("ad_skip_skips_clicked", skipsClicked);
        o.put("ad_skip_last_event", lastEvent);
        o.put("ad_skip_last_event_ts", lastEventTs);
        o.put("ad_skip_last_skip_x", lastSkipX);
        o.put("ad_skip_last_skip_y", lastSkipY);
        o.put("ad_skip_volume_ducked", ducked());
        o.put("ad_skip_media_session", mediaSession);
        return o;
    }
}
