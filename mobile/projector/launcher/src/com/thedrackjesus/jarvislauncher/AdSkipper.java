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
    static volatile boolean ducked;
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
                Bitmap frame = CaptureManager.latestBitmapCopy();
                if (frame == null) continue;
                Detection d;
                try {
                    d = detect(frame);
                } finally {
                    frame.recycle();
                }
                updateMediaSession(ctx);
                long now = System.currentTimeMillis();
                if (d.skipBox != null) {
                    clearStreak = 0;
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
                    duckVolume(ctx);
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
                    lastBox = null;
                    if (!"ad".equals(state) && !"skip_ready".equals(state)
                            && !"skipped".equals(state)) {
                        adsDetected++;
                        clicksThisAd = 0;
                        event(ctx, "ad_detected unskippable_yet");
                    }
                    if (!"skipped".equals(state)) state = "ad";
                    duckVolume(ctx);
                } else {
                    skipStreak = 0;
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

    // ---- deteccao visual (pura, testavel) ----

    static final class Detection {
        int[] skipBox; // x0,y0,x1,y1 em pixels da tela 1024x600
        boolean adBar;
    }

    /**
     * Analisa um frame (qualquer tamanho; coordenadas normalizadas
     * para 1024x600). ROI do Pular: x 62%-99,5%, y 62%-93%.
     * Pilula clara: pixels quase brancos (r,g,b > 205, canais
     * proximos) formando caixa de 70-340 x 22-90 px (em 1024x600)
     * com preenchimento >= 45% da caixa. Barra amarela: pixels
     * amarelos (r>190,g>150,b<110) na faixa inferior y 94%-99,5%
     * somando largura >= 8% da tela.
     */
    static Detection detect(Bitmap frame) {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int[] px = new int[w * h];
        frame.getPixels(px, 0, w, 0, 0, w, h);
        return detectPixels(px, w, h);
    }

    static Detection detectPixels(int[] px, int w, int h) {
        Detection d = new Detection();
        // Barra amarela inferior.
        int y0 = (int) (h * 0.94), y1 = (int) (h * 0.995);
        int yellow = 0;
        for (int y = y0; y < y1; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                if (r > 190 && g > 150 && b < 110) yellow++;
            }
        }
        d.adBar = yellow > (int) (w * 0.08 * Math.max(1, y1 - y0) * 0.5);

        // Pilula clara do Pular na ROI inferior direita.
        int rx0 = (int) (w * 0.62), rx1 = (int) (w * 0.995);
        int ry0 = (int) (h * 0.62), ry1 = (int) (h * 0.93);
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = -1, maxY = -1, light = 0;
        for (int y = ry0; y < ry1; y++) {
            int row = y * w;
            for (int x = rx0; x < rx1; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                if (r > 205 && g > 205 && b > 205
                        && Math.abs(r - g) < 28 && Math.abs(g - b) < 28) {
                    light++;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX >= 0) {
            double sx = 1024.0 / w, sy = 600.0 / h;
            int bw = (int) ((maxX - minX + 1) * sx);
            int bh = (int) ((maxY - minY + 1) * sy);
            double fill = light / (double) ((maxX - minX + 1)
                    * (maxY - minY + 1));
            if (bw >= 70 && bw <= 340 && bh >= 22 && bh <= 90
                    && fill >= 0.45) {
                d.skipBox = new int[] {
                        (int) (minX * sx), (int) (minY * sy),
                        (int) (maxX * sx), (int) (maxY * sy)};
            }
        }
        return d;
    }

    // ---- volume ----

    private static int savedVolume = -1;
    private static int duckedTo = -1;

    private static synchronized void duckVolume(Context ctx) {
        try {
            AudioManager am = (AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (ducked) {
                // Usuario mexeu durante o duck: o valor dele vence.
                if (cur != duckedTo) {
                    savedVolume = cur;
                    ducked = false;
                    duckedTo = -1;
                }
                return;
            }
            if (cur <= DUCK_VOLUME) return;
            savedVolume = cur;
            duckedTo = DUCK_VOLUME;
            am.setStreamVolume(AudioManager.STREAM_MUSIC,
                    DUCK_VOLUME, 0);
            ducked = true;
            event(ctx, "volume_ducked " + cur + "->" + DUCK_VOLUME);
        } catch (Exception ignored) {}
    }

    private static synchronized void restoreVolume(Context ctx,
            String why) {
        try {
            if (!ducked || savedVolume < 0) return;
            AudioManager am = (AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (cur == duckedTo) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC,
                        savedVolume, 0);
                event(ctx, "volume_restored " + savedVolume
                        + " why=" + why);
            }
            ducked = false;
            duckedTo = -1;
            savedVolume = -1;
        } catch (Exception ignored) {}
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
    private static boolean helperSend(Context ctx, String msg) {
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
        o.put("ad_skip_volume_ducked", ducked);
        o.put("ad_skip_media_session", mediaSession);
        return o;
    }
}
