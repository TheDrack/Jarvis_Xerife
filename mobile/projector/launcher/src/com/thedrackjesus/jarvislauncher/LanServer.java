package com.thedrackjesus.jarvislauncher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.os.StatFs;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URLDecoder;
import java.security.MessageDigest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal LAN-only HTTP control server. Every route except GET /health
 * requires the on-screen token (header X-Jarvis-Token or Authorization: Bearer).
 * Named allowlisted actions plus, by explicit user decision, a full
 * interactive shell in the app uid (same privilege as the SSH shell it
 * replaces). LAN-only, token-authenticated, audited by session events.
 */
final class LanServer {
    static final int PORT = 18765;
    static final int TLS_PORT = 18767;
    static final int UDP_PORT = 18766;
    // 64 KiB: o companion_diagnostic legitimo do Remote carrega
    // historico de uso (milhares de chars) + status/stats; com o
    // teto antigo de 8 KiB ele tomava 413 body_too_large sempre
    // que o historico enchia, justo no diagnostico automatico da
    // queda do HID (30/12/2026). Continua limitado e LAN-only;
    // upload e audio de voz tem tetos proprios fora daqui.
    private static final int MAX_BODY = 64 * 1024;
    private static final long MAX_UPLOAD = 96L * 1024 * 1024;
    private static final long STARTED_TS = System.currentTimeMillis();
    private static final int MAX_MESSAGE = 280;
    private static final int RATE_LIMIT_PER_MIN = 60;
    // Voz (v4.74/v4.75): teto proprio alem do rate limit HTTP geral,
    // para uma IA pareada nao transformar o projetor num
    // alto-falante em loop. Audio postado direto tem teto proprio
    // (mesma taxa, contador separado: voice_speak + o WAV da mesma
    // utterance nao contam dobrado um contra o outro).
    private static final VoiceGuard.RateLimiter VOICE_SPEAK_LIMITER =
            new VoiceGuard.RateLimiter(VoiceGuard.SPEAK_PER_MIN,
                    VoiceGuard.RATE_WINDOW_MS);
    private static final VoiceGuard.RateLimiter VOICE_AUDIO_LIMITER =
            new VoiceGuard.RateLimiter(VoiceGuard.SPEAK_PER_MIN,
                    VoiceGuard.RATE_WINDOW_MS);
    private static final VoiceGuard.RateLimiter VOICE_COMMAND_LIMITER =
            new VoiceGuard.RateLimiter(VoiceGuard.COMMAND_PER_MIN,
                    VoiceGuard.RATE_WINDOW_MS);
    private static final int AUTH_FAIL_LIMIT_PER_MIN = 10;

    private final Context appContext;
    private ExecutorService pool = Executors.newFixedThreadPool(8);
    private final Map<String, Deque<Long>> hits = new HashMap<>();
    private final Map<String, Deque<Long>> authFails = new HashMap<>();
    private final Map<String, Deque<Long>> claimAttempts = new HashMap<>();
    private final Map<String, Long> discoverLastReply = new HashMap<>();
    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private Thread acceptThread;
    private Thread tlsThread;
    private String lastTlsError = "";
    // v4.23: /laser/move keeps its HTTPS connection alive. Closing it
    // forced a fresh TCP+TLS handshake (measured ~130 ms of TLS on
    // this RK3326) for every cursor packet, which was most of the
    // perceived laser delay. Only the laser move route opts in.
    private final ThreadLocal<Boolean> keepAliveResponse =
            new ThreadLocal<>();
    // Latest-wins sequence guard for laser packets (POST or WS):
    // a stale packet arriving after a newer one never moves the
    // cursor backwards. Session id scopes the sequence per page load.
    private volatile java.net.DatagramSocket udpSocket;
    private Thread udpThread;
    // v4.50 latency: buttons and mouse never share a queue. A move
    // flood cannot delay a button, and a button injection cannot
    // stall pointer motion. Moves coalesce latest-wins.
    private final java.util.concurrent.ExecutorService udpButtonExec =
            Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService udpMouseExec =
            Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicReference<Runnable>
            pendingMove = new java.util.concurrent.atomic.AtomicReference<Runnable>();
    private volatile long helperLastAckTs;
    private volatile long helperLastInjectMs = -1;
    // Power verdadeiro: repeticao na janela nao injeta duas vezes
    // (segundo POWER religaria/desligaria de novo sem ele pedir).
    private volatile long lastPowerOffMs;
    private volatile boolean helperAlive;
    private volatile String helperLastError = "";
    private java.net.DatagramSocket helperSocket;
    private java.net.DatagramSocket helperHoverSocket;
    private final java.util.LinkedHashSet<String> udpSeen =
            new java.util.LinkedHashSet<>();
    private volatile long udpPackets;
    private volatile long udpExecuted;
    private String lastUdpSession = "";
    private long lastUdpSeq = -1L;
    private String lastLaserSession = "";
    private long lastLaserSeq = -1L;

    LanServer(Context context) {
        this.appContext = context.getApplicationContext();
    }

    synchronized void start() {
        // Idempotent but self-healing: a dead accept thread must not
        // leave running=true with nothing listening (silent loss of
        // access while the process looks alive).
        if (running && acceptThread != null && acceptThread.isAlive()) return;
        if (pool.isShutdown()) pool = Executors.newFixedThreadPool(8);
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        // Reuse must be set BEFORE bind, otherwise a
                        // socket in TIME_WAIT after an update blocks
                        // the port and the agent stays unreachable.
                        ServerSocket ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(new java.net.InetSocketAddress(PORT));
                        serverSocket = ss;
                        State.log(appContext, "lan server listening port="
                                + PORT);
                        while (running) {
                            final Socket socket = serverSocket.accept();
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handle(socket);
                                }
                            });
                        }
                    } catch (Exception e) {
                        if (running) {
                            State.log(appContext, "lan server bind/accept failed "
                                    + e.getClass().getSimpleName() + ": "
                                    + e.getMessage());
                        }
                        // Firmware kills are common on this projector. Keep the
                        // foreground service light and retry with backoff while
                        // the process is alive; /health fails loudly meanwhile.
                        try {
                            if (serverSocket != null) serverSocket.close();
                        } catch (Exception ignored2) {
                        }
                        if (!running) break;
                        try {
                            Thread.sleep(2000L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }, "jarvis-lan-server");
        t.setDaemon(true);
        acceptThread = t;
        t.start();
        InputHelperBootstrap.ensureWatching(appContext);
        if (tlsThread == null || !tlsThread.isAlive()) startTls();
        if (udpThread == null || !udpThread.isAlive()) startUdp();
    }

    /**
     * HTTPS twin on TLS_PORT (v4.14 laser): phone motion sensors only
     * fire in a secure context, so the /laser page is served over TLS
     * with a self-signed certificate embedded in the APK. The browser
     * shows a one-time warning; after accepting, DeviceOrientation
     * works. Same handler, same token, LAN-only. The embedded key is
     * not a secret: it only enables the secure context on the LAN.
     */
    private volatile javax.net.ssl.SSLServerSocket tlsSocket;

    private void startTls() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        javax.net.ssl.SSLServerSocket ss = tlsServerSocket();
                        tlsSocket = ss;
                        while (running) {
                            final Socket socket = ss.accept();
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handle(socket);
                                }
                            });
                        }
                    } catch (Exception e) {
                        String sig = e.getClass().getSimpleName() + ": "
                                + e.getMessage();
                        if (!sig.equals(lastTlsError)) {
                            lastTlsError = sig;
                            State.log(appContext, "laser_tls_failed " + sig);
                        }
                        try {
                            if (tlsSocket != null) tlsSocket.close();
                        } catch (Exception ignored) {
                        }
                        if (!running) break;
                        try {
                            Thread.sleep(5000L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }, "jarvis-laser-tls");
        t.setDaemon(true);
        tlsThread = t;
        t.start();
    }

    private javax.net.ssl.SSLServerSocket tlsServerSocket() throws Exception {
        int id = appContext.getResources().getIdentifier(
                "laser_tls", "raw", appContext.getPackageName());
        if (id == 0) throw new IllegalStateException("laser_tls_missing");
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        InputStream in = appContext.getResources().openRawResource(id);
        try {
            ks.load(in, "jarvis-laser".toCharArray());
        } finally {
            in.close();
        }
        javax.net.ssl.KeyManagerFactory kmf =
                javax.net.ssl.KeyManagerFactory.getInstance(
                        javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "jarvis-laser".toCharArray());
        javax.net.ssl.SSLContext ctx =
                javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        javax.net.ssl.SSLServerSocket ss =
                (javax.net.ssl.SSLServerSocket) ctx.getServerSocketFactory()
                        .createServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new java.net.InetSocketAddress(TLS_PORT));
        return ss;
    }

    /**
     * v4.44 connectionless remote channel: UDP fire-and-forget so the
     * phone remote never waits for a Bluetooth (or TCP) connection to
     * send a button. Packet = JSON {token, sid, seq, action, ...},
     * same LAN token, allowlist remote/laser/ping only. Discrete
     * commands may arrive twice (sender duplicates for loss); sid+seq
     * dedupe makes execution exactly-once. Moves are latest-wins via
     * the per-session seq guard. Replies "OK <seq>" as a liveness ack;
     * the sender never blocks on it.
     */
    private void startUdp() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        java.net.DatagramSocket ss =
                                new java.net.DatagramSocket(null);
                        ss.setReuseAddress(true);
                        ss.bind(new java.net.InetSocketAddress(UDP_PORT));
                        udpSocket = ss;
                        State.log(appContext,
                                "udp remote listening port=" + UDP_PORT);
                        byte[] buf = new byte[4096];
                        while (running) {
                            java.net.DatagramPacket pkt =
                                    new java.net.DatagramPacket(buf, buf.length);
                            ss.receive(pkt);
                            udpPackets++;
                            handleUdp(ss, pkt);
                        }
                    } catch (Exception e) {
                        if (running) {
                            State.log(appContext, "udp remote failed "
                                    + e.getClass().getSimpleName());
                            try { Thread.sleep(2000L); }
                            catch (InterruptedException ie) { break; }
                        }
                    }
                }
            }
        }, "jarvis-udp-remote");
        t.setDaemon(true);
        udpThread = t;
        t.start();
    }

    private void handleUdp(final java.net.DatagramSocket ss,
            java.net.DatagramPacket pkt) {
        try {
            String body = new String(pkt.getData(), pkt.getOffset(),
                    pkt.getLength(), StandardCharsets.UTF_8);
            final JSONObject req = new JSONObject(body);
            final String action = req.optString("action", "");
            // v4.70 discovery: a phone that already knows this
            // projector's device_id finds its new IP after a DHCP
            // change. Reply carries identity only, never a token,
            // and is rate limited per source address.
            if ("discover".equals(action)) {
                String src = pkt.getAddress() == null ? "?"
                        : pkt.getAddress().getHostAddress();
                long nowMs = System.currentTimeMillis();
                synchronized (discoverLastReply) {
                    Long last = discoverLastReply.get(src);
                    if (last != null && nowMs - last < 500L) return;
                    discoverLastReply.put(src, nowMs);
                }
                JSONObject hello = new JSONObject();
                hello.put("ok", true);
                hello.put("app", "jarvis-launcher");
                hello.put("device_id", AgentAccess.deviceId(appContext));
                hello.put("name", "Jarvis Projetor");
                hello.put("version", versionCode());
                hello.put("version_name", versionName());
                hello.put("port", PORT);
                byte[] reply = hello.toString()
                        .getBytes(StandardCharsets.UTF_8);
                ss.send(new java.net.DatagramPacket(reply, reply.length,
                        pkt.getAddress(), pkt.getPort()));
                return;
            }
            String presentedUdp = req.optString("token", "");
            if (!ownerAuth(presentedUdp)) {
                // Phone tokens from the QR claim (scope "remote")
                // drive buttons/mouse/laser over UDP exactly like
                // the owner token; AI scopes without remote cannot.
                java.util.Set<String> udpScopes =
                        AgentAccess.scopesFor(appContext, presentedUdp);
                if (udpScopes == null || !udpScopes.contains("remote")) {
                    return;
                }
            }
            boolean allowed = action.startsWith("remote_")
                    || "laser_show".equals(action)
                    || "laser_hide".equals(action)
                    || "laser_move".equals(action)
                    || "ping".equals(action);
            if (!allowed) return;
            // Freio global: pausado, botao/laser UDP nao age (ping e
            // descoberta continuam para o dono religar).
            if (State.agentPaused(appContext)
                    && !"ping".equals(action)) {
                State.buttonTrace(appContext, action, "udp",
                        "failed", "agent_paused", 0);
                sendUdpResult(ss, pkt, req.optLong("seq", -1L),
                        false, "agent_paused");
                return;
            }
            String sid = req.optString("sid", "");
            long seq = req.optLong("seq", -1L);
            boolean move = "remote_move".equals(action)
                    || "laser_move".equals(action);
            synchronized (udpSeen) {
                String key = sid + ":" + seq;
                if (seq >= 0 && udpSeen.contains(key)) {
                    // duplicate of a discrete command: ack again, never re-run
                    sendUdpAck(ss, pkt, seq);
                    return;
                }
                if (seq >= 0) {
                    udpSeen.add(key);
                    while (udpSeen.size() > 1024) {
                        java.util.Iterator<String> it = udpSeen.iterator();
                        it.next(); it.remove();
                    }
                }
                // v4.46: a move older than the newest command of this
                // session (e.g. reordered behind its click) is stale:
                // dropping it is what stops the pointer moving after
                // / instead of the click.
                if (seq >= 0 && sid.equals(lastUdpSession)
                        && seq < lastUdpSeq) return;
                if (seq >= 0) {
                    if (!sid.equals(lastUdpSession)) {
                        lastUdpSession = sid; lastUdpSeq = seq;
                    } else if (seq > lastUdpSeq) lastUdpSeq = seq;
                }
                if (move && sid.equals(lastLaserSession) && seq >= 0
                        && seq < lastLaserSeq) return; // stale move
                if (move && seq >= 0) {
                    lastLaserSession = sid; lastLaserSeq = seq;
                }
            }
            if ("ping".equals(action)) {
                sendUdpAck(ss, pkt, seq);
                return;
            }
            // ACK so depois de executar, com o resultado real:
            // antes o OK saia na chegada e o erro de injecao
            // (helper morto) era descartado em silencio -- o
            // projetor "recebia mas nao executava" sem rastro.
            final long udpSeq = seq;
            final Runnable task = new Runnable() {
                @Override public void run() {
                    long started = System.currentTimeMillis();
                    boolean ok = false;
                    String error = "";
                    try {
                        if (action.startsWith("remote_")) {
                            JSONObject r = remoteAction(action, req, "udp");
                            ok = r.optBoolean("ok", false);
                            error = r.optString("error", "");
                        } else if ("laser_show".equals(action)) {
                            LaserCursor.show(appContext);
                            ok = true;
                        } else if ("laser_hide".equals(action)) {
                            LaserCursor.hide(appContext);
                            ok = true;
                        } else if ("laser_move".equals(action)) {
                            LaserCursor.move(appContext,
                                    req.optDouble("x", 0.5),
                                    req.optDouble("y", 0.5),
                                    req.optDouble("smooth", 20.0));
                            helperHover(LaserCursor.pixelX(),
                                    LaserCursor.pixelY());
                            ok = true;
                        }
                    } catch (Exception e) {
                        error = "exception_" + e.getClass().getSimpleName();
                    }
                    if (ok) udpExecuted++;
                    if (!action.endsWith("_move")) {
                        State.buttonTrace(appContext,
                                action + ":" + req.optString("key", ""),
                                "udp", ok ? "ok" : "failed",
                                ok ? "" : (error.isEmpty()
                                        ? "execution_failed" : error),
                                System.currentTimeMillis() - started);
                    }
                    sendUdpResult(ss, pkt, udpSeq, ok,
                            ok ? "" : (error.isEmpty()
                                    ? "execution_failed" : error));
                }
            };
            if (move) {
                // Latest-wins: replace any not-yet-run move instead of
                // queueing stale positions behind each other.
                pendingMove.set(task);
                udpMouseExec.execute(new Runnable() {
                    @Override public void run() {
                        Runnable m = pendingMove.getAndSet(null);
                        if (m != null) m.run();
                    }
                });
            } else {
                udpButtonExec.execute(new Runnable() {
                    @Override public void run() {
                        // A click must land where the last move pointed:
                        // drain the pending move before the button.
                        Runnable m = pendingMove.getAndSet(null);
                        if (m != null) m.run();
                        task.run();
                    }
                });
            }
        } catch (Exception ignored) {}
    }

    private void sendUdpResult(java.net.DatagramSocket ss,
            java.net.DatagramPacket pkt, long seq,
            boolean ok, String error) {
        try {
            String msg = ok ? ("OK " + seq)
                    : ("ERR " + seq + " " + error);
            byte[] ack = msg.getBytes(StandardCharsets.UTF_8);
            ss.send(new java.net.DatagramPacket(ack, ack.length,
                    pkt.getAddress(), pkt.getPort()));
        } catch (Exception ignored) {}
    }

    private void sendUdpAck(java.net.DatagramSocket ss,
            java.net.DatagramPacket pkt, long seq) {
        try {
            byte[] ack = ("OK " + seq).getBytes(StandardCharsets.UTF_8);
            ss.send(new java.net.DatagramPacket(ack, ack.length,
                    pkt.getAddress(), pkt.getPort()));
        } catch (Exception ignored) {}
    }

    synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        try {
            if (tlsSocket != null) tlsSocket.close();
        } catch (Exception ignored) {
        }
        try {
            if (udpSocket != null) udpSocket.close();
        } catch (Exception ignored) {
        }
        pool.shutdownNow();
    }

    private boolean rateLimited(Map<String, Deque<Long>> map, String ip, int limit) {
        long now = System.currentTimeMillis();
        synchronized (map) {
            Deque<Long> q = map.get(ip);
            if (q == null) {
                q = new ArrayDeque<>();
                map.put(ip, q);
            }
            while (!q.isEmpty() && now - q.peekFirst() > 60000L) q.pollFirst();
            if (q.size() >= limit) return true;
            q.addLast(now);
            return false;
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            int requests = 0;
            while (true) {
                socket.setSoTimeout(requests == 0 ? 5000 : 20000);
                if (!handleOne(socket, in)) break;
                requests++;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Returns true when the connection stays open for another request. */
    private boolean handleOne(Socket socket, InputStream in) {
        boolean keep = false;
        keepAliveResponse.set(false);
        try {
            String ip = socket.getInetAddress() == null
                    ? "?" : socket.getInetAddress().getHostAddress();
            java.net.InetAddress remote = socket.getInetAddress();
            if (remote == null || !(remote.isSiteLocalAddress()
                    || remote.isLoopbackAddress())) {
                respond(socket, 403, error("lan_only"));
                return keep;
            }
            String head = readHead(in);
            if (head == null) return keep;
            String[] headLines = head.split("\r\n");
            if (headLines.length == 0) {
                respond(socket, 400, error("bad_request"));
                return keep;
            }
            String[] parts = headLines[0].split(" ");
            if (parts.length < 2) {
                respond(socket, 400, error("bad_request"));
                return keep;
            }
            String method = parts[0].toUpperCase();
            String path = parts[1];
            boolean laserMove = "POST".equals(method)
                    && "/laser/move".equals(path.split("\\?")[0]);
            // Voz v4.75: presenca e poll da fila sao o heartbeat do
            // Remote (baratos, autenticados, escopo message); o teto
            // HTTP geral de 60/min mataria o polling. Fala/audio
            // seguem com teto proprio + o geral.
            String barePath = path.split("\\?")[0];
            boolean voicePoll = ("POST".equals(method)
                    && "/voice/presence".equals(barePath))
                    || ("GET".equals(method)
                            && "/voice/queue".equals(barePath));
            if (!laserMove && !voicePoll
                    && rateLimited(hits, ip, RATE_LIMIT_PER_MIN)) {
                respond(socket, 429, error("rate_limited"));
                return keep;
            }
            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) {
                query = path.substring(q + 1);
                path = path.substring(0, q);
            }

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < headLines.length; i++) {
                int colon = headLines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(headLines[i].substring(0, colon).trim().toLowerCase(),
                            headLines[i].substring(colon + 1).trim());
                }
            }

            String conn = headers.get("connection");
            keep = laserMove && (conn == null
                    || !conn.toLowerCase().contains("close"));
            keepAliveResponse.set(keep);
            String body = "";
            String lenHeader = headers.get("content-length");
            boolean isUpload = "POST".equals(method) && "/upload".equals(path);
            // WAV binario (ate 4 MiB) nao passa pelo corpo JSON de
            // 8 KiB: lido depois da auth/escopo, como o /upload.
            boolean isVoiceAudio = "POST".equals(method)
                    && "/voice/audio".equals(path);
            if (lenHeader != null && !isUpload && !isVoiceAudio) {
                int len;
                try {
                    len = Integer.parseInt(lenHeader);
                } catch (NumberFormatException e) {
                    respond(socket, 400, error("bad_content_length"));
                    return keep;
                }
                if (len < 0 || len > MAX_BODY) {
                    respond(socket, 413, error("body_too_large"));
                    return keep;
                }
                byte[] buf = new byte[len];
                int read = 0;
                while (read < len) {
                    int n = in.read(buf, read, len - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("app", "jarvis-launcher");
                ok.put("version", versionCode());
                ok.put("version_name", versionName());
                ok.put("agent", "embedded");
                ok.put("device_id", AgentAccess.deviceId(appContext));
                ok.put("pairing", true);
                ok.put("product_mode", State.productMode(appContext));
                ok.put("paired_clients",
                        AgentAccess.livePairedClients(appContext));
                respond(socket, 200, ok);
                return keep;
            }

            // v4.70 phone QR, single scan (owner decisions
            // 22/12/2026): the dynamic QR carries the current IP
            // and the current permanent token and is only shown
            // on demand on the projector screen. Opening the
            // setup page also arms a ~10-minute pending session
            // bound to the scanning phone's address, so after
            // installing, the Remote claims the current
            // credential by itself on first open: no second QR
            // read, nothing typed. The token is never logged.
            if ("GET".equals(method) && "/remote/setup".equals(path)) {
                // Modo dono: t = chave-mestra atual (como sempre).
                // Modo cliente: c = codigo de pareamento de uso
                // unico; a chave-mestra nao vale nem aqui.
                String t = parseQuery(query).get("t");
                String c = parseQuery(query).get("c");
                // Codigo escopado vale nos dois modos (primeiro
                // uso/recuperacao em modo dono tambem so entrega
                // escopado); chave-mestra so em modo dono.
                boolean codeValid =
                        AgentAccess.pairCodeValid(appContext, c);
                boolean clientMode = codeValid
                        || !State.isOwnerMode(appContext);
                boolean valid = codeValid || ownerAuth(t);
                if (valid) {
                    AgentAccess.beginPendingRemote(ip, clientMode);
                } else if (rateLimited(authFails, ip,
                        AUTH_FAIL_LIMIT_PER_MIN)) {
                    respond(socket, 429, error("rate_limited"));
                    return keep;
                }
                respondHtml(socket, setupHtml(
                        clientMode ? c : t, valid, clientMode));
                return keep;
            }
            // Recuperacao sem controle fisico (31/12/2026): o app
            // descobre o projetor e pede pareamento. O codigo
            // aparece SO na tela do projetor (tela de conexao ou
            // box do canto); a resposta nao carrega codigo nem
            // credencial. Quem digita/escaneia prova presenca.
            // Rate limit global: nao vira popup permanente.
            if ("POST".equals(method)
                    && "/pair/show-connect".equals(path)) {
                long nowMs = System.currentTimeMillis();
                if (!ProductMode.recoveryRequestAllowed(
                        State.recoveryRequestTs(appContext), nowMs)) {
                    respond(socket, 429, error("rate_limited"));
                    return keep;
                }
                State.setRecoveryRequestTs(appContext, nowMs);
                org.json.JSONObject pr =
                        AgentAccess.startPhonePairing(appContext);
                boolean shown = MainActivity.showConnectForRecovery(
                        appContext, pr.optString("pairing_code", ""));
                State.log(appContext,
                        "pair_recovery_requested shown=" + shown);
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("shown_on_projector", shown);
                ok.put("product_mode", State.productMode(appContext));
                ok.put("expires_at", pr.optLong("expires_at", 0L));
                respond(socket, 200, ok);
                return keep;
            }
            if ("GET".equals(method)
                    && "/remote/setup/apk".equals(path)) {
                String t = parseQuery(query).get("t");
                String c = parseQuery(query).get("c");
                if (!ownerAuth(t)
                        && !AgentAccess.pairCodeValid(appContext, c)
                        && !AgentAccess.pendingRemoteValidFor(ip)) {
                    if (rateLimited(authFails, ip,
                            AUTH_FAIL_LIMIT_PER_MIN)) {
                        respond(socket, 429, error("rate_limited"));
                    } else {
                        respond(socket, 401,
                                error("setup_link_outdated"));
                    }
                    return keep;
                }
                serveRemoteApk(socket);
                return keep;
            }
            if ("POST".equals(method)
                    && "/remote/claim-pending".equals(path)) {
                if (rateLimited(claimAttempts, ip, 10)) {
                    respond(socket, 429, error("rate_limited"));
                    return keep;
                }
                JSONObject r = AgentAccess.claimPendingRemote(
                        appContext, ip);
                if (r.optBoolean("ok")) {
                    State.log(appContext,
                            "remote_phone_connected via=pending");
                }
                respond(socket, r.optBoolean("ok") ? 200 : 401, r);
                return keep;
            }
            if ("POST".equals(method)
                    && "/remote/connected".equals(path)) {
                String presented0 = headers.get("x-jarvis-token");
                java.util.Set<String> sc0 = presented0 == null ? null
                        : AgentAccess.scopesFor(appContext, presented0);
                if (!ownerAuth(presented0)
                        && (sc0 == null || !sc0.contains("remote"))) {
                    respond(socket, 401, error("unauthorized"));
                    return keep;
                }
                AgentAccess.markRemoteConnected(ip);
                // Migracao pareamento por dispositivo: Remote ja
                // pareado vira funcao remote do celular, sem trocar
                // credencial nem quebrar botao. Falha aqui nao derruba
                // a conexao (rollback = comportamento antigo).
                try {
                    if (ownerAuth(presented0)) {
                        AgentAccess.registerOwnerDevice(appContext,
                                "Celular", "remote");
                    }
                } catch (Exception ignored) { }
                State.log(appContext,
                        "remote_phone_connected via=deep_link");
                JSONObject okc = new JSONObject();
                okc.put("ok", true);
                respond(socket, 200, okc);
                return keep;
            }

            String presented = headers.get("x-jarvis-token");
            if (presented == null && query.startsWith("token=")
                    && ("/viewer".equals(path) || "/stream.mjpg".equals(path)
                            || "/capture.png".equals(path) || "/capture.jpg".equals(path)
                            || "/laser".equals(path)
                            || "/laser/ws".equals(path))) {
                // Browser <img>/viewer cannot set headers; query token is
                // accepted only on this LAN server, same token, rate limited.
                presented = query.substring("token=".length());
                int amp = presented.indexOf('&');
                if (amp >= 0) presented = presented.substring(0, amp);
            }
            if (presented == null) {
                String auth = headers.get("authorization");
                if (auth != null && auth.startsWith("Bearer ")) {
                    presented = auth.substring("Bearer ".length()).trim();
                }
            }
            if ("POST".equals(method) && "/pair/claim".equals(path)) {
                if (rateLimited(claimAttempts, ip, 10)) {
                    respond(socket, 429, error("rate_limited"));
                    return keep;
                }
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject r = AgentAccess.claim(appContext, req.optString("code", ""),
                        req.optString("name", "AI client"),
                        req.optString("function", null),
                        req.optString("paired_device_id", null),
                        req.optString("device_name", null));
                respond(socket, r.optBoolean("ok") ? 200 : 401, r); return keep;
            }
            boolean owner = ownerAuth(presented);
            java.util.Set<String> scopes = owner ? null : AgentAccess.scopesFor(appContext, presented);
            if (!owner && scopes == null) {
                if (rateLimited(authFails, ip, AUTH_FAIL_LIMIT_PER_MIN)) {
                    respond(socket, 429, error("rate_limited"));
                } else {
                    respond(socket, 401, error("unauthorized"));
                }
                return keep;
            }

            if (!owner) {
                String need = AgentAccess.scopeForRoute(method, path);
                JSONObject probe = null;
                if ("cmd".equals(need)) {
                    probe = new JSONObject(body.isEmpty() ? "{}" : body);
                    need = AgentAccess.scopeForAction(probe.optString("action", ""));
                }
            if (!AgentAccess.allowed(scopes, need)) { respond(socket, 403, error("scope_denied:" + need)); return keep; }
                // Sensitive scope (capture/power) from a paired AI:
                // the call must carry a single-use approval bound to
                // the exact digest of its arguments (issued by the
                // owner via /pair/approve). Changed argument = other
                // digest = denied. Owner token and the phone remote
                // (navigate/open/status/message) never reach here.
                boolean powerExempt = "power".equals(need) && probe != null
                        && DevicePairing.powerDigestExempt(
                                AgentAccess.functionFor(appContext, presented),
                                probe.optString("action", ""));
                if (DigestApproval.isSensitiveScope(need) && !powerExempt) {
                    String action;
                    java.util.Map<String, Object> arguments;
                    String approvalId = headers.get("x-jarvis-approval");
                    if (probe != null) {
                        action = probe.optString("action", "");
                        if (approvalId == null) {
                            approvalId = probe.optString("approval_id", null);
                        }
                        arguments = AgentAccess.argumentsOf(probe, "approval_id");
                    } else {
                        action = method + " " + path;
                        arguments = new java.util.LinkedHashMap<String, Object>();
                        arguments.put("method", method);
                        arguments.put("path", path);
                    }
                    String reason = AgentAccess.verifyAndConsumeDigestApproval(
                            appContext, AgentAccess.clientIdFor(appContext, presented),
                            action, arguments, approvalId);
                    if (!"ok".equals(reason)) {
                        respond(socket, 403, error("digest_approval_required:" + reason));
                        return keep;
                    }
                }
            }
            if (State.agentPaused(appContext)
                    && (path.startsWith("/capture")
                    || path.equals("/stream.mjpg")
                    || path.equals("/viewer")
                    || path.startsWith("/laser")
                    || (path.startsWith("/voice/")
                    && !path.equals("/voice/presence")))) {
                respond(socket, 409, error("agent_paused"));
                return keep;
            }
            if ("POST".equals(method) && "/pair/start".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                java.util.List<String> wanted = new java.util.ArrayList<String>();
                org.json.JSONArray arr = req.optJSONArray("scopes");
                if (arr != null) for (int i=0;i<arr.length();i++) wanted.add(arr.optString(i));
                respond(socket, 200, AgentAccess.startPairing(appContext, wanted));
            } else if ("POST".equals(method) && "/pair/approve".equals(path)) {
                // Owner-only (paired scopes get "admin" for this route
                // and were denied above): issue a single-use approval
                // for one exact sensitive call by one paired client.
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject argsObj = req.optJSONObject("arguments");
                long ttlMs = req.optLong("ttl_seconds", 300L) * 1000L;
                JSONObject r = AgentAccess.issueDigestApproval(appContext,
                        req.optString("client_id", null),
                        req.optString("action", null),
                        AgentAccess.argumentsOf(argsObj, null), ttlMs);
                respond(socket, r.optBoolean("ok") ? 200 : 400, r);
            } else if ("GET".equals(method) && "/pair/clients".equals(path)) {
                respond(socket, 200, AgentAccess.list(appContext));
            } else if ("POST".equals(method) && "/pair/revoke".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject o = new JSONObject(); o.put("ok", AgentAccess.revoke(appContext, req.optString("client_id", "")));
                respond(socket, 200, o);
            } else if ("POST".equals(method) && "/pair/device/register".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject r = AgentAccess.registerOwnerDevice(appContext,
                        req.optString("device_name", "Celular"),
                        req.optString("function", "remote"));
                respond(socket, r.optBoolean("ok") ? 200 : 400, r);
            } else if ("POST".equals(method) && "/pair/device/enroll".equals(path)) {
                // Funcao nova autorizada por quem ja esta pareado
                // neste dispositivo: sem codigo de 6 digitos.
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject r = AgentAccess.enrollFunction(appContext, owner,
                        presented,
                        req.optString("paired_device_id", null),
                        req.optString("device_name", "Celular"),
                        req.optString("function", null),
                        req.optString("name", null));
                respond(socket, r.optBoolean("ok") ? 200 : 403, r);
            } else if ("GET".equals(method) && "/pair/devices".equals(path)) {
                respond(socket, 200, AgentAccess.listDevices(appContext));
            } else if ("POST".equals(method) && "/pair/device/revoke".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                JSONObject o = new JSONObject();
                o.put("ok", AgentAccess.revokeDevice(appContext,
                        req.optString("paired_device_id", "")));
                respond(socket, 200, o);
            } else if ("GET".equals(method) && "/laser/ws".equals(path)) {
                laserWebSocket(socket, in, headers);
                return false;
            } else if ("GET".equals(method) && "/status".equals(path)) {
                respond(socket, 200, status(query.contains("lite=1")));
            } else if ("GET".equals(method) && "/command-pack".equals(path)) {
                // Pack de comandos servido na LAN, sem Render: leitura
                // de cliente pareado (escopo status), hash no corpo.
                respond(socket, 200, CommandPackStore.active(appContext));
            } else if ("GET".equals(method) && "/apps".equals(path)) {
                respond(socket, 200, apps(query.contains("lite=1")));
            } else if ("GET".equals(method) && "/remote/version".equals(path)) {
                respond(socket, 200, remoteVersion());
            } else if ("GET".equals(method) && "/remote/apk".equals(path)) {
                serveRemoteApk(socket);
            } else if ("GET".equals(method) && "/viewer".equals(path)) {
                respondHtml(socket, viewerHtml(presented));
            } else if ("GET".equals(method) && "/laser".equals(path)) {
                respondHtml(socket, laserHtml(presented));
            } else if ("POST".equals(method) && "/laser/move".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                boolean shown = acceptLaserPacket(req)
                        ? LaserCursor.move(appContext,
                                req.optDouble("x", 0.5),
                                req.optDouble("y", 0.5),
                                req.optDouble("smooth", 55.0))
                        : LaserCursor.isShowing();
                JSONObject o = new JSONObject();
                o.put("ok", shown);
                if (!shown) o.put("error", "overlay_permission_missing");
                respond(socket, 200, o);
            } else if ("POST".equals(method) && "/laser/click".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                respond(socket, 200, laserClick(req.optBoolean("dry", false)));
            } else if ("POST".equals(method) && "/laser/hide".equals(path)) {
                LaserCursor.hide(appContext);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("laser_showing", false);
                respond(socket, 200, o);
            } else if ("GET".equals(method) && "/stream.mjpg".equals(path)) {
                streamMjpeg(socket);
            } else if ("GET".equals(method) && "/capture.jpg".equals(path)) {
                byte[] jpeg = CaptureManager.lastJpeg();
                if (!CaptureManager.isActive() || jpeg == null) {
                    respond(socket, 409, error("capture_not_authorized_or_no_frame"));
                } else {
                    OutputStream os = socket.getOutputStream();
                    os.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpeg.length
                            + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.write(jpeg);
                    os.flush();
                }
            } else if ("GET".equals(method) && "/capture.png".equals(path)) {
                byte[] png = CaptureManager.lastPng();
                if (!CaptureManager.isActive() || png == null) {
                    respond(socket, 409, error("capture_not_authorized_or_no_frame"));
                } else {
                    OutputStream os = socket.getOutputStream();
                    os.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n"
                            + "Content-Length: " + png.length
                            + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    os.write(png);
                    os.flush();
                }
            } else if ("GET".equals(method) && "/packages".equals(path)) {
                respond(socket, 200, packages());
            } else if ("GET".equals(method) && "/files".equals(path)) {
                respond(socket, 200, files(query));
            } else if ("GET".equals(method) && "/file".equals(path)) {
                downloadFile(socket, query);
            } else if ("GET".equals(method) && "/logs".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("log", State.logTail(appContext, 200));
                respond(socket, 200, o);
            } else if ("POST".equals(method) && "/upload".equals(path)) {
                respond(socket, 200, upload(in, query, lenHeader));
            } else if ("POST".equals(method) && "/shell/open".equals(path)) {
                ShellSession sh = ShellSession.open(appContext);
                JSONObject o = new JSONObject();
                o.put("ok", true); o.put("session", sh.id);
                o.put("uid", android.os.Process.myUid());
                respond(socket, 200, o);
            } else if ("POST".equals(method) && "/shell/input".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                ShellSession sh = ShellSession.get(req.optString("session", ""));
                if (sh == null || !sh.alive()) {
                    respond(socket, 404, error("session_not_found"));
                } else {
                    sh.write(req.optString("text", ""));
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("session", sh.id);
                    respond(socket, 200, o);
                }
            } else if ("GET".equals(method) && "/shell/output".equals(path)) {
                java.util.Map<String,String> qq = parseQuery(query);
                ShellSession sh = ShellSession.get(qq.get("session"));
                if (sh == null) {
                    respond(socket, 404, error("session_not_found"));
                } else {
                    long off = 0;
                    try { off = Long.parseLong(qq.getOrDefault("offset", "0")); }
                    catch (Exception ignored) {}
                    Object[] r = sh.readSince(off);
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("session", sh.id);
                    o.put("alive", sh.alive());
                    o.put("output", (String) r[0]);
                    o.put("next_offset", (Long) r[1]);
                    respond(socket, 200, o);
                }
            } else if ("POST".equals(method) && "/shell/close".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                ShellSession sh = ShellSession.get(req.optString("session", ""));
                if (sh != null) sh.close(appContext);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                respond(socket, 200, o);
            } else if ("POST".equals(method) && "/exec".equals(path)) {
                JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
                String cmd = req.optString("cmd", "");
                if (cmd.isEmpty() || cmd.length() > 8000) {
                    respond(socket, 400, error("bad_cmd"));
                } else {
                    State.log(appContext, "exec len=" + cmd.length());
                    ShellSession.JSONObjectExec r = ShellSession.exec(
                            appContext, cmd, req.optInt("timeout", 30));
                    JSONObject o = new JSONObject();
                    o.put("ok", !r.timedOut);
                    o.put("exit_code", r.exitCode);
                    o.put("timed_out", r.timedOut);
                    o.put("output", r.output);
                    respond(socket, 200, o);
                }
            } else if ("POST".equals(method)
                    && "/voice/presence".equals(path)) {
                respond(socket, 200, voicePresence(body));
            } else if ("GET".equals(method)
                    && "/voice/queue".equals(path)) {
                JSONObject queued = voiceQueuePoll();
                if (queued == null) {
                    respondNoContent(socket, VoiceSpeaker.stopSeq());
                } else {
                    respond(socket, 200, queued);
                }
            } else if ("POST".equals(method)
                    && "/voice/done".equals(path)) {
                respond(socket, 200, voiceDone(body));
            } else if ("POST".equals(method)
                    && "/voice/audio".equals(path)) {
                voiceAudio(socket, in, headers, lenHeader);
            } else if ("POST".equals(method) && "/cmd".equals(path)) {
                // Trace da rota de dono: acao de maintenance grava
                // resultado e latencia, sem argumentos nem token.
                boolean maint = scopes != null
                        && scopes.contains("maintenance");
                long t0 = System.currentTimeMillis();
                JSONObject r = command(body, owner, scopes, presented);
                if (maint) {
                    try {
                        String act = new JSONObject(
                                body.isEmpty() ? "{}" : body)
                                .optString("action", "");
                        AgentAccess.recordMaintenanceTrace(appContext,
                                act, r.optBoolean("ok"),
                                r.optString("error", ""),
                                System.currentTimeMillis() - t0);
                    } catch (Exception ignored) { }
                }
                respond(socket, 200, r);
            } else {
                respond(socket, 404, error("not_found"));
            }
        } catch (Exception e) {
            try {
                keepAliveResponse.set(false);
                respond(socket, 500, error("internal"));
            } catch (Exception ignored) {
            }
            return false;
        }
        return keep;
    }


    private synchronized boolean acceptLaserPacket(JSONObject req) {
        String session = req.optString("session", "");
        long seq = req.optLong("seq", -1L);
        if (seq < 0) return true;
        if (!session.equals(lastLaserSession)) {
            lastLaserSession = session;
            lastLaserSeq = -1L;
        }
        if (seq <= lastLaserSeq) return false;
        lastLaserSeq = seq;
        return true;
    }

    /**
     * Minimal RFC6455 server for the laser page (v4.24). The phone
     * sends move packets as text frames and never waits for an ack:
     * with one fetch in flight, even a keep-alive HTTPS round trip
     * (measured 80-155 ms here) capped the packet rate and made the
     * target stale. One TLS handshake, then fire-and-forget frames
     * with a sequence guard; POST /laser/move stays as fallback.
     */
    private void laserWebSocket(Socket socket, InputStream in,
            Map<String, String> headers) throws Exception {
        String key = headers.get("sec-websocket-key");
        if (key == null) {
            respond(socket, 400, error("websocket_key_missing"));
            return;
        }
        String accept = android.util.Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest(
                        (key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.UTF_8)),
                android.util.Base64.NO_WRAP);
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.flush();
        socket.setSoTimeout(30000);
        byte[] header = new byte[2];
        while (true) {
            if (!readFully(in, header, 2)) return;
            int opcode = header[0] & 0x0F;
            boolean masked = (header[1] & 0x80) != 0;
            long len = header[1] & 0x7F;
            if (len == 126) {
                byte[] ext = new byte[2];
                if (!readFully(in, ext, 2)) return;
                len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
            } else if (len == 127) {
                byte[] ext = new byte[8];
                if (!readFully(in, ext, 8)) return;
                len = 0;
                for (byte b : ext) len = (len << 8) | (b & 0xFF);
            }
            if (len < 0 || len > 8192) return;
            byte[] mask = new byte[4];
            if (masked && !readFully(in, mask, 4)) return;
            byte[] payload = new byte[(int) len];
            if (len > 0 && !readFully(in, payload, (int) len)) return;
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            if (opcode == 8) return; // close
            if (opcode == 9) { // ping -> pong
                writeWsFrame(os, 10, payload);
                continue;
            }
            if (opcode != 1) continue;
            try {
                JSONObject req = new JSONObject(
                        new String(payload, StandardCharsets.UTF_8));
                if ("click".equals(req.optString("action", ""))) {
                    JSONObject result =
                            laserClick(req.optBoolean("dry", false));
                    writeWsFrame(os, 1, result.toString()
                            .getBytes(StandardCharsets.UTF_8));
                } else if (acceptLaserPacket(req)) {
                    LaserCursor.move(appContext,
                            req.optDouble("x", 0.5),
                            req.optDouble("y", 0.5),
                            req.optDouble("smooth", 55.0));
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] buf, int n)
            throws Exception {
        int read = 0;
        while (read < n) {
            int r = in.read(buf, read, n - read);
            if (r < 0) return false;
            read += r;
        }
        return true;
    }

    private static void writeWsFrame(OutputStream os, int opcode,
            byte[] payload) throws Exception {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        if (payload.length < 126) {
            frame.write(payload.length);
        } else {
            frame.write(126);
            frame.write((payload.length >> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        }
        frame.write(payload);
        synchronized (os) {
            os.write(frame.toByteArray());
            os.flush();
        }
    }

    /** Reads headers byte-by-byte so body bytes are never over-consumed. */
    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (buf.size() > 16384) return null;
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (matched == 4) break;
        }
        if (buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private JSONObject status(boolean lite) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("time_ms", System.currentTimeMillis());
        o.put("ip", localIp());
        o.put("port", PORT);
        o.put("launcher_foreground", MainActivity.isForeground());
        o.put("message", State.message(appContext));
        o.put("pending_request", State.pendingRequest(appContext));
        o.put("approval_kind", State.approvalKind(appContext));
        o.put("approval_package", State.approvalPackage(appContext));
        o.put("approval_label", State.approvalLabel(appContext));
        o.put("approval_status", State.approvalStatus(appContext));
        o.put("approval_ts", State.approvalTs(appContext));
        o.put("last_open_app", State.lastOpen(appContext));
        o.put("last_open_app_ts", State.lastOpenTs(appContext));
        o.put("remote_test_last", State.remoteTest(appContext));
        o.put("remote_test_last_ts", State.remoteTestTs(appContext));
        o.put("overlay_showing", OverlayHud.isShowing());
        o.put("overlay_handle_showing", OverlayHud.isHandleShowing());
        o.put("overlay_entry", "handle_pill_top_right+menu_key+home_atalhos");
        o.put("home_footer_sections", "arquivos,configuracoes,projetor,aplicativos,ferramentas");
        o.put("laser_showing", LaserCursor.isShowing());
        o.put("udp_remote_port", UDP_PORT);
        o.put("udp_remote_packets", udpPackets);
        o.put("udp_remote_executed", udpExecuted);
        // Status nao mente por flag velha (31/12/2026): helper
        // vivo pelo watchdog constava morto porque a flag so
        // mudava num helperSend. Sem ACK recente, ping vivo.
        if (!helperAlive || System.currentTimeMillis()
                - helperLastAckTs > 15000L) {
            boolean pong = InputHelperBootstrap.pingHelper(appContext);
            helperAlive = pong;
            if (pong) {
                helperLastAckTs = System.currentTimeMillis();
                helperLastError = "";
            }
        }
        o.put("input_helper_alive", helperAlive);
        o.put("input_helper_last_ack_ts", helperLastAckTs);
        o.put("input_helper_last_inject_ms", helperLastInjectMs);
        o.put("input_helper_bootstrap", InputHelperBootstrap.lastResult());
        o.put("input_helper_bootstrap_ts",
                State.helperBootstrapTs(appContext));
        o.put("input_helper_bootstrap_attempts",
                State.helperBootstrapAttempts(appContext));
        o.put("input_helper_bootstrap_sent",
                InputHelperBootstrap.lastSent());
        o.put("input_helper_bootstrap_alive",
                InputHelperBootstrap.lastAlive());
        o.put("input_helper_bootstrap_key_ok",
                InputHelperBootstrap.lastKeyOk());
        o.put("input_helper_auth", true);
        o.put("input_helper_last_error", helperLastError);
        o.put("button_trace_tail", State.buttonTraceTail(appContext, 30));
        o.put("maintenance_route_live",
                AgentAccess.liveMaintenanceClient(appContext));
        o.put("launcher_update_status",
                LauncherUpdater.status(appContext));
        o.put("launcher_update_busy", LauncherUpdater.isBusy());
        LauncherUpdate.Offer updateOffer =
                LauncherUpdater.offer(appContext);
        o.put("launcher_update_available", LauncherUpdate.isNewer(
                updateOffer,
                LauncherUpdater.currentVersionCode(appContext)));
        if (updateOffer != null) {
            o.put("launcher_offer_version_code",
                    updateOffer.versionCode);
            o.put("launcher_offer_version_name",
                    updateOffer.versionName);
        }
        o.put("launcher_rollback_offered",
                LauncherUpdater.rollbackOffered(appContext));
        o.put("launcher_previous_version_code",
                LauncherUpdater.previousVersionCode(appContext));
        o.put("maintenance_trace_tail",
                AgentAccess.maintenanceTraceTail(appContext, 30));
        try {
            o.put("adb_pubkey", AdbAuth.adbPublicKey(appContext));
        } catch (Exception ignored) {}
        o.put("adb_bind", InputHelperBootstrap.lastResult());
        o.put("laser_auto_hide_ms", LaserCursor.AUTO_HIDE_MS);
        o.put("laser_x", LaserCursor.x());
        o.put("laser_y", LaserCursor.y());
        o.put("laser_target_x", LaserCursor.targetX());
        o.put("laser_target_y", LaserCursor.targetY());
        o.put("overlay_permitted", Tools.canOverlay(appContext));
        o.put("capture_active", CaptureManager.isActive());
        o.put("transmit_active", CaptureManager.isActive());
        o.put("transmit_shortcut", "home+box");
        o.put("capture_frame_ts", CaptureManager.lastFrameTs());
        JSONObject adSkip = AdSkipper.statusJson(appContext);
        java.util.Iterator<String> adKeys = adSkip.keys();
        while (adKeys.hasNext()) {
            String k = adKeys.next();
            o.put(k, adSkip.opt(k));
        }
        JSONObject ytAuto = YoutubeAutoOpen.statusJson();
        java.util.Iterator<String> ytKeys = ytAuto.keys();
        while (ytKeys.hasNext()) {
            String k = ytKeys.next();
            o.put(k, ytAuto.opt(k));
        }
        // Voz (v4.75): estado do agente + presenca/rota/fila da
        // fala sintetizada no Remote (sem TTS local no HY320).
        long voiceNow = System.currentTimeMillis();
        o.put("agent_state",
                VoiceSpeaker.STATES.current(voiceNow).wire);
        o.put("agent_state_since_ms", VoiceSpeaker.STATES.sinceMs());
        o.put("agent_state_reason", VoiceSpeaker.STATES.reason());
        JSONObject voiceStatus = VoiceSpeaker.statusJson(appContext);
        o.put("voice", voiceStatus);
        o.put("voice_tts", voiceStatus);
        o.put("ime_active", JarvisIme.isActive());
        o.put("can_install", Tools.canInstall(appContext));
        o.put("version", versionCode());
        o.put("version_name", versionName());
        o.put("agent_embedded", true);
        o.put("shell_sessions", ShellSession.count());
        o.put("service_uptime_ms", System.currentTimeMillis() - STARTED_TS);
        o.put("device_uptime_ms", SystemClock.elapsedRealtime());
        o.put("model", Build.MODEL);
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("android_release", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("build_fingerprint", Build.FINGERPRINT);
        o.put("uid", android.os.Process.myUid());
        o.put("home_default", isHomeDefault());
        o.put("usage_access", Tools.hasUsageAccess(appContext));
        boolean deviceAdmin = Tools.isDeviceAdmin(appContext);
        o.put("device_owner", Tools.isDeviceOwner(appContext));
        o.put("device_admin", deviceAdmin);
        o.put("product_mode", State.productMode(appContext));
        o.put("paired_clients",
                AgentAccess.livePairedClients(appContext));
        o.put("interactive", Tools.isInteractive(appContext));
        // Standby/wake: v4.21 blank overlay + brightness 0 (no
        // lockNow, which desynchronised the ChipTrip lamp MCU);
        // legacy wake fallback via screen wake lock + WakeActivity.
        o.put("standby_supported", PowerControl.standbySupported(appContext));
        o.put("standby_mode", State.standbyMode(appContext));
        o.put("blank_overlay_showing", BlankOverlay.isShowing());
        o.put("system_brightness", ProjectorTools.systemBrightness(appContext));
        o.put("wake_supported", PowerControl.wakeSupported(appContext));
        o.put("power_state", State.powerState(appContext));
        o.put("power_state_ts", State.powerTs(appContext));
        o.put("power_last_action", State.powerLastAction(appContext));
        o.put("power_last_result", State.powerLastResult(appContext));
        o.put("keyguard_locked", PowerControl.keyguardLocked(appContext));
        o.put("keyguard_secure", PowerControl.keyguardSecure(appContext));
        o.put("keyguard_no_unlock_desired",
                State.keyguardNoUnlockDesired(appContext));
        o.put("keyguard_disabled_policy_result",
                State.keyguardPolicyResult(appContext));
        o.put("keyguard_disabled_policy_ts",
                State.keyguardPolicyTs(appContext));
        o.put("wake_dismiss_result",
                State.wakeDismissResult(appContext));
        o.put("wake_dismiss_ts", State.wakeDismissTs(appContext));
        o.put("wake_dismiss_verified",
                PowerControl.dismissVerified(appContext));
        o.put("wake_effective_brightness",
                PowerControl.effectiveBrightness(appContext));
        o.put("wake_brightness_verified",
                PowerControl.brightnessVerified(appContext));
        o.put("wake_verified", State.wakeVerified(appContext));
        o.put("wake_verified_ts", State.wakeVerifiedTs(appContext));
        o.put("partial_wake_lock_held", PowerControl.partialLockHeld());
        o.put("wifi_lock_held", PowerControl.wifiLockHeld());
        o.put("screen_wake_lock_held", PowerControl.screenLockHeld());
        o.put("network_keepalive_armed",
                PowerControl.partialLockHeld()
                        && PowerControl.wifiLockHeld());
        o.put("power_rollback",
                "wake action or physical power button");
        // Account total is unknown to an ordinary app: without the
        // runtime GET_ACCOUNTS grant and authenticator visibility the
        // list comes back empty even when accounts exist (v4.3 reported
        // 0 with two accounts present). Never report 0 as absence.
        o.put("account_count", org.json.JSONObject.NULL);
        o.put("account_count_known", false);
        o.put("account_visibility", Tools.accountVisibility(appContext));
        o.put("visible_account_count", Tools.visibleAccountCount(appContext));
        org.json.JSONArray accountTypes = new org.json.JSONArray();
        for (String t : Tools.accountTypes(appContext)) accountTypes.put(t);
        o.put("visible_account_types", accountTypes);
        o.put("account_types", accountTypes);
        try { o.put("bluetooth", BluetoothControl.status(appContext)); }
        catch (Exception e) { o.put("bluetooth_error", e.getClass().getSimpleName()); }
        o.put("agent_paused", State.agentPaused(appContext));
        o.put("capture_session_expires_ts",
                CaptureManager.sessionExpiresTs());
        o.put("a11y_connected", JarvisAccessibilityService.isConnected());
        o.put("a11y_paused", State.a11yPaused(appContext));
        o.put("a11y_blocked_packages_count",
                State.a11yBlockedPackages(appContext).size());
        o.put("a11y_kill_switch_packages_count",
                State.a11yKillSwitchPackages(appContext).size());
        o.put("a11y_screenshot_retention", "none_returned_only");
        if (lite) return o;
        o.put("projector", ProjectorTools.statusJson(appContext));
        java.util.List<AppCatalog.AppEntry> catalog =
                AppCatalog.list(appContext, false);
        o.put("apps_count", catalog.size());
        org.json.JSONArray appLabels = new org.json.JSONArray();
        org.json.JSONArray appPackages = new org.json.JSONArray();
        for (AppCatalog.AppEntry app : catalog) {
            appLabels.put(app.label);
            appPackages.put(app.packageName);
        }
        o.put("app_labels", appLabels);
        o.put("app_packages", appPackages);
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            o.put("free_bytes", fs.getAvailableBytes());
            o.put("total_bytes", fs.getTotalBytes());
        } catch (Exception ignored) {
        }
        try {
            ActivityManager am = (ActivityManager)
                    appContext.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            o.put("avail_ram_bytes", mi.availMem);
            o.put("total_ram_bytes", mi.totalMem);
        } catch (Exception ignored) {
        }
        return o;
    }

    private JSONObject apps(boolean lite) throws Exception {
        // lite=1 is the Remote catalog route: label/package only.
        // Full /status and sized /apps were slow enough on the HY320
        // to blow the phone read timeout and leave Editar empty.
        JSONArray arr = new JSONArray();
        JSONArray labels = new JSONArray();
        JSONArray packages = new JSONArray();
        for (AppCatalog.AppEntry app : AppCatalog.list(appContext, false)) {
            JSONObject o = new JSONObject();
            o.put("label", app.label);
            o.put("package", app.packageName);
            o.put("activity", app.activityName);
            if (!lite) {
                o.put("apk_bytes", Tools.apkBytes(appContext, app.packageName));
                o.put("total_bytes", Tools.totalBytes(appContext, app.packageName));
            }
            arr.put(o);
            labels.put(app.label);
            packages.put(app.packageName);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("count", arr.length());
        out.put("apps", arr);
        out.put("app_labels", labels);
        out.put("app_packages", packages);
        out.put("lite", lite);
        return out;
    }

    private JSONObject command(String body, boolean callerOwner,
            java.util.Set<String> scopes, String presented)
            throws Exception {
        JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
        String action = req.optString("action", "");
        State.log(appContext, "cmd " + action);
        JSONObject out = new JSONObject();
        out.put("action", action);

        if ("agent_pause".equals(action) || "agent_stop".equals(action)) {
            State.setAgentPaused(appContext, true);
            CaptureManager.stop();
            VoiceSpeaker.stop(appContext);
            JarvisAccessibilityService.stopAutomation(appContext);
            State.log(appContext, action + " by_command");
            out.put("ok", true);
            out.put("agent_paused", true);
            out.put("capture_active", CaptureManager.isActive());
        } else if ("agent_resume".equals(action)) {
            State.setAgentPaused(appContext, false);
            State.setA11yPaused(appContext, false);
            State.log(appContext, "agent_resume by_command");
            out.put("ok", true);
            out.put("agent_paused", false);
        } else if ("agent_status".equals(action)) {
            out.put("ok", true);
            out.put("agent_paused", State.agentPaused(appContext));
            out.put("capture_active", CaptureManager.isActive());
            out.put("capture_session_expires_ts",
                    CaptureManager.sessionExpiresTs());
            out.put("a11y_connected",
                    JarvisAccessibilityService.isConnected());
            out.put("a11y_paused", State.a11yPaused(appContext));
        } else if (State.agentPaused(appContext)
                && !"ping".equals(action)
                && !"capture_stop".equals(action)
                && !"voice_stop".equals(action)
                && !"a11y_stop".equals(action)
                && !"a11y_pause".equals(action)
                && !"a11y_status".equals(action)) {
            // Freio global: nada de input/captura/fala/abrir app ate
            // agent_resume explicito. Status/ping/paradas continuam.
            out.put("ok", false);
            out.put("error", "agent_paused");
            out.put("agent_paused", true);
        } else if ("command_pack_update".equals(action)) {
            // Escrita do pack so maintenance/admin (scopeForAction):
            // valida esquema+hash e so aceita versao maior.
            String err = CommandPackStore.update(appContext,
                req.optInt("version", 0), req.optJSONObject("payload"),
                req.optString("payload_sha256", ""));
            out.put("ok", err == null);
            if (err != null) out.put("error", err);
            out.put("pack_version",
                CommandPackStore.active(appContext).optInt("version", 0));
        } else if ("ping".equals(action)) {
            out.put("ok", true);
            out.put("pong", true);
        } else if ("open_app".equals(action)) {
            String pkg = req.optString("package", "");
            AppCatalog.AppEntry app = AppCatalog.findByPackage(appContext, pkg);
            if (app == null) {
                out.put("ok", false);
                out.put("error", "package_not_launchable");
            } else {
                boolean wasForeground = MainActivity.isForeground();
                String mode = MainActivity.dispatchOpenApp(appContext, app);
                boolean launched = mode != null;
                out.put("ok", launched);
                out.put("dispatched", launched);
                out.put("confirmed", false);
                out.put("confirmation", launched
                        ? "pending_foreground_transition" : "launch_failed");
                out.put("dispatch_mode", mode == null ? "failed" : mode);
                out.put("package", app.packageName);
                out.put("label", app.label);
                out.put("launcher_was_foreground", wasForeground);
                out.put("last_open_app", State.lastOpen(appContext));
                if (!launched) out.put("error", "launch_failed");
            }
        } else if ("open_youtube_playlist".equals(action)) {
            String url = req.optString("url", "").trim();
            boolean valid = url.matches(
                    "https://www\\.youtube\\.com/playlist\\?list="
                            + "[A-Za-z0-9_-]{10,64}");
            if (!valid) {
                out.put("ok", false);
                out.put("error", "invalid_playlist_url");
            } else {
                String mode = MainActivity
                        .dispatchOpenYoutubePlaylist(appContext, url);
                if (mode != null) {
                    YoutubeAutoOpen.start(appContext, url,
                            "Músicas boas");
                }
                out.put("ok", mode != null);
                out.put("dispatched", mode != null);
                out.put("dispatch_mode", mode == null ? "failed" : mode);
                out.put("label", "Músicas boas");
                if (mode == null) out.put("error", "launch_failed");
            }
        } else if ("open_link".equals(action)) {
            String url = req.optString("url", "").trim();
            String label = sanitize(req.optString("label", "Link"));
            if (label.isEmpty()) label = "Link";
            if (label.length() > 60) label = label.substring(0, 60);
            String target = req.optString("package", "").trim();
            boolean chooser = req.optBoolean("chooser", false);
            boolean resolveOnly = req.optBoolean("resolve", false);
            String query = sanitize(req.optString("query", ""));
            if (query.length() > 120) query = query.substring(0, 120);
            // Target may arrive as app name ("YouCine") or package.
            AppCatalog.AppEntry targetApp = null;
            if (!target.isEmpty()) {
                targetApp = AppCatalog.findByPackage(appContext, target);
                if (targetApp == null) {
                    String needle = target.toLowerCase(
                            java.util.Locale.ROOT);
                    for (AppCatalog.AppEntry app
                            : AppCatalog.list(appContext, false)) {
                        if (app.label.toLowerCase(java.util.Locale.ROOT)
                                .contains(needle)) {
                            targetApp = app;
                            break;
                        }
                    }
                }
            }
            android.net.Uri uri = android.net.Uri.parse(url);
            String scheme = uri.getScheme() == null ? ""
                    : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            boolean validUrl = !url.isEmpty() && url.length() <= 2048
                    && scheme.matches("[a-z][a-z0-9+.-]{1,30}")
                    && !"intent".equals(scheme) && !"file".equals(scheme)
                    && !"content".equals(scheme)
                    && !"javascript".equals(scheme)
                    && !"data".equals(scheme)
                    && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getUserInfo() == null
                    && (!"https".equals(scheme) && !"http".equals(scheme)
                            || uri.getHost().contains("."));
            org.json.JSONArray handlers = new org.json.JSONArray();
            if (validUrl) {
                for (String h : MainActivity.linkHandlers(
                        appContext, url)) {
                    int bar = h.indexOf('|');
                    JSONObject hj = new JSONObject();
                    hj.put("package", bar < 0 ? h : h.substring(0, bar));
                    hj.put("label", bar < 0 ? h : h.substring(bar + 1));
                    handlers.put(hj);
                }
            }
            out.put("handlers", handlers);
            out.put("chooser", chooser);
            if (resolveOnly) {
                out.put("ok", validUrl);
                out.put("dispatched", false);
                out.put("dispatch_mode", "resolve_only");
                if (!validUrl) out.put("error", "invalid_link_url");
                return out;
            }
            String mode = null;
            if (validUrl) {
                mode = MainActivity.dispatchOpenLink(appContext, url,
                        label, targetApp == null ? ""
                                : targetApp.packageName, chooser);
                if (mode != null) mode = chooser ? mode
                        : "deep_link_" + mode;
                if (mode != null && !chooser && isYoutubeUrl(url)) {
                    YoutubeAutoOpen.start(appContext, url, label);
                }
            }
            if (mode == null && targetApp != null) {
                // Fallback proven necessary on YouCine/Cinegato: they
                // expose no VIEW/SEARCH intent filter, so open the app
                // and drive its search (SEARCH key + typed query).
                String opened = MainActivity.dispatchOpenApp(
                        appContext, targetApp);
                if (opened != null) {
                    mode = query.isEmpty() ? "app_only"
                            : "app_plus_search";
                    if (!query.isEmpty()) {
                        final String q = query;
                        new Thread(new Runnable() {
                            @Override public void run() {
                                try {
                                    Thread.sleep(3500L);
                                    if (!helperSend("KEY 84")) {
                                        InputHelperBootstrap.adbReserve(
                                                appContext,
                                                "input keyevent 84");
                                    }
                                    Thread.sleep(900L);
                                    if (!JarvisIme.sendText(q)) {
                                        helperSend("TEXT "
                                                + android.util.Base64
                                                .encodeToString(q.getBytes(
                                                StandardCharsets.UTF_8),
                                                android.util.Base64.NO_WRAP));
                                    }
                                    Thread.sleep(600L);
                                    if (!helperSend("KEY 66")) {
                                        InputHelperBootstrap.adbReserve(
                                                appContext,
                                                "input keyevent 66");
                                    }
                                } catch (Exception ignored) {}
                            }
                        }, "jarvis-shortcut-search").start();
                    }
                }
            }
            out.put("ok", mode != null);
            out.put("dispatched", mode != null);
            out.put("dispatch_mode", mode == null ? "failed" : mode);
            out.put("label", label);
            if (targetApp != null) {
                out.put("package", targetApp.packageName);
            }
            if (mode == null) {
                out.put("error", validUrl || targetApp != null
                        ? "no_app_for_link" : "invalid_link_url");
            }
        } else if ("home".equals(action)) {
            boolean shown = MainActivity.bringToFront(appContext, "home");
            out.put("ok", shown);
            if (!shown) out.put("error", "home_failed");
        } else if ("message".equals(action)) {
            String text = sanitize(req.optString("text", ""));
            State.setMessage(appContext, text);
            out.put("ok", true);
            out.put("shown_on_hud", MainActivity.isForeground());
        } else if ("clear_message".equals(action)) {
            State.setMessage(appContext, "");
            out.put("ok", true);
        } else if ("request".equals(action)) {
            // Irreversible/privileged actions: register only and bring Jarvis
            // to the front so the user sees the pending request on the
            // projector itself. Nothing executes here.
            String kind = sanitize(req.optString("kind", "unspecified"));
            String detail = sanitize(req.optString("detail", ""));
            String text = detail.isEmpty() ? kind : kind + ": " + detail;
            State.setPendingRequest(appContext, text);
            boolean shown = MainActivity.bringToFront(appContext, "home");
            out.put("ok", true);
            out.put("status", "pending_approval");
            out.put("executed", false);
            out.put("jarvis_brought_front", shown);
        } else if ("clear_request".equals(action)) {
            State.setPendingRequest(appContext, "");
            State.clearApproval(appContext);
            out.put("ok", true);
        } else if ("hud_show".equals(action)) {
            boolean shown = OverlayHud.show(appContext);
            State.setOverlayEnabled(appContext, shown);
            out.put("ok", shown);
            if (!shown) out.put("error", "overlay_permission_missing");
        } else if ("hud_hide".equals(action)) {
            // Collapses to the corner pill, keeping the way back in.
            OverlayHud.hide(appContext);
            State.setOverlayEnabled(appContext, false);
            out.put("ok", true);
            out.put("overlay_handle_showing", true);
        } else if ("hud_toggle".equals(action)) {
            boolean shown = OverlayHud.toggle(appContext);
            State.setOverlayEnabled(appContext, shown);
            out.put("ok", true);
            out.put("overlay_showing", shown);
        } else if ("laser_show".equals(action)) {
            boolean shown = LaserCursor.show(appContext);
            out.put("ok", shown);
            out.put("laser_showing", LaserCursor.isShowing());
            if (!shown) out.put("error", "overlay_permission_missing");
        } else if ("laser_hide".equals(action)) {
            LaserCursor.hide(appContext);
            out.put("ok", true);
            out.put("laser_showing", false);
        } else if ("laser_move".equals(action)) {
            boolean shown = LaserCursor.move(appContext,
                    req.optDouble("x", 0.5), req.optDouble("y", 0.5),
                    req.optDouble("smooth", 55.0));
            out.put("ok", shown);
            out.put("x", LaserCursor.x());
            out.put("y", LaserCursor.y());
            out.put("target_x", LaserCursor.targetX());
            out.put("target_y", LaserCursor.targetY());
            if (!shown) out.put("error", "overlay_permission_missing");
        } else if ("laser_click".equals(action)) {
            JSONObject click = laserClick(req.optBoolean("dry", false));
            java.util.Iterator<String> keys = click.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                out.put(k, click.opt(k));
            }
        } else if ("keyguard_status".equals(action)
                || "keyguard_disable".equals(action)
                || "keyguard_enable".equals(action)) {
            // No-unlock policy (v4.45): disable is the permanent
            // default; enable is the explicit reversible rollback.
            boolean applied = true;
            if ("keyguard_disable".equals(action)) {
                applied = PowerControl.setNoUnlock(
                        appContext, true, "lan");
            } else if ("keyguard_enable".equals(action)) {
                applied = PowerControl.setNoUnlock(
                        appContext, false, "lan-rollback");
            }
            out.put("ok", applied);
            out.put("executed", !"keyguard_status".equals(action));
            out.put("device_owner", Tools.isDeviceOwner(appContext));
            out.put("keyguard_locked",
                    PowerControl.keyguardLocked(appContext));
            out.put("keyguard_secure",
                    PowerControl.keyguardSecure(appContext));
            out.put("keyguard_no_unlock_desired",
                    State.keyguardNoUnlockDesired(appContext));
            out.put("keyguard_disabled_policy_result",
                    State.keyguardPolicyResult(appContext));
            out.put("rollback",
                    "keyguard_enable restores the unlock screen");
            if (!applied) out.put("error", "setKeyguardDisabled_refused");
        } else if ("standby".equals(action)) {
            // v4.21: standby blank — overlay preto + brilho 0 +
            // timeout máximo, Android/rede acordados, sem lockNow
            // (dessincronizava a lâmpada ChipTrip). dry nunca
            // apaga; execução real exige confirm=true explícito.
            boolean dry = req.optBoolean("dry", false);
            boolean confirm = req.optBoolean("confirm", false);
            boolean admin = PowerControl.standbySupported(appContext);
            out.put("dry", dry);
            out.put("confirm_required", true);
            out.put("device_admin", admin);
            out.put("device_owner", Tools.isDeviceOwner(appContext));
            out.put("interactive", Tools.isInteractive(appContext));
            out.put("standby_supported", admin);
            out.put("wake_supported",
                    PowerControl.wakeSupported(appContext));
            out.put("power_state", State.powerState(appContext));
            out.put("partial_wake_lock_held",
                    PowerControl.partialLockHeld());
            out.put("wifi_lock_held", PowerControl.wifiLockHeld());
            if (dry) {
                out.put("ok", true);
                out.put("executed", false);
                out.put("would_lock", false);
                out.put("would_blank", admin);
                out.put("standby_mode", "blank");
                out.put("would_acquire_partial_wake_lock", admin);
                out.put("would_keep_network", admin);
                out.put("rollback", "wake action");
                State.log(appContext, "standby dry would_blank=" + admin);
            } else if (!confirm) {
                out.put("ok", false);
                out.put("executed", false);
                out.put("error", "confirmation_required");
                State.log(appContext,
                        "standby refused confirmation_required");
            } else {
                String result = PowerControl.standby(appContext, "lan");
                boolean executed = "ok".equals(result);
                out.put("ok", executed);
                out.put("executed", executed);
                out.put("power_state", State.powerState(appContext));
                out.put("power_last_result",
                        State.powerLastResult(appContext));
                out.put("partial_wake_lock_held",
                        PowerControl.partialLockHeld());
                out.put("wifi_lock_held", PowerControl.wifiLockHeld());
                out.put("network_keepalive_armed",
                        PowerControl.partialLockHeld()
                                && PowerControl.wifiLockHeld());
                out.put("rollback", "wake action");
                if (!executed) out.put("error", result);
            }
        } else if ("wake".equals(action)) {
            // Rollback do standby: screen wake lock + WakeActivity
            // transitória, sem trazer a Home do Jarvis para frente.
            // Já acordado = no-op, nunca interrompe vídeo tocando.
            boolean dry = req.optBoolean("dry", false);
            out.put("dry", dry);
            out.put("device_admin", Tools.isDeviceAdmin(appContext));
            out.put("device_owner", Tools.isDeviceOwner(appContext));
            out.put("interactive", Tools.isInteractive(appContext));
            out.put("keyguard_locked",
                    PowerControl.keyguardLocked(appContext));
            out.put("wake_supported",
                    PowerControl.wakeSupported(appContext));
            out.put("power_state", State.powerState(appContext));
            if (dry) {
                out.put("ok", true);
                out.put("executed", false);
                out.put("would_wake",
                        PowerControl.wakeSupported(appContext));
                out.put("already_interactive",
                        Tools.isInteractive(appContext)
                                && !PowerControl.keyguardLocked(
                                        appContext));
                State.log(appContext, "wake dry");
            } else {
                String result = PowerControl.wake(appContext, "lan");
                boolean executed = "ok".equals(result);
                out.put("ok", executed);
                out.put("executed", executed);
                out.put("confirmed_interactive",
                        Tools.isInteractive(appContext)
                                && !PowerControl.keyguardLocked(
                                        appContext));
                out.put("wake_dismiss_result",
                        State.wakeDismissResult(appContext));
                out.put("confirmed_dismiss",
                        PowerControl.dismissVerified(appContext));
                out.put("wake_effective_brightness",
                        PowerControl.effectiveBrightness(appContext));
                out.put("confirmed_brightness",
                        PowerControl.brightnessVerified(appContext));
                out.put("wake_verified",
                        State.wakeVerified(appContext));
                out.put("power_state", State.powerState(appContext));
                out.put("power_last_result",
                        State.powerLastResult(appContext));
                out.put("partial_wake_lock_held",
                        PowerControl.partialLockHeld());
                out.put("wifi_lock_held", PowerControl.wifiLockHeld());
                if (!executed) out.put("error", result);
            }
        } else if ("power_off".equals(action)) {
            // Power verdadeiro (Comandante, 30/12/2026): distinto do
            // standby blank. Escopo power, confirm=true explicito,
            // dry nunca desliga, repeticao na janela nao reinjeta.
            // Religar pode pedir botao fisico: quem chama avisa antes.
            boolean dry = req.optBoolean("dry", false);
            boolean confirm = req.optBoolean("confirm", false);
            out.put("dry", dry);
            out.put("confirm_required", true);
            out.put("power_state", State.powerState(appContext));
            if (dry) {
                out.put("ok", true);
                out.put("executed", false);
                out.put("would_power_off", true);
                State.log(appContext, "power_off dry");
            } else if (!confirm) {
                out.put("ok", false);
                out.put("executed", false);
                out.put("error", "confirmation_required");
                State.log(appContext, "power_off refused confirmation_required");
            } else if (System.currentTimeMillis() - lastPowerOffMs < 10000L) {
                out.put("ok", false);
                out.put("executed", false);
                out.put("error", "power_off_recently_sent");
                State.log(appContext, "power_off refused recently_sent");
            } else {
                boolean sent = helperSend("KEY 26");
                if (!sent) sent = InputHelperBootstrap.adbReserve(
                        appContext, "input keyevent 26");
                if (sent) lastPowerOffMs = System.currentTimeMillis();
                out.put("ok", sent);
                out.put("executed", sent);
                out.put("keycode", 26);
                out.put("inject_ms", helperLastInjectMs);
                if (!sent) out.put("error", "key_injection_failed");
                State.log(appContext, "power_off sent=" + sent);
            }
        } else if ("screen_toggle".equals(action)) {
            // Sleep do controle: blank reversivel liga/desliga pelo
            // estado real (overlay), nunca lockNow/POWER.
            boolean blanked = BlankOverlay.isShowing();
            String result = blanked
                    ? PowerControl.wake(appContext, "lan-screen-toggle")
                    : PowerControl.standby(appContext, "lan-screen-toggle");
            boolean executed = "ok".equals(result);
            out.put("ok", executed);
            out.put("executed", executed);
            out.put("screen", blanked ? "on" : "blank");
            out.put("power_state", State.powerState(appContext));
            if (!executed) out.put("error", result);
            State.log(appContext, "screen_toggle blanked=" + blanked
                    + " result=" + result);
        } else if ("key".equals(action)) {
            int code = JarvisIme.keyCodeFor(req.optString("key", ""));
            boolean sent = code > 0 && JarvisIme.sendKey(code);
            out.put("ok", sent);
            out.put("route", "ime");
            if (!sent) out.put("error", "ime_not_active_or_no_editor");
        } else if ("text".equals(action)) {
            boolean sent = JarvisIme.sendText(sanitize(req.optString("text", "")));
            out.put("ok", sent);
            out.put("route", "ime");
            if (!sent) out.put("error", "ime_not_active_or_no_editor");

        } else if (action.startsWith("remote_")) {
            // v4.35 Wi-Fi fallback do controle: Bluetooth HID e o
            // principal; quando cai, o app manda remote_* por Wi-Fi.
            // Injecao: helper shell loopback (UDP 18769, KEY/TAP/
            // SCROLL/TEXT) se vivo; senao input via app uid (pode
            // ser negado, resultado real reportado); volume/home/
            // texto tem rotas Android legitimas de reserva.
            JSONObject r = remoteAction(action, req);
            java.util.Iterator<String> rk = r.keys();
            while (rk.hasNext()) { String k = rk.next(); out.put(k, r.opt(k)); }
        } else if ("volume_set".equals(action)) {
            JSONObject v = volumeSetAction(req);
            java.util.Iterator<String> vk2 = v.keys();
            while (vk2.hasNext()) { String k = vk2.next(); out.put(k, v.opt(k)); }
        } else if ("voice_speak".equals(action)
                || "voice_stop".equals(action)
                || "voice_status".equals(action)
                || "voice_state".equals(action)
                || "voice_command".equals(action)) {
            JSONObject v = voiceAction(action, req, callerOwner, scopes, presented);
            java.util.Iterator<String> vk = v.keys();
            while (vk.hasNext()) { String k = vk.next(); out.put(k, v.opt(k)); }
        } else if ("ad_skip_status".equals(action)
                || "ad_skip_enable".equals(action)
                || "ad_skip_disable".equals(action)) {
            if ("ad_skip_enable".equals(action)) {
                AdSkipper.setEnabled(appContext, true);
                AdSkipper.start(appContext);
            } else if ("ad_skip_disable".equals(action)) {
                AdSkipper.setEnabled(appContext, false);
            }
            out.put("ok", true);
            JSONObject adSkip = AdSkipper.statusJson(appContext);
            java.util.Iterator<String> adKeys = adSkip.keys();
            while (adKeys.hasNext()) {
                String k = adKeys.next();
                out.put(k, adSkip.opt(k));
            }
        } else if (action.startsWith("a11y_")) {
            JSONObject a11y = a11yCommand(action, req, callerOwner, presented);
            java.util.Iterator<String> a11yKeys = a11y.keys();
            while (a11yKeys.hasNext()) {
                String k = a11yKeys.next();
                out.put(k, a11y.opt(k));
            }
        } else if ("capture_status".equals(action)) {
            out.put("ok", true);
            out.put("capture_active", CaptureManager.isActive());
            out.put("transmit_active", CaptureManager.isActive());
            out.put("transmit_shortcut", "home+box");
            out.put("capture_frame_ts", CaptureManager.lastFrameTs());
        } else if ("capture_stop".equals(action)) {
            CaptureManager.stop();
            out.put("ok", true);
        } else if ("uninstall_request".equals(action)) {
            // Never uninstalls by itself and never fires ACTION_DELETE from
            // the LAN thread. On this firmware that dropped the user into
            // the factory launcher with no confirmation. Register the
            // approval and bring Jarvis to the front with its Aprovar/
            // Recusar card; only the Aprovar tap on the visible Activity
            // opens the official Android uninstaller, same task.
            String pkg = req.optString("package", "");
            AppCatalog.AppEntry app = AppCatalog.findByPackage(appContext, pkg);
            if (app == null) {
                out.put("ok", false);
                out.put("error", "package_not_launchable");
            } else {
                State.setApproval(appContext, "uninstall", pkg, app.label,
                        "awaiting_approval");
                State.setPendingRequest(appContext,
                        "desinstalar " + app.label + " (" + pkg + ")");
                State.setMessage(appContext,
                        "Aprovação no Jarvis: desinstalar " + app.label + "?");
                boolean shown = MainActivity.showApproval(appContext);
                State.log(appContext, "uninstall approval card " + pkg
                        + " shown=" + shown);
                out.put("ok", true);
                out.put("status", "pending_approval_card");
                out.put("executed", false);
                out.put("approval_card_shown", shown);
                out.put("jarvis_brought_front", shown);
                out.put("official_uninstaller_opened", false);
                out.put("package", pkg);
                out.put("label", app.label);
            }
        } else if ("install_session".equals(action)
                && !req.optBoolean("confirm", false)) {
            // Instalar silencioso como Device Owner exige confirmacao
            // explicita alem dos hashes obrigatorios por arquivo.
            out.put("ok", false);
            out.put("error", "confirmation_required");
            out.put("executed", false);
        } else if ("install_session".equals(action)) {
            // Restore path (v4.5): base + splits in one PackageInstaller
            // session. Hashes are mandatory per file; as Device Owner the
            // commit is silent, otherwise Android asks confirmation.
            JSONArray files = req.optJSONArray("files");
            java.util.List<java.io.File> apks =
                    new java.util.ArrayList<java.io.File>();
            String error = null;
            if (files == null || files.length() == 0 || files.length() > 16) {
                error = "files_required";
            } else {
                for (int i = 0; i < files.length() && error == null; i++) {
                    JSONObject entry = files.optJSONObject(i);
                    if (entry == null) { error = "bad_file_entry"; break; }
                    java.io.File apk = findFile(entry.optString("name", ""));
                    String expected = entry.optString("sha256", "");
                    if (apk == null || !Tools.isApk(apk)) {
                        error = "apk_not_in_download";
                    } else if (expected.isEmpty()
                            || !expected.equalsIgnoreCase(Tools.sha256(apk))) {
                        error = "hash_mismatch";
                    } else {
                        apks.add(apk);
                    }
                }
            }
            if (error != null) {
                out.put("ok", false);
                out.put("error", error);
                out.put("executed", false);
            } else if (!Tools.canInstall(appContext)) {
                out.put("ok", false);
                out.put("error", "install_permission_missing");
            } else {
                boolean owner = Tools.isDeviceOwner(appContext);
                int session = Tools.sessionInstallFiles(appContext, apks,
                        req.optString("package", ""));
                State.log(appContext, "install_session files=" + apks.size()
                        + " session=" + session + " device_owner=" + owner);
                out.put("ok", session >= 0);
                out.put("session", session);
                out.put("files", apks.size());
                out.put("device_owner", owner);
                out.put("status", session < 0 ? "session_failed"
                        : owner ? "silent_install_committed"
                        : "pending_one_tap_confirmation");
                out.put("executed", owner && session >= 0);
                out.put("user_taps_required", owner ? 0 : 1);
            }
        } else if ("install_apk".equals(action)) {
            String name = req.optString("name", "");
            java.io.File apk = findFile(name);
            String expectedSha = req.optString("sha256", "");
            if (apk == null || !Tools.isApk(apk)) {
                out.put("ok", false);
                out.put("error", "apk_not_in_download");
            } else if (!expectedSha.isEmpty()
                    && !expectedSha.equalsIgnoreCase(Tools.sha256(apk))) {
                out.put("ok", false);
                out.put("error", "hash_mismatch");
                out.put("executed", false);
            } else if (!Tools.canInstall(appContext)) {
                out.put("ok", false);
                out.put("error", "install_permission_missing");
            } else {
                boolean opened = MainActivity.openOfficialFlow(appContext,
                        Tools.installIntent(appContext, apk));
                out.put("ok", opened);
                out.put("status", "pending_user_confirmation");
                out.put("executed", false);
                if (!opened) out.put("error", "launcher_not_foreground");
            }
        } else if ("launcher_update_check".equals(action)
                || "launcher_update_install".equals(action)
                || "launcher_update_rollback".equals(action)
                || "launcher_update_status".equals(action)) {
            // Atualização automática espelhada no Mobile (31/12/2026):
            // escopo maintenance (dono/manutenção); cliente escopado
            // remote é recusado pelo AgentAccess antes de chegar
            // aqui. O projetor verifica/baixa/confere/instala
            // sozinho — ninguém baixa APK na mão nem digita URL.
            if ("launcher_update_check".equals(action)) {
                LauncherUpdater.checkAsync(appContext, true, null);
            } else if ("launcher_update_install".equals(action)) {
                LauncherUpdate.Offer offer =
                        LauncherUpdater.offer(appContext);
                if (LauncherUpdate.isNewer(offer,
                        LauncherUpdater.currentVersionCode(appContext))) {
                    LauncherUpdater.installAsync(appContext, null);
                } else {
                    // Sem oferta conhecida: verifica primeiro; a
                    // instalação é o próximo toque já informado.
                    LauncherUpdater.checkAsync(appContext, true, null);
                }
            } else if ("launcher_update_rollback".equals(action)) {
                LauncherUpdater.rollbackAsync(appContext, null);
            }
            LauncherUpdate.Offer offer =
                    LauncherUpdater.offer(appContext);
            out.put("ok", true);
            out.put("executed", !"launcher_update_status".equals(action));
            out.put("update_status", LauncherUpdater.status(appContext));
            out.put("update_busy", LauncherUpdater.isBusy());
            out.put("launcher_version_code",
                    LauncherUpdater.currentVersionCode(appContext));
            out.put("launcher_version_name",
                    LauncherUpdater.currentVersionName(appContext));
            out.put("update_available", LauncherUpdate.isNewer(offer,
                    LauncherUpdater.currentVersionCode(appContext)));
            if (offer != null) {
                out.put("offer_version_code", offer.versionCode);
                out.put("offer_version_name", offer.versionName);
            }
            out.put("rollback_offered",
                    LauncherUpdater.rollbackOffered(appContext));
            out.put("previous_version_code",
                    LauncherUpdater.previousVersionCode(appContext));
            out.put("device_owner", Tools.isDeviceOwner(appContext));
        } else if ("update_jarvis".equals(action)) {
            File apk = findFile("jarvis-launcher.apk");
            String expectedSha = req.optString("sha256", "");
            if (apk == null || !Tools.isApk(apk)) {
                out.put("ok", false);
                out.put("error", "apk_not_in_download_or_inbox");
            } else if (!expectedSha.isEmpty()
                    && !expectedSha.equalsIgnoreCase(Tools.sha256(apk))) {
                out.put("ok", false);
                out.put("error", "hash_mismatch");
            } else if (!Tools.canInstall(appContext)) {
                out.put("ok", false);
                out.put("error", "install_permission_missing");
            } else {
                // Decision B: accounts stay, no Device Owner retry.
                // One-tap flow: PackageInstaller session; Android asks
                // the single official confirmation and the receiver
                // opens it from the visible Jarvis Activity. ACTION_VIEW
                // installer is only the fallback if the session fails.
                boolean owner = Tools.isDeviceOwner(appContext);
                int session = Tools.sessionInstall(appContext, apk);
                State.log(appContext, "update_jarvis session=" + session
                        + " device_owner=" + owner);
                out.put("sha256", Tools.sha256(apk));
                out.put("device_owner", owner);
                out.put("update_mode", "package_installer_session");
                if (session >= 0) {
                    out.put("ok", true);
                    out.put("session", session);
                    out.put("status", owner
                            ? "silent_install_committed"
                            : "pending_one_tap_confirmation");
                    out.put("executed", owner);
                    out.put("user_taps_required", owner ? 0 : 1);
                } else {
                    boolean opened = MainActivity.openOfficialFlow(appContext,
                            Tools.installIntent(appContext, apk));
                    State.log(appContext,
                            "update_jarvis fallback opened=" + opened);
                    out.put("ok", opened);
                    out.put("status", "pending_user_confirmation");
                    out.put("executed", false);
                    out.put("update_mode", "installer_intent_fallback");
                    out.put("user_taps_required", 1);
                    if (!opened) out.put("error", "launcher_not_foreground");
                }
            }
        } else if ("open_settings".equals(action)) {
            String target = req.optString("target", "");
            Intent intent = settingsIntent(target);
            if (intent == null) {
                out.put("ok", false);
                out.put("error", "settings_target_not_allowlisted");
            } else {
                boolean opened = MainActivity.openOfficialFlow(appContext, intent);
                State.log(appContext, "open_settings " + target);
                out.put("ok", opened);
                out.put("target", target);
                if (!opened) out.put("error", "launcher_not_foreground");
            }
        } else if ("app_info".equals(action)) {
            String pkg = req.optString("package", "");
            boolean opened = MainActivity.openOfficialFlow(appContext,
                    Tools.appInfoIntent(pkg));
            State.log(appContext, "app_info " + pkg);
            out.put("ok", opened);
            if (!opened) out.put("error", "launcher_not_foreground");
        } else if ("open_screen".equals(action)) {
            String screen = req.optString("screen", "home");
            java.util.Set<String> allowed = new java.util.HashSet<>(
                    java.util.Arrays.asList("home", "settings", "apps", "files",
                            "network", "display", "sound", "storage", "developer",
                            "about", "access", "hud", "tools", "approval", "system", "remote",
                            "projector", "pattern", "remote_test", "bluetooth"));
            if (!allowed.contains(screen)) {
                out.put("ok", false);
                out.put("error", "screen_not_allowlisted");
            } else {
                boolean shown = MainActivity.bringToFront(appContext, screen);
                out.put("ok", shown);
                out.put("screen", screen);
                if (!shown) out.put("error", "open_screen_failed");
            }
        } else if ("projector_pattern".equals(action)) {
            boolean shown = MainActivity.bringToFront(appContext, "pattern");
            out.put("ok", shown);
            out.put("screen", "pattern");
            if (!shown) out.put("error", "open_pattern_failed");
        } else if ("projector_preset".equals(action)) {
            String name = sanitize(req.optString("name", State.projectorPreset(appContext)));
            double zoom = req.has("zoom") ? req.optDouble("zoom", State.projectorZoom(appContext))
                    : State.projectorZoom(appContext);
            int ox = req.has("offset_x") ? req.optInt("offset_x", State.projectorOffsetX(appContext))
                    : State.projectorOffsetX(appContext);
            int oy = req.has("offset_y") ? req.optInt("offset_y", State.projectorOffsetY(appContext))
                    : State.projectorOffsetY(appContext);
            int bright = req.has("brightness")
                    ? req.optInt("brightness", State.projectorBrightness(appContext))
                    : State.projectorBrightness(appContext);
            State.setProjectorPreset(appContext, name, (float) zoom, ox, oy, bright);
            boolean wrote = bright < 0
                    || ProjectorTools.setSystemBrightness(appContext, bright);
            boolean shown = MainActivity.bringToFront(appContext, "projector");
            State.log(appContext, "projector_preset " + name);
            out.put("ok", true);
            out.put("preset", State.projectorPreset(appContext));
            out.put("digital_zoom", State.projectorZoom(appContext));
            out.put("offset_x", State.projectorOffsetX(appContext));
            out.put("offset_y", State.projectorOffsetY(appContext));
            out.put("brightness_preset", State.projectorBrightness(appContext));
            out.put("system_brightness_written", wrote);
            out.put("jarvis_brought_front", shown);
            out.put("hardware_controls", "manufacturer_app_only_no_public_android_api");
        } else if ("helper_selftest".equals(action)) {
            // Prova de injecao no escopo maintenance, sem mover
            // foco e sem alargar escopo: ping + KEY 0 pelo helper,
            // inject_ms real do ACK e trace da tentativa.
            long t0 = System.currentTimeMillis();
            boolean pong = InputHelperBootstrap.pingHelper(appContext);
            boolean keyOk = pong && helperSend("KEY 0");
            out.put("ok", pong && keyOk);
            out.put("ping_ok", pong);
            out.put("key_ok", keyOk);
            out.put("execution_route",
                    HelperHealth.routeName(keyOk, false, ""));
            out.put("inject_ms",
                    HelperHealth.honestInjectMs(keyOk,
                            helperLastInjectMs));
            out.put("input_helper_alive", helperAlive);
            if (!(pong && keyOk)) {
                out.put("error", "helper_selftest_failed");
                out.put("helper_error", helperLastError);
                InputHelperBootstrap.kick(appContext);
            }
            State.buttonTrace(appContext, "helper_selftest",
                    "maintenance", (pong && keyOk) ? "ok" : "failed",
                    (pong && keyOk) ? "" : "helper_selftest_failed",
                    System.currentTimeMillis() - t0);
        } else if (action.startsWith("companion_")) {
            // v4.27 dual channel: phone companion coordinates over
            // Wi-Fi (re-pair at the right moment, diagnostics) while
            // Bluetooth HID carries the pointer. Authenticated like
            // every /cmd action; token never echoed back.
            JSONObject result;
            if ("companion_repair".equals(action)) {
                result = BluetoothControl.companionRepair(appContext,
                        req.optString("name", "Redmi 12"));
            } else if ("companion_status".equals(action)) {
                result = BluetoothControl.companionStatus(appContext);
            } else if ("companion_diagnostic".equals(action)) {
                result = BluetoothControl.companionDiagnostic(appContext, req);
            } else {
                result = new JSONObject();
                result.put("ok", false);
                result.put("error", "companion_action_not_allowlisted");
            }
            java.util.Iterator<String> ckeys = result.keys();
            while (ckeys.hasNext()) {
                String k = ckeys.next();
                out.put(k, result.opt(k));
            }
            if (!out.has("ok")) out.put("ok", true);
        } else if (action.startsWith("bluetooth_")) {
            // v4.26: Bluetooth interno do Jarvis, sem depender de
            // Configurações do Android.
            String bt = action.substring("bluetooth_".length());
            JSONObject result;
            if ("status".equals(bt)) result = BluetoothControl.status(appContext);
            else if ("enable".equals(bt)) result = BluetoothControl.setEnabled(appContext, true);
            else if ("disable".equals(bt)) result = BluetoothControl.setEnabled(appContext, false);
            else if ("discover".equals(bt)) result = BluetoothControl.discover(appContext, true);
            else if ("discoverable".equals(bt)) result = BluetoothControl.discoverable(appContext, req.optInt("seconds", 300));
            else if ("cancel_discovery".equals(bt)) result = BluetoothControl.discover(appContext, false);
            else if ("pair".equals(bt)) result = BluetoothControl.pair(appContext,
                    req.optString("address", ""), req.optString("name", ""));
            else if ("connect".equals(bt)) result = BluetoothControl.connect(appContext,
                    req.optString("address", ""), req.optString("name", ""), true);
            else if ("disconnect".equals(bt)) result = BluetoothControl.connect(appContext,
                    req.optString("address", ""), req.optString("name", ""), false);
            else if ("forget".equals(bt)) result = BluetoothControl.forget(appContext,
                    req.optString("address", ""), req.optString("name", ""));
            else {
                result = new JSONObject();
                result.put("ok", false);
                result.put("error", "bluetooth_action_not_allowlisted");
            }
            java.util.Iterator<String> keys = result.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                out.put(k, result.opt(k));
            }
            if (!out.has("ok")) out.put("ok", true);
            out.put("bluetooth_action", bt);
        } else if ("cleanup_approved".equals(action)
                && !req.optBoolean("confirm", false)) {
            // Apagar exige confirmacao explicita com a lista exata:
            // primeira chamada so declara o que seria removido.
            out.put("ok", false);
            out.put("error", "confirmation_required");
            out.put("executed", false);
            out.put("names", req.optJSONArray("names"));
        } else if ("cleanup_approved".equals(action)) {
            // Only named installer/temp files in Download/inbox + own cache.
            JSONArray names = req.optJSONArray("names");
            long freed = 0;
            JSONArray removed = new JSONArray();
            if (names != null) {
                for (int i = 0; i < Math.min(names.length(), 20); i++) {
                    String name = safeName(names.optString(i, ""));
                    if (name == null) continue;
                    String lower = name.toLowerCase(java.util.Locale.ROOT);
                    if (!(lower.endsWith(".apk") || lower.endsWith(".tmp")
                            || lower.endsWith(".part") || lower.endsWith(".log")
                            || lower.endsWith(".err.old"))) continue;
                    File f = findFile(name);
                    if (f != null) {
                        long len = f.length();
                        if (f.delete()) {
                            freed += len;
                            removed.put(name);
                        }
                    }
                }
            }
            try {
                File cache = appContext.getCacheDir();
                File[] cs = cache == null ? null : cache.listFiles();
                if (cs != null) {
                    for (File c : cs) {
                        long len = c.length();
                        if (c.isFile() && c.delete()) freed += len;
                    }
                }
            } catch (Exception ignored) {
            }
            State.log(appContext, "cleanup_approved freed=" + freed);
            out.put("ok", true);
            out.put("freed_bytes", freed);
            out.put("removed", removed);
        } else if ("logs".equals(action)) {
            out.put("ok", true);
            out.put("log", State.logTail(appContext, 200));
        } else if ("restart_service".equals(action)) {
            State.log(appContext, "restart_service");
            out.put("ok", true);
            out.put("status", "restarting");
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try { Thread.sleep(300L); } catch (Exception ignored) {}
                    stop();
                    try { Thread.sleep(500L); } catch (Exception ignored) {}
                    start();
                    LauncherService.start(appContext);
                }
            }).start();
        } else if ("capture_request".equals(action)) {
            State.setPendingRequest(appContext,
                    "captura de tela Jarvis (consentimento na tela)");
            boolean shown = MainActivity.bringToFront(appContext, "tools");
            out.put("ok", shown);
            if (!shown) out.put("error", "open_tools_failed");
            out.put("status", "pending_user_consent");
            out.put("executed", false);
        } else {
            out.put("ok", false);
            out.put("error", "action_not_allowlisted");
            out.put("allowlist", new JSONArray(new String[]{
                    "ping", "open_app", "open_youtube_playlist", "open_link", "home",
                    "message", "clear_message",
                    "request", "clear_request", "hud_show", "hud_hide", "hud_toggle",
                    "laser_show", "laser_hide", "laser_move", "laser_click",
                    "keyguard_status", "keyguard_disable",
                    "keyguard_enable", "standby", "wake",
                    "key", "text", "remote_key", "remote_tap", "remote_move",
                    "remote_scroll", "remote_text",
                    "capture_status", "capture_stop",
                    "voice_speak", "voice_stop", "voice_status",
                    "voice_state", "voice_command", "volume_set",
                    "ad_skip_status", "ad_skip_enable", "ad_skip_disable",
                    "uninstall_request", "install_apk", "install_session",
                    "update_jarvis", "launcher_update_check",
                    "launcher_update_install",
                    "launcher_update_rollback",
                    "launcher_update_status", "open_settings",
                    "app_info", "open_screen", "cleanup_approved", "logs",
                    "restart_service", "capture_request", "projector_pattern",
                    "projector_preset", "bluetooth_status", "bluetooth_enable",
                    "bluetooth_disable", "bluetooth_discover",
                    "bluetooth_cancel_discovery", "bluetooth_discoverable", "bluetooth_pair",
                    "bluetooth_connect", "bluetooth_disconnect",
                    "bluetooth_forget", "companion_repair",
                    "companion_status", "companion_diagnostic", "helper_selftest",
                    "agent_pause", "agent_resume", "agent_stop",
                    "agent_status", "a11y_status", "a11y_enable",
                    "a11y_disable", "a11y_pause", "a11y_resume",
                    "a11y_stop", "a11y_configure", "a11y_snapshot",
                    "a11y_screenshot", "a11y_action"}));
        }
        return out;
    }




    // ---- Voz (v4.74 comandos; v4.75 fala sintetizada no Remote) ----
    //
    // O HY320 nao tem motor TTS: quem sintetiza e o Remote.
    // Roteamento EXCLUSIVO (decisao corrigida do Comandante,
    // 26/12/2026): um aparelho por vez, nunca os dois. Celular
    // disponivel p/ falar (tela aberta) = so ele; tela fechada, o
    // projetor reproduz o audio sintetizado.
    //
    // Contrato LAN (autenticado; dono ou escopo indicado):
    //   POST /cmd voice_speak {text, source?, interrupt?}  message
    //        -> enfileira p/ o Remote sintetizar e declara route
    //           (phone|projector); sem presenca fresca: erro honesto
    //           no_remote/tts_unavailable, route none.
    //   POST /cmd voice_stop {}                            message
    //        -> para a reproducao no projetor E limpa as filas.
    //   POST /cmd voice_status {}                          status
    //   POST /cmd voice_state {state, source?, ttl_ms?}    message
    //   POST /cmd voice_command {text, source?, playlist_url?,
    //                  speak_reply?}                       navigate
    //        + escopo do comando (open: home/open_app/musicas_boas;
    //          message: stop_speaking; navigate: os demais)
    //   POST /voice/presence {screen_on, foreground, tts_ready,
    //                         remote_version}              message
    //   GET  /voice/queue -> {utterance_id, text, route_hint,
    //                         source} ou 204               message
    //   POST /voice/audio  so na rota projector: corpo WAV PCM16
    //        mono 16-48 kHz (<=4 MiB, Content-Length obrigatorio,
    //        sem chunked), headers X-Jarvis-Utterance-Id,
    //        X-Jarvis-Route (projector), X-Jarvis-Play-Delay-Ms
    //        (0-3000, compat; sem sincronia, uso normal e 0) message
    //        -> {ok, utterance_id, queued, route, delay_ms}
    //   POST /voice/done {utterance_id, route, ok, error?} message
    // Dono (token permanente) e Remote (escopo remote, que implica
    // navigate/open/message/status) passam em tudo. IA pareada so
    // fala com escopo message; shell/admin continuam negados.
    // Estados do agente: idle|listening|thinking|executing|speaking
    // (AgentState.java; speaking e dono da reproducao no projetor).

    private JSONObject voiceAction(String action, JSONObject req,
            boolean owner, java.util.Set<String> scopes,
            String presented) throws Exception {
        if ("voice_status".equals(action)) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            putAgentState(o);
            putVoiceStatus(o);
            return o;
        }
        if ("voice_stop".equals(action)) {
            VoiceSpeaker.stop(appContext);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            putAgentState(o);
            putVoiceStatus(o);
            return o;
        }
        if ("voice_state".equals(action)) {
            return voiceState(req);
        }
        if ("voice_speak".equals(action)) {
            String source = VoiceGuard.sanitizeSource(
                    req.optString("source", null), "remote");
            VoiceGuard.TextResult text = VoiceGuard.validate(
                    req.optString("text", null),
                    VoiceGuard.MAX_SPEAK_CHARS);
            JSONObject o = new JSONObject();
            if (!text.ok) {
                o.put("ok", false);
                o.put("error", text.error);
                o.put("max_chars", VoiceGuard.MAX_SPEAK_CHARS);
                putAgentState(o);
                return o;
            }
            return voiceSpeak(text.clean, source,
                    req.optBoolean("interrupt", false));
        }
        return voiceCommand(req, owner, scopes, presented);
    }

    private void putAgentState(JSONObject o) throws Exception {
        long now = System.currentTimeMillis();
        o.put("agent_state", VoiceSpeaker.STATES.current(now).wire);
        o.put("agent_state_since_ms", VoiceSpeaker.STATES.sinceMs());
        o.put("agent_state_reason", VoiceSpeaker.STATES.reason());
    }

    /**
     * Presenca, rota da ultima fala, fila e speaking no nivel de
     * cima (alem do objeto voice/voice_tts completo): quem chama
     * nao precisa cavar o JSON p/ saber se ha Remote e p/ onde a
     * fala vai. voice_tts fica por compatibilidade de nome.
     */
    private void putVoiceStatus(JSONObject o) throws Exception {
        JSONObject voice = VoiceSpeaker.statusJson(appContext);
        o.put("voice", voice);
        o.put("voice_tts", voice);
        o.put("presence", voice.optJSONObject("presence"));
        o.put("last_route", voice.optString("last_route", "none"));
        o.put("route_if_speak_now",
                voice.optString("route_if_speak_now", "none"));
        o.put("queue_depth", voice.optInt("queue_depth", 0));
        o.put("speaking", voice.optBoolean("speaking", false));
        o.put("speaking_route",
                voice.optString("speaking_route", "none"));
        o.put("stop_seq", voice.optLong("stop_seq", 0L));
    }

    private JSONObject voiceSpeak(String cleanText, String source,
            boolean interrupt) throws Exception {
        JSONObject o = new JSONObject();
        if (!VOICE_SPEAK_LIMITER.tryAcquire(System.currentTimeMillis())) {
            o.put("ok", false);
            o.put("error", "rate_limited");
            o.put("limit_per_min", VoiceGuard.SPEAK_PER_MIN);
            o.put("route", VoiceRoute.ROUTE_NONE);
            putAgentState(o);
            putVoiceStatus(o);
            return o;
        }
        VoiceSpeaker.SpeakResult r = VoiceSpeaker.speak(
                appContext, cleanText, source, interrupt);
        o.put("ok", r.ok);
        o.put("status", r.status);
        o.put("utterance_id", r.utteranceId);
        o.put("route", r.route);
        o.put("route_hint", r.route);
        o.put("source", source);
        if (!r.ok) o.put("error", r.error);
        putAgentState(o);
        putVoiceStatus(o);
        // queue_depth da resposta e o da fila apos esta fala.
        o.put("queue_depth", r.queueDepth);
        return o;
    }

    // ---- rotas /voice/* (v4.75, escopo message) ----

    private JSONObject voicePresence(String body) throws Exception {
        JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
        VoiceSpeaker.updatePresence(appContext,
                req.optBoolean("screen_on", false),
                req.optBoolean("foreground", false),
                req.optBoolean("tts_ready", false),
                req.optString("remote_version", ""));
        JSONObject o = new JSONObject();
        o.put("ok", true);
        putAgentState(o);
        putVoiceStatus(o);
        return o;
    }

    /** null = nenhuma utterance pendente (204 no chamador). */
    private JSONObject voiceQueuePoll() throws Exception {
        VoiceRoute.SynthQueue.Entry entry =
                VoiceSpeaker.pollSynthQueue();
        if (entry == null) return null;
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("utterance_id", entry.id);
        o.put("text", entry.text);
        o.put("route_hint", entry.routeHint);
        o.put("source", entry.source);
        o.put("queued_at_ms", entry.createdMs);
        o.put("deliveries", entry.deliveries);
        o.put("stop_seq", VoiceSpeaker.stopSeq());
        return o;
    }

    private JSONObject voiceDone(String body) throws Exception {
        JSONObject req = new JSONObject(body.isEmpty() ? "{}" : body);
        String id = VoiceRoute.sanitizeUtteranceId(
                req.optString("utterance_id", null));
        JSONObject o = new JSONObject();
        if (id == null) {
            o.put("ok", false);
            o.put("error", "utterance_id_invalid");
            return o;
        }
        String route = req.optString("route", VoiceRoute.ROUTE_NONE);
        if (!VoiceRoute.isDoneRoute(route)) {
            o.put("ok", false);
            o.put("error", "route_invalid");
            return o;
        }
        boolean known = VoiceSpeaker.synthDone(appContext, id, route,
                req.optBoolean("ok", true),
                req.optString("error", null));
        // Id desconhecido (expirou/parado) nao e erro do Remote:
        // ack idempotente com known=false, sem loop de retry.
        o.put("ok", true);
        o.put("known", known);
        o.put("utterance_id", id);
        o.put("route", route);
        putVoiceStatus(o);
        return o;
    }

    /**
     * WAV sintetizado pelo Remote. Corpo binario lido aqui, depois
     * da auth/escopo: Content-Length obrigatorio (sem chunked),
     * teto de 4 MiB rejeitado sem truncar e sem ler o corpo.
     */
    private void voiceAudio(Socket socket, InputStream in,
            Map<String, String> headers, String lenHeader)
            throws Exception {
        String id = VoiceRoute.sanitizeUtteranceId(
                headers.get("x-jarvis-utterance-id"));
        String route = headers.get("x-jarvis-route");
        if (route == null || route.trim().isEmpty()) {
            route = VoiceRoute.ROUTE_PROJECTOR;
        } else {
            route = route.trim().toLowerCase(java.util.Locale.ROOT);
        }
        int delayMs = VoiceRoute.parsePlayDelayMs(
                headers.get("x-jarvis-play-delay-ms"));
        JSONObject o = new JSONObject();
        o.put("utterance_id", id == null ? "" : id);
        o.put("queued", false);
        o.put("route", route);
        o.put("delay_ms", Math.max(0, delayMs));
        if (id == null) {
            o.put("ok", false);
            o.put("error", "utterance_id_invalid");
            respond(socket, 400, o);
            return;
        }
        if (!VoiceRoute.isAudioRoute(route)) {
            o.put("ok", false);
            o.put("error", "route_invalid");
            respond(socket, 400, o);
            return;
        }
        if (delayMs < 0) {
            o.put("ok", false);
            o.put("error", "play_delay_invalid");
            respond(socket, 400, o);
            return;
        }
        if (lenHeader == null) {
            o.put("ok", false);
            o.put("error", "content_length_required");
            respond(socket, 411, o);
            return;
        }
        long len;
        try {
            len = Long.parseLong(lenHeader.trim());
        } catch (NumberFormatException e) {
            o.put("ok", false);
            o.put("error", "bad_content_length");
            respond(socket, 400, o);
            return;
        }
        if (len <= 0) {
            o.put("ok", false);
            o.put("error", "audio_empty");
            respond(socket, 400, o);
            return;
        }
        if (len > VoiceRoute.MAX_AUDIO_BYTES) {
            o.put("ok", false);
            o.put("error", "audio_too_large");
            o.put("max_bytes", VoiceRoute.MAX_AUDIO_BYTES);
            respond(socket, 413, o);
            return;
        }
        if (!VOICE_AUDIO_LIMITER.tryAcquire(
                System.currentTimeMillis())) {
            o.put("ok", false);
            o.put("error", "rate_limited");
            o.put("limit_per_min", VoiceGuard.SPEAK_PER_MIN);
            respond(socket, 429, o);
            return;
        }
        byte[] wavBytes = new byte[(int) len];
        if (!readFully(in, wavBytes, (int) len)) {
            o.put("ok", false);
            o.put("error", "audio_truncated_body");
            respond(socket, 400, o);
            return;
        }
        VoiceRoute.WavResult parsed = VoiceRoute.parseWav(wavBytes);
        if (parsed.wav == null) {
            o.put("ok", false);
            o.put("error", parsed.error);
            respond(socket, 400, o);
            return;
        }
        VoiceSpeaker.AudioResult r = VoiceSpeaker.enqueueAudio(
                appContext, id, wavBytes, parsed.wav, delayMs, route);
        o.put("ok", r.ok);
        o.put("queued", r.queued);
        o.put("duplicate", r.duplicate);
        o.put("queue_depth", r.queueDepth);
        o.put("sample_rate", parsed.wav.sampleRate);
        o.put("duration_ms", parsed.wav.durationMs);
        if (!r.ok) o.put("error", r.error);
        respond(socket, r.ok ? 200 : 409, o);
    }

    /**
     * Remote marca listening/thinking no projetor para o status
     * contar a historia inteira. speaking e dono da reproducao no
     * projetor (nao aceita marcacao manual, para o estado nunca
     * mentir) e todo estado transitorio expira sozinho (ttl_ms,
     * padrao 30s, teto 120s).
     */
    private JSONObject voiceState(JSONObject req) throws Exception {
        JSONObject o = new JSONObject();
        AgentState to = AgentState.fromWire(req.optString("state", null));
        if (to == null) {
            o.put("ok", false);
            o.put("error", "unknown_state");
            o.put("states", new JSONArray(new String[]{"idle",
                    "listening", "thinking", "executing", "speaking"}));
            putAgentState(o);
            return o;
        }
        if (to == AgentState.SPEAKING) {
            o.put("ok", false);
            o.put("error", "speaking_is_tts_owned");
            putAgentState(o);
            return o;
        }
        long ttlMs = req.optLong("ttl_ms", 30000L);
        ttlMs = Math.max(1000L, Math.min(120000L, ttlMs));
        String source = VoiceGuard.sanitizeSource(
                req.optString("source", null), "remote");
        long now = System.currentTimeMillis();
        AgentState from = VoiceSpeaker.STATES.current(now);
        boolean moved = VoiceSpeaker.STATES.transition(
                to, "voice_state:" + source, now, ttlMs);
        o.put("ok", moved);
        if (!moved) {
            o.put("error", "invalid_transition");
            o.put("from_state", from.wire);
            o.put("to_state", to.wire);
        }
        o.put("ttl_ms", ttlMs);
        putAgentState(o);
        return o;
    }

    private static String scopeForVoiceKind(VoiceCommand.Kind kind) {
        switch (kind) {
            case HOME:
            case OPEN_APP:
            case PLAY_MEDIA:
            case MUSICAS_BOAS:
            case PROFILE_ADULT:
            case PROFILE_KIDS:
            case PROFILE_PICKER:
                return "open";
            case STOP_SPEAKING:
                return "message";
            case POWER_OFF:
            case SCREEN_BLANK:
            case SCREEN_WAKE:
                return "power";
            default:
                return "navigate";
        }
    }

    /**
     * Comando de voz transcrito pelo Remote. Reconhecido e local:
     * executa reusando os caminhos existentes (home, remote_key via
     * helper, open_app, open_youtube_playlist). Nao reconhecido:
     * nao executa chute; devolve heard_text + reply_text para o
     * Remote falar/resolver no parser completo dele.
     */
    private JSONObject voiceCommand(JSONObject req, boolean owner,
            java.util.Set<String> scopes, String presented)
            throws Exception {
        JSONObject o = new JSONObject();
        String source = VoiceGuard.sanitizeSource(
                req.optString("source", null), "remote");
        o.put("source", source);
        VoiceGuard.TextResult text = VoiceGuard.validate(
                req.optString("text", null), VoiceGuard.MAX_COMMAND_CHARS);
        if (!text.ok) {
            o.put("ok", false);
            o.put("recognized", false);
            o.put("executed", false);
            o.put("error", text.error);
            o.put("max_chars", VoiceGuard.MAX_COMMAND_CHARS);
            putAgentState(o);
            return o;
        }
        o.put("heard_text", text.clean);
        if (!VOICE_COMMAND_LIMITER.tryAcquire(
                System.currentTimeMillis())) {
            o.put("ok", false);
            o.put("recognized", false);
            o.put("executed", false);
            o.put("error", "rate_limited");
            o.put("limit_per_min", VoiceGuard.COMMAND_PER_MIN);
            putAgentState(o);
            return o;
        }
        VoiceCommand.Parsed parsed = VoiceCommand.parse(text.clean);
        o.put("command", parsed.kind.wire);
        o.put("normalized_text", parsed.normalized);
        o.put("recognized", parsed.recognized());
        if (!parsed.arg.isEmpty()) o.put("arg", parsed.arg);

        if (parsed.recognized() && !owner) {
            String need = scopeForVoiceKind(parsed.kind);
            if (!AgentAccess.allowed(scopes, need)) {
                o.put("ok", false);
                o.put("executed", false);
                o.put("error", "scope_denied:" + need);
                o.put("reply_text", "");
                putAgentState(o);
                State.log(appContext, "voice_command scope_denied:"
                        + need + " kind=" + parsed.kind.wire
                        + " source=" + source);
                return o;
            }
            // Voz nao fura o digest: power por voz so dono ou a
            // funcao remote do celular (confirmada na tela/voz dele);
            // IA pareada com power usa a acao direta com digest.
            if ("power".equals(need)
                    && !DevicePairing.powerDigestExempt(
                            AgentAccess.functionFor(appContext, presented),
                            parsed.kind.wire)) {
                o.put("ok", false);
                o.put("executed", false);
                o.put("error", "digest_approval_required:power");
                o.put("reply_text", "");
                putAgentState(o);
                State.log(appContext, "voice_command digest_required"
                        + " kind=" + parsed.kind.wire
                        + " source=" + source);
                return o;
            }
        }

        // Barge-in: comando novo cala a fala atual E a enfileirada
        // antes de executar (speaking -> idle -> executing;
        // speaking -> executing nao e transicao valida do contrato).
        if ((VoiceSpeaker.isSpeaking() || VoiceSpeaker.queueDepth() > 0)
                && parsed.kind != VoiceCommand.Kind.STOP_SPEAKING) {
            VoiceSpeaker.stop(appContext);
        }
        long now = System.currentTimeMillis();
        if (!VoiceSpeaker.STATES.transition(AgentState.EXECUTING,
                "voice_command:" + parsed.kind.wire, now, 30000L)) {
            VoiceSpeaker.STATES.forceIdle("voice_command_reset", now);
            VoiceSpeaker.STATES.transition(AgentState.EXECUTING,
                    "voice_command:" + parsed.kind.wire, now, 30000L);
        }
        try {
            executeVoiceCommand(parsed, req, o);
        } finally {
            if (VoiceSpeaker.STATES.current(System.currentTimeMillis())
                    == AgentState.EXECUTING) {
                VoiceSpeaker.STATES.transition(AgentState.IDLE,
                        "voice_command_done");
            }
        }
        State.log(appContext, "voice_command kind=" + parsed.kind.wire
                + " recognized=" + parsed.recognized()
                + " executed=" + o.optBoolean("executed")
                + " source=" + source);

        // Confirmacao falada so se o Remote pedir (padrao: ele
        // mesmo fala o reply_text). Rota exclusiva pela presenca:
        // tela aberta = celular, fechada = projetor.
        String reply = o.optString("reply_text", "");
        if (req.optBoolean("speak_reply", false) && !reply.isEmpty()) {
            VoiceGuard.TextResult replyText = VoiceGuard.validate(
                    reply, VoiceGuard.MAX_SPEAK_CHARS);
            if (replyText.ok) {
                JSONObject spoken = voiceSpeak(replyText.clean,
                        "voice_command", false);
                o.put("spoken_reply", spoken.optBoolean("ok"));
                o.put("spoken_reply_utterance_id",
                        spoken.optString("utterance_id", ""));
                o.put("spoken_reply_route",
                        spoken.optString("route", "none"));
                if (!spoken.optBoolean("ok")) {
                    o.put("spoken_reply_error",
                            spoken.optString("error", ""));
                }
            }
        }
        putAgentState(o);
        return o;
    }

    private void executeVoiceCommand(VoiceCommand.Parsed parsed,
            JSONObject req, JSONObject o) throws Exception {
        switch (parsed.kind) {
            case NONE:
                o.put("ok", true);
                o.put("executed", false);
                if (parsed.percentOutOfRange) {
                    o.put("error", "volume_percent_out_of_range");
                    o.put("reply_text", "Volume vai de zero a cem "
                            + "por cento. Fala por exemplo: "
                            + "volume quarenta.");
                } else {
                    o.put("error", "command_not_recognized");
                    o.put("reply_text", "Não entendi: \""
                            + o.optString("heard_text", "") + "\".");
                }
                return;
            case VOLUME_SET:
                applyVolumePercent(parsed.percent, o);
                return;
            case STOP_SPEAKING:
                VoiceSpeaker.stop(appContext);
                o.put("ok", true);
                o.put("executed", true);
                o.put("reply_text", "");
                return;
            case HOME: {
                boolean shown = MainActivity.bringToFront(
                        appContext, "home");
                o.put("ok", shown);
                o.put("executed", shown);
                if (!shown) o.put("error", "home_failed");
                o.put("reply_text", shown ? "Tela inicial." : "");
                return;
            }
            case BACK:
                voiceKey(o, "back", "Voltando.");
                return;
            case OK:
                voiceKey(o, "ok", "");
                return;
            case NAV_UP:
                voiceKey(o, "up", "");
                return;
            case NAV_DOWN:
                voiceKey(o, "down", "");
                return;
            case NAV_LEFT:
                voiceKey(o, "left", "");
                return;
            case NAV_RIGHT:
                voiceKey(o, "right", "");
                return;
            case PAUSE:
                // DPAD_CENTER e a rota provada de pausar/retomar nos
                // apps do HY320 (YouCine/Cinegato ignoram tecla de
                // midia; YouTube TV pausa e mostra os controles).
                voiceKey(o, "ok", "Pausado.");
                o.put("media_route", "dpad_center");
                return;
            case NEXT:
                voiceKey(o, "next", "Próximo.");
                return;
            case PREV:
                voiceKey(o, "prev", "Anterior.");
                return;
            case RESUME:
                voiceKey(o, "ok", "Continuando.");
                o.put("media_route", "dpad_center");
                return;
            case VOLUME_UP:
            case VOLUME_DOWN: {
                boolean up = parsed.kind == VoiceCommand.Kind.VOLUME_UP;
                boolean ok = true;
                for (int i = 0; i < parsed.repeat; i++) {
                    JSONObject step = remoteAction("remote_key",
                            new JSONObject().put("key",
                                    up ? "vol_up" : "vol_down"));
                    ok = step.optBoolean("ok") && ok;
                }
                o.put("ok", ok);
                o.put("executed", ok);
                o.put("steps", parsed.repeat);
                putVolume(o);
                if (!ok) o.put("error", "key_injection_failed");
                o.put("reply_text", ok
                        ? (up ? "Volume aumentado." : "Volume abaixado.")
                        : "");
                return;
            }
            case VOLUME_MUTE:
            case VOLUME_UNMUTE: {
                boolean mute = parsed.kind
                        == VoiceCommand.Kind.VOLUME_MUTE;
                android.media.AudioManager am =
                        (android.media.AudioManager) appContext
                                .getSystemService(Context.AUDIO_SERVICE);
                boolean ok = am != null;
                if (ok) {
                    am.adjustStreamVolume(
                            android.media.AudioManager.STREAM_MUSIC,
                            mute ? android.media.AudioManager.ADJUST_MUTE
                                 : android.media.AudioManager.ADJUST_UNMUTE,
                            0);
                }
                o.put("ok", ok);
                o.put("executed", ok);
                putVolume(o);
                if (!ok) o.put("error", "audio_service_unavailable");
                o.put("reply_text", ok
                        ? (mute ? "Mudo." : "Som de volta.") : "");
                return;
            }
            case OPEN_APP: {
                java.util.List<AppCatalog.AppEntry> apps =
                        AppCatalog.list(appContext, false);
                java.util.List<String> labels =
                        new java.util.ArrayList<String>();
                for (AppCatalog.AppEntry app : apps) labels.add(app.label);
                java.util.List<String> candidates =
                        new java.util.ArrayList<String>();
                int match = VoiceCommand.matchApp(
                        parsed.arg, labels, candidates);
                if (match == -2) {
                    o.put("ok", true);
                    o.put("executed", false);
                    o.put("error", "app_ambiguous");
                    o.put("candidates", new JSONArray(candidates));
                    o.put("reply_text", "Qual deles: "
                            + joinPt(candidates) + "?");
                    return;
                }
                if (match < 0) {
                    // Nao e app conhecido: conteudo de midia e a
                    // leitura certa de "abrir X" (ADR-015). Busca e
                    // toca no YouTube em vez de falhar.
                    playMediaOnYoutube(o, parsed.arg);
                    return;
                }
                AppCatalog.AppEntry app = apps.get(match);
                String mode = MainActivity.dispatchOpenApp(
                        appContext, app);
                o.put("ok", mode != null);
                o.put("executed", mode != null);
                o.put("package", app.packageName);
                o.put("label", app.label);
                o.put("dispatch_mode", mode == null ? "failed" : mode);
                if (mode == null) o.put("error", "launch_failed");
                o.put("reply_text", mode != null
                        ? "Abrindo " + app.label + "." : "");
                return;
            }
            case PLAY_MEDIA: {
                playMediaOnYoutube(o, parsed.arg);
                return;
            }
            case PROFILE_ADULT:
            case PROFILE_KIDS:
            case PROFILE_PICKER: {
                // Comando de perfil (historico do Remote): abre o
                // YouTube e executa a receita provada; executed =
                // despachado, reply curto sem declarar troca feita
                // antes de conferir (estado em youtube_auto_*).
                String mode = parsed.kind == VoiceCommand.Kind.PROFILE_ADULT
                        ? "adult"
                        : parsed.kind == VoiceCommand.Kind.PROFILE_KIDS
                                ? "kids" : "picker";
                boolean dispatched =
                        YoutubeAutoOpen.switchProfile(appContext, mode);
                o.put("ok", dispatched);
                o.put("executed", dispatched);
                o.put("profile_mode", mode);
                if (!dispatched) o.put("error", "launch_failed");
                o.put("reply_text", !dispatched ? ""
                        : "adult".equals(mode)
                                ? "Saindo do Kids pro seu perfil."
                                : "Abrindo quem está assistindo.");
                return;
            }
            case MUSICAS_BOAS: {
                // A URL da playlist mora no atalho do Remote, nao no
                // Launcher (nunca registrada aqui). O Remote manda
                // playlist_url junto; sem ela, reconhecido mas nao
                // executado, pedindo a URL — sem chute.
                String url = req.optString("playlist_url", "").trim();
                boolean valid = url.matches(
                        "https://www\\.youtube\\.com/playlist\\?list="
                                + "[A-Za-z0-9_-]{10,64}");
                if (!valid) {
                    o.put("ok", true);
                    o.put("executed", false);
                    o.put("error", "playlist_url_required");
                    o.put("needs", "playlist_url");
                    o.put("reply_text",
                            "Manda o link das músicas boas que eu toco.");
                    return;
                }
                String mode = MainActivity
                        .dispatchOpenYoutubePlaylist(appContext, url);
                if (mode != null) {
                    YoutubeAutoOpen.start(appContext, url,
                            "Músicas boas");
                }
                o.put("ok", mode != null);
                o.put("executed", mode != null);
                o.put("label", "Músicas boas");
                o.put("dispatch_mode", mode == null ? "failed" : mode);
                if (mode == null) o.put("error", "launch_failed");
                o.put("reply_text", mode != null
                        ? "Tocando suas músicas boas." : "");
                return;
            }
            case SCREEN_BLANK: {
                String result = PowerControl.standby(
                        appContext, "voice");
                boolean ok = "ok".equals(result);
                o.put("ok", ok);
                o.put("executed", ok);
                if (!ok) o.put("error", result);
                o.put("reply_text", ok
                        ? "Tela apagada. Fala liga o projetor para voltar."
                        : "Nao consegui apagar a tela.");
                return;
            }
            case SCREEN_WAKE: {
                String result = PowerControl.wake(appContext, "voice");
                boolean ok = "ok".equals(result);
                o.put("ok", ok);
                o.put("executed", ok);
                if (!ok) o.put("error", result);
                o.put("reply_text", ok ? "Projetor ligado." : "");
                return;
            }
            case POWER_OFF: {
                // Frase distinta ja confirmada por quem chamou
                // (confirmacao falada no Mobile); aqui executa com
                // a mesma guarda anti-repeticao do botao.
                if (System.currentTimeMillis() - lastPowerOffMs < 10000L) {
                    o.put("ok", false);
                    o.put("executed", false);
                    o.put("error", "power_off_recently_sent");
                    o.put("reply_text",
                            "Power ja foi apertado agora pouco.");
                    return;
                }
                boolean sent = helperSend("KEY 26");
                if (!sent) sent = InputHelperBootstrap.adbReserve(
                        appContext, "input keyevent 26");
                if (sent) lastPowerOffMs = System.currentTimeMillis();
                o.put("ok", sent);
                o.put("executed", sent);
                o.put("keycode", 26);
                if (!sent) o.put("error", "key_injection_failed");
                o.put("reply_text", sent
                        ? "Desligando no Power. Religar pode pedir "
                                + "o botao fisico."
                        : "Nao consegui apertar o Power.");
                State.log(appContext, "voice power_off sent=" + sent);
                return;
            }
            default:
                o.put("ok", false);
                o.put("executed", false);
                o.put("error", "command_not_recognized");
                o.put("reply_text", "");
        }
    }

    /**
     * Metodo cristalizado de midia (ADR-015): buscar e tocar o
     * conteudo no YouTube do projetor pelo deep link de busca,
     * reusando dispatchOpenLink + YoutubeAutoOpen (troca de perfil
     * Kids quando necessario, como no atalho "musicas boas").
     * Simples e reversivel: sem confirmacao.
     */
    private void playMediaOnYoutube(JSONObject o, String query)
            throws Exception {
        String url = "https://www.youtube.com/results?search_query="
                + java.net.URLEncoder.encode(query, "UTF-8");
        String mode = MainActivity.dispatchOpenLink(
                appContext, url, query, "");
        if (mode != null) {
            YoutubeAutoOpen.start(appContext, url, query);
        }
        o.put("ok", mode != null);
        o.put("executed", mode != null);
        o.put("method", "play_media_youtube");
        o.put("query", query);
        o.put("dispatch_mode", mode == null ? "failed" : mode);
        if (mode == null) o.put("error", "launch_failed");
        o.put("reply_text", mode != null
                ? "Tocando " + query + " no YouTube." : "");
    }

    /** Tecla pelo mesmo caminho do remote_key (helper + reservas). */
    private void voiceKey(JSONObject o, String key, String reply)
            throws Exception {
        JSONObject r = remoteAction("remote_key",
                new JSONObject().put("key", key));
        boolean ok = r.optBoolean("ok");
        o.put("ok", ok);
        o.put("executed", ok);
        o.put("key", key);
        o.put("keycode", r.optInt("keycode", 0));
        if (!ok) o.put("error", "key_injection_failed");
        o.put("reply_text", ok ? reply : "");
    }

    /**
     * Acao LAN volume_set {percent 0..100}: escopo navigate (ver
     * AgentAccess), mesmo rate limit dos comandos de voz. Mapeia
     * o percentual para a faixa real lida do aparelho, aplica,
     * le de volta e declara a interpretacao ("volume em 40%").
     */
    private JSONObject volumeSetAction(JSONObject req)
            throws Exception {
        JSONObject o = new JSONObject();
        if (!VOICE_COMMAND_LIMITER.tryAcquire(
                System.currentTimeMillis())) {
            o.put("ok", false);
            o.put("executed", false);
            o.put("error", "rate_limited");
            o.put("limit_per_min", VoiceGuard.COMMAND_PER_MIN);
            return o;
        }
        double raw = req.optDouble("percent", Double.NaN);
        if (Double.isNaN(raw) || raw != Math.floor(raw)
                || raw < 0 || raw > 100) {
            o.put("ok", false);
            o.put("executed", false);
            o.put("error", "volume_percent_out_of_range");
            o.put("reply_text", "Volume vai de zero a cem por "
                    + "cento.");
            return o;
        }
        applyVolumePercent((int) raw, o);
        return o;
    }

    /** Aplica percentual, le de volta, respeita o duck. */
    private void applyVolumePercent(int percent, JSONObject o)
            throws Exception {
        android.media.AudioManager am =
                (android.media.AudioManager) appContext
                        .getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            o.put("ok", false);
            o.put("executed", false);
            o.put("error", "audio_service_unavailable");
            o.put("reply_text", "");
            return;
        }
        int max = am.getStreamMaxVolume(
                android.media.AudioManager.STREAM_MUSIC);
        int level = VoiceCommand.percentToLevel(percent, max);
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                level, 0);
        // Duck do pula-anuncios: o pedido vira alvo de
        // restauracao, o fim do anuncio nao desfaz o usuario.
        boolean duck = AdSkipper.noteUserVolumeSet(appContext,
                level);
        int applied = am.getStreamVolume(
                android.media.AudioManager.STREAM_MUSIC);
        o.put("ok", true);
        o.put("executed", true);
        o.put("percent_requested", percent);
        o.put("volume", applied);
        o.put("volume_max", max);
        o.put("volume_percent_applied",
                VoiceCommand.levelToPercent(applied, max));
        o.put("muted", am.isStreamMute(
                android.media.AudioManager.STREAM_MUSIC));
        o.put("duck_active", duck);
        o.put("reply_text", "Volume em " + percent + "%."
                + (duck ? " Vale também quando o anúncio acabar."
                        : ""));
    }

    private void putVolume(JSONObject o) throws Exception {
        android.media.AudioManager am = (android.media.AudioManager)
                appContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        o.put("volume", am.getStreamVolume(
                android.media.AudioManager.STREAM_MUSIC));
        o.put("volume_max", am.getStreamMaxVolume(
                android.media.AudioManager.STREAM_MUSIC));
        o.put("muted", am.isStreamMute(
                android.media.AudioManager.STREAM_MUSIC));
    }

    private static String joinPt(java.util.List<String> items) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) b.append(i == items.size() - 1 ? " ou " : ", ");
            b.append(items.get(i));
        }
        return b.toString();
    }

    // v4.50: direct injection helper (JarvisInputHelper, shell
    // app_process, InputManager inject, no `input` process per key).
    // No PING round-trip per command and no slow ShellSession reserve:
    // send on a persistent loopback socket and wait only for the
    // post-injection ACK (milliseconds). Timeout = helper down,
    // reported honestly; volume/home/IME keep legitimate reserves.
    private synchronized boolean helperSend(String msg) {
        helperLastInjectMs = -1L;
        try {
            if (helperSocket == null || helperSocket.isClosed()) {
                helperSocket = new java.net.DatagramSocket();
                helperSocket.setSoTimeout(300);
            }
            java.net.InetAddress loop =
                    java.net.InetAddress.getByName("127.0.0.1");
            byte[] b = (InputHelperBootstrap.authPrefix(appContext)
                    + msg).getBytes(StandardCharsets.UTF_8);
            helperSocket.send(new java.net.DatagramPacket(
                    b, b.length, loop, 18769));
            byte[] buf = new byte[128];
            java.net.DatagramPacket reply =
                    new java.net.DatagramPacket(buf, buf.length);
            helperSocket.receive(reply);
            String r = new String(reply.getData(), 0, reply.getLength(),
                    StandardCharsets.UTF_8).trim();
            helperAlive = r.startsWith("OK") || r.startsWith("PONG");
            helperLastError = helperAlive ? "" : "helper_reply_" + r;
            helperLastAckTs = System.currentTimeMillis();
            String[] parts = r.split(" ");
            if (parts.length > 1) {
                try { helperLastInjectMs = Long.parseLong(parts[1]); }
                catch (Exception ignored) {}
            }
            return r.startsWith("OK");
        } catch (Exception e) {
            helperAlive = false;
            helperLastError = "helper_" + e.getClass().getSimpleName();
            return false;
        }
    }

    /** Mouse lane: fire-and-forget hover so the real system pointer
     *  follows the overlay; never waits for an ACK. */
    private void helperHover(int px, int py) {
        try {
            synchronized (this) {
                if (helperHoverSocket == null || helperHoverSocket.isClosed()) {
                    helperHoverSocket = new java.net.DatagramSocket();
                }
            }
            byte[] b = (InputHelperBootstrap.authPrefix(appContext)
                    + "HOVER " + px + " " + py)
                    .getBytes(StandardCharsets.UTF_8);
            helperHoverSocket.send(new java.net.DatagramPacket(b, b.length,
                    java.net.InetAddress.getByName("127.0.0.1"), 18769));
        } catch (Exception ignored) {}
    }

    /** Pedido ao helper com resposta textual (A11Y_* devolve estado). */
    private synchronized String helperRequest(String msg, int timeoutMs) {
        try {
            if (helperSocket == null || helperSocket.isClosed()) {
                helperSocket = new java.net.DatagramSocket();
            }
            helperSocket.setSoTimeout(timeoutMs);
            java.net.InetAddress loop =
                    java.net.InetAddress.getByName("127.0.0.1");
            byte[] b = (InputHelperBootstrap.authPrefix(appContext)
                    + msg).getBytes(StandardCharsets.UTF_8);
            helperSocket.send(new java.net.DatagramPacket(
                    b, b.length, loop, 18769));
            byte[] buf = new byte[512];
            java.net.DatagramPacket reply =
                    new java.net.DatagramPacket(buf, buf.length);
            helperSocket.receive(reply);
            String r = new String(reply.getData(), 0, reply.getLength(),
                    StandardCharsets.UTF_8).trim();
            helperAlive = r.startsWith("OK") || r.startsWith("PONG");
            helperLastAckTs = System.currentTimeMillis();
            return r;
        } catch (Exception e) {
            helperAlive = false;
            return "";
        } finally {
            try {
                if (helperSocket != null) helperSocket.setSoTimeout(300);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Canal de acessibilidade tipado (paridade MuseDive). Habilitar
     * passa pelo helper shell com componente fixo, preservando
     * servicos existentes e com read-back; se a build recusar, o erro
     * declara o estado real e os comandos internos seguem principais.
     * Rotulo sensivel: dono ja e a aprovacao; IA pareada precisa de
     * digest do comando exato, uso unico.
     */
    private JSONObject a11yCommand(String action, JSONObject req,
            boolean callerOwner, String presented) throws Exception {
        long started = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        if ("a11y_status".equals(action)) {
            out = JarvisAccessibilityService.statusJson(appContext);
            String helper = helperRequest("A11Y_STATUS", 3000);
            out.put("a11y_helper_reply", helper.isEmpty()
                    ? "helper_down" : helper);
        } else if ("a11y_enable".equals(action)
                || "a11y_disable".equals(action)) {
            String helper = helperRequest(
                    "a11y_enable".equals(action) ? "A11Y_ENABLE" : "A11Y_DISABLE",
                    5000);
            out.put("ok", helper.startsWith("OK"));
            out.put("a11y_helper_reply", helper.isEmpty()
                    ? "helper_down" : helper);
            out.put("a11y_connected",
                    JarvisAccessibilityService.isConnected());
            out.put("physical_proof", helper.startsWith("OK")
                    ? "settings_readback_ok_service_may_need_moment"
                    : "pending_projector_on_or_build_refused");
            if (!helper.startsWith("OK")) {
                out.put("error", helper.isEmpty()
                        ? "helper_down" : "a11y_enable_refused_by_build");
            }
        } else if ("a11y_pause".equals(action)) {
            State.setA11yPaused(appContext, true);
            out.put("ok", true);
            out.put("a11y_paused", true);
        } else if ("a11y_resume".equals(action)) {
            State.setA11yPaused(appContext, false);
            out.put("ok", true);
            out.put("a11y_paused", false);
        } else if ("a11y_stop".equals(action)) {
            JarvisAccessibilityService.stopAutomation(appContext);
            out.put("ok", true);
            out.put("a11y_paused", true);
            out.put("a11y_connected",
                    JarvisAccessibilityService.isConnected());
        } else if ("a11y_configure".equals(action)) {
            // Escopo admin no AgentAccess: so o dono chega aqui.
            if (req.has("blocked_packages")) {
                State.setA11yBlockedPackages(appContext,
                        req.optString("blocked_packages", ""));
            }
            if (req.has("kill_switch_packages")) {
                State.setA11yKillSwitchPackages(appContext,
                        req.optString("kill_switch_packages", ""));
            }
            out.put("ok", true);
            out.put("a11y_blocked_packages_count",
                    State.a11yBlockedPackages(appContext).size());
            out.put("a11y_kill_switch_packages_count",
                    State.a11yKillSwitchPackages(appContext).size());
        } else if ("a11y_snapshot".equals(action)) {
            out = JarvisAccessibilityService.snapshot();
        } else if ("a11y_screenshot".equals(action)) {
            out = JarvisAccessibilityService.screenshot();
        } else if ("a11y_action".equals(action)) {
            JSONObject inner = req.optJSONObject("a11y");
            if (inner == null) {
                out.put("ok", false);
                out.put("error", "a11y_object_required");
            } else if (callerOwner) {
                out = JarvisAccessibilityService.action(inner, true);
            } else {
                JSONObject probe =
                        JarvisAccessibilityService.action(inner, false);
                if (!"confirmation_required".equals(
                        probe.optString("error"))) {
                    out = probe;
                } else {
                    String reason = AgentAccess.verifyAndConsumeDigestApproval(
                            appContext,
                            AgentAccess.clientIdFor(appContext, presented),
                            action,
                            AgentAccess.argumentsOf(req, "approval_id"),
                            req.optString("approval_id", null));
                    if ("ok".equals(reason)) {
                        out = JarvisAccessibilityService.action(inner, true);
                    } else {
                        out = probe;
                        out.put("digest_approval", reason);
                    }
                }
            }
        } else {
            out.put("ok", false);
            out.put("error", "unsupported_action");
        }
        String result = out.optString("error").isEmpty()
                ? (out.optBoolean("ok", false) ? "ok" : "refused")
                : out.optString("error");
        State.a11yTrace(appContext, action, result,
                System.currentTimeMillis() - started);
        return out;
    }

    /** Trace de tentativa HTTP/voz: o UDP ja grava no outer.
     *  Sem texto digitado nem coordenada, so comando/rota/erro. */
    private void traceRemote(String channel, String action,
            String key, boolean ok, String error, long started) {
        if ("udp".equals(channel)) return;
        State.buttonTrace(appContext,
                action + (key == null || key.isEmpty()
                        ? "" : ":" + key),
                channel, ok ? "ok" : "failed",
                ok ? "" : error,
                System.currentTimeMillis() - started);
    }

    private JSONObject remoteAction(String action, JSONObject req)
            throws Exception {
        return remoteAction(action, req, "http");
    }

    private JSONObject remoteAction(String action, JSONObject req,
            String channel) throws Exception {
        long started = System.currentTimeMillis();
        JSONObject o = new JSONObject();
        o.put("route", "wifi");
        if ("remote_move".equals(action)) {
            double nx = LaserCursor.x() + req.optInt("dx", 0) / 1024.0;
            double ny = LaserCursor.y() + req.optInt("dy", 0) / 600.0;
            boolean shown = LaserCursor.move(appContext, nx, ny, 20.0);
            if (shown) helperHover(LaserCursor.pixelX(), LaserCursor.pixelY());
            o.put("ok", shown); o.put("x", LaserCursor.x());
            o.put("y", LaserCursor.y());
            if (!shown) o.put("error", "overlay_permission_missing");
            return o;
        }
        if ("remote_tap".equals(action)) {
            // v4.46: click exactly where the pointer is displayed.
            // Any x/y in the packet is ignored on purpose: applying
            // it moved the cursor before clicking (the v3.8 bug).
            int px = LaserCursor.pixelX(), py = LaserCursor.pixelY();
            int button = req.optInt("button", 1);
            LaserCursor.flash(appContext);
            boolean helperOk = helperSend(
                    "TAP " + px + " " + py + " " + button);
            boolean ok = helperOk;
            if (!ok) ok = InputHelperBootstrap.adbReserve(appContext,
                    "input tap " + px + " " + py);
            o.put("execution_route", HelperHealth.routeName(
                    helperOk, ok, "adb_reserve"));
            o.put("inject_ms", HelperHealth.honestInjectMs(
                    helperOk, helperLastInjectMs));
            traceRemote(channel, action, "", ok,
                    ok ? "" : "tap_injection_failed", started);
            o.put("ok", ok); o.put("executed", true);
            o.put("button", button);
            o.put("pixel_x", px); o.put("pixel_y", py);
            o.put("x", LaserCursor.x()); o.put("y", LaserCursor.y());
            State.log(appContext, "remote_tap button=" + button
                    + " at=" + px + "," + py + " ok=" + ok);
            if (!ok) o.put("error", "tap_injection_failed");
            return o;
        }
        if ("remote_scroll".equals(action)) {
            LaserCursor.touch(appContext);
            int ticks = req.optInt("ticks", 0);
            int px = LaserCursor.pixelX(), py = LaserCursor.pixelY();
            boolean helperOk = helperSend(
                    "SCROLL " + px + " " + py + " " + ticks);
            boolean ok = helperOk;
            if (!ok) ok = InputHelperBootstrap.adbReserve(appContext,
                    "input swipe " + px + " " + py + " " + px + " "
                    + (py - ticks * 120) + " 200");
            o.put("execution_route", HelperHealth.routeName(
                    helperOk, ok, "adb_reserve"));
            o.put("inject_ms", HelperHealth.honestInjectMs(
                    helperOk, helperLastInjectMs));
            traceRemote(channel, action, "", ok,
                    ok ? "" : "scroll_injection_failed", started);
            o.put("ok", ok);
            if (!ok) o.put("error", "scroll_injection_failed");
            return o;
        }
        if ("remote_text".equals(action)) {
            String text = sanitize(req.optString("text", ""));
            boolean imeOk = JarvisIme.sendText(text);
            boolean helperOk = false;
            boolean ok = imeOk;
            if (!ok) {
                helperOk = helperSend("TEXT "
                        + android.util.Base64.encodeToString(
                        text.getBytes(StandardCharsets.UTF_8),
                        android.util.Base64.NO_WRAP));
                ok = helperOk;
            }
            o.put("execution_route", HelperHealth.routeName(
                    helperOk, imeOk, "ime"));
            o.put("inject_ms", HelperHealth.honestInjectMs(
                    helperOk, helperLastInjectMs));
            traceRemote(channel, action, "", ok,
                    ok ? "" : "ime_not_active_or_helper_down", started);
            o.put("ok", ok);
            if (!ok) o.put("error", "ime_not_active_or_helper_down");
            return o;
        }
        // remote_key
        String key = req.optString("key", "");
        int code;
        if ("up".equals(key)) code = 19;
        else if ("down".equals(key)) code = 20;
        else if ("left".equals(key)) code = 21;
        else if ("right".equals(key)) code = 22;
        else if ("ok".equals(key)) code = 23;
        else if ("back".equals(key)) code = 4;
        else if ("home".equals(key)) code = 3;
        else if ("vol_up".equals(key)) code = 24;
        else if ("vol_down".equals(key)) code = 25;
        else if ("play_pause".equals(key)) code = 85;
        else if ("next".equals(key)) code = 87;
        else if ("prev".equals(key)) code = 88;
        else if ("backspace".equals(key)) code = 67;
        else code = 0;
        if (code == 0) {
            o.put("ok", false); o.put("error", "unknown_key");
            o.put("execution_route", "none");
            traceRemote(channel, action, key, false,
                    "unknown_key", started);
            return o;
        }
        boolean helperOk = helperSend("KEY " + code);
        boolean ok = helperOk;
        String reserveName = "adb_reserve";
        if (!ok) ok = InputHelperBootstrap.adbReserve(appContext,
                "input keyevent " + code);
        if (!ok && (code == 24 || code == 25)) {
            android.media.AudioManager am = (android.media.AudioManager)
                    appContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        code == 24 ? android.media.AudioManager.ADJUST_RAISE
                                   : android.media.AudioManager.ADJUST_LOWER, 0);
                ok = true;
                reserveName = "audio_manager";
            }
        }
        if (!ok && code == 3) {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                appContext.startActivity(home); ok = true;
                reserveName = "home_intent";
            } catch (Exception ignored) {}
        }
        o.put("ok", ok); o.put("key", key); o.put("keycode", code);
        o.put("execution_route", HelperHealth.routeName(
                helperOk, ok, reserveName));
        o.put("inject_ms", HelperHealth.honestInjectMs(
                helperOk, helperLastInjectMs));
        traceRemote(channel, action, key, ok,
                ok ? "" : "key_injection_failed", started);
        if (!ok) {
            o.put("error", "key_injection_failed");
            o.put("helper_error", helperLastError);
            o.put("helper_bootstrap",
                    InputHelperBootstrap.lastResult());
            // Botao falhou: religa o helper ja, sem esperar o gate.
            InputHelperBootstrap.kick(appContext);
        }
        return o;
    }

    private int versionCode() {
        try {
            return (int) appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0)
                    .getLongVersionCode();
        } catch (Exception e) { return 0; }
    }

    private String versionName() {
        try {
            String v = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) { return ""; }
    }

    private boolean isHomeDefault() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = appContext.getPackageManager()
                    .resolveActivity(home, 0);
            return ri != null && ri.activityInfo != null
                    && appContext.getPackageName().equals(ri.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    private static java.util.Map<String, String> parseQuery(String query) {
        java.util.Map<String, String> out = new HashMap<>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private File inboxDir() {
        File dir = new File(appContext.getExternalFilesDir(null), "Download");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File publicDownload() {
        return Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
    }

    private static String safeName(String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.isEmpty() || n.contains("/") || n.contains("\\")
                || n.contains("..") || n.length() > 180) return null;
        return n;
    }

    private File findFile(String name) {
        String n = safeName(name);
        if (n == null) return null;
        File f = new File(inboxDir(), n);
        if (f.isFile()) return f;
        File pub = new File(publicDownload(), n);
        return pub.isFile() ? pub : null;
    }

    private JSONObject packages() throws Exception {
        JSONArray arr = new JSONArray();
        java.util.List<PackageInfo> pkgs = appContext.getPackageManager()
                .getInstalledPackages(0);
        for (PackageInfo pi : pkgs) {
            ApplicationInfo ai = pi.applicationInfo;
            JSONObject o = new JSONObject();
            o.put("package", pi.packageName);
            o.put("label", ai == null ? pi.packageName
                    : String.valueOf(appContext.getPackageManager()
                            .getApplicationLabel(ai)));
            o.put("version_name", pi.versionName == null ? "" : pi.versionName);
            o.put("system", ai != null
                    && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
            o.put("enabled", ai == null || ai.enabled);
            o.put("apk_bytes", Tools.apkBytes(appContext, pi.packageName));
            o.put("total_bytes", Tools.totalBytes(appContext, pi.packageName));
            arr.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("count", arr.length());
        out.put("packages", arr);
        return out;
    }

    private JSONObject files(String query) throws Exception {
        java.util.Map<String, String> q = parseQuery(query);
        boolean hash = "1".equals(q.get("hash"));
        JSONArray arr = new JSONArray();
        File[] dirs = new File[]{inboxDir(), publicDownload()};
        String[] names = new String[]{"jarvis_inbox", "download"};
        for (int d = 0; d < dirs.length; d++) {
            File[] list = dirs[d] == null ? null : dirs[d].listFiles();
            if (list == null) continue;
            for (File f : list) {
                if (!f.isFile()) continue;
                JSONObject o = new JSONObject();
                o.put("dir", names[d]);
                o.put("name", f.getName());
                o.put("bytes", f.length());
                o.put("mtime_ms", f.lastModified());
                if (hash) {
                    try { o.put("sha256", Tools.sha256(f)); }
                    catch (Exception ignored) {}
                }
                arr.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("files", arr);
        return out;
    }

    private void downloadFile(Socket socket, String query) throws Exception {
        java.util.Map<String, String> q = parseQuery(query);
        File f = findFile(q.get("name"));
        if (f == null) {
            respond(socket, 404, error("file_not_found"));
            return;
        }
        State.log(appContext, "file_download " + f.getName());
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                + "Content-Length: " + f.length()
                + "\r\nX-Jarvis-Sha256: " + Tools.sha256(f)
                + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            in.close();
        }
        os.flush();
    }


    // v4.65: Remote self-update. The launcher embeds the newest
    // Remote APK (assets/remote/, synced by sync-remote-asset.sh)
    // and serves version + APK only on this authenticated LAN
    // channel, so the phone updates in one tap, no folders.
    private JSONObject remoteVersion() throws Exception {
        InputStream in = appContext.getAssets().open(
                "remote/remote-version.json");
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new JSONObject(bos.toString("UTF-8"));
        } finally {
            in.close();
        }
    }

    private void serveRemoteApk(Socket socket) throws Exception {
        JSONObject meta = remoteVersion();
        long bytes = meta.optLong("bytes", 0);
        String sha = meta.optString("sha256", "");
        State.log(appContext, "remote_apk_download v"
                + meta.optString("version_name", "?"));
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/vnd.android.package-archive\r\n"
                + "Content-Length: " + bytes
                + "\r\nContent-Disposition: attachment; "
                + "filename=\"jarvis-remote.apk\""
                + "\r\nX-Jarvis-Sha256: " + sha
                + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        InputStream in = appContext.getAssets().open(
                "remote/jarvis-remote.apk");
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            in.close();
        }
        os.flush();
    }

    /**
     * Chave-mestra pela LAN so vale em modo dono. Em modo
     * cliente ela esta desligada: cliente escopado e a unica
     * credencial LAN, e voltar a dono exige presenca fisica.
     */
    private boolean ownerAuth(String presented) {
        return State.isOwnerMode(appContext)
                && State.tokenMatches(appContext, presented);
    }

    /**
     * v4.70 single-scan QR landing page, served by the projector
     * itself so the URL already carries the current IP and the
     * current token (dynamic QR, owner decision). With the
     * Remote installed, the deep link opens it and it saves
     * IP+token at once. Without it, the APK download starts by
     * itself (big button as fallback) and the pending session
     * bound to this phone's address lets the app connect alone
     * on first open after installing: one scan total. The token
     * only ever goes to the phone that scanned, never to a log.
     */
    private String setupHtml(String token, boolean valid,
            boolean clientMode) {
        String ip = localIp();
        String safeToken = valid && token != null ? token : "";
        String deepLink = clientMode
                ? ConnectQrPayload.deepLinkClient(ip, PORT, safeToken)
                : ConnectQrPayload.deepLink(ip, PORT, safeToken);
        String mobileLink = clientMode
                ? ConnectQrPayload.deepLinkMobileClient(
                        ip, PORT, safeToken)
                : ConnectQrPayload.deepLinkMobile(ip, PORT, safeToken);
        String apkParam = (clientMode ? "c=" : "t=") + safeToken;
        StringBuilder h = new StringBuilder();
        h.append("<!DOCTYPE html><html lang=\"pt-BR\"><head>")
         .append("<meta charset=\"utf-8\">")
         .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
         .append("<title>Jarvis Remote</title><style>")
         .append("body{font-family:sans-serif;background:#07101e;color:#fff;")
         .append("margin:0;padding:28px 20px;text-align:center}")
         .append("h1{color:#00c8ff;font-size:30px;margin:8px 0}")
         .append("p{font-size:19px;line-height:1.45;color:#d7e6f5}")
         .append(".btn{display:block;background:#00a8d8;color:#fff;")
         .append("font-size:22px;font-weight:bold;text-decoration:none;")
         .append("padding:18px;border-radius:14px;margin:22px auto;max-width:420px}")
         .append(".ghost{background:#13263f;color:#9fd8f2}")
         .append("ol{text-align:left;max-width:420px;margin:18px auto;")
         .append("font-size:19px;line-height:1.6;color:#d7e6f5}")
         .append("</style></head><body>");
        if (!valid) {
            h.append("<h1>Este QR Code ficou antigo</h1>")
             .append("<p>No projetor, abra <b>Conectar celular ")
             .append("(QR Code)</b> de novo e aponte a câmera para o ")
             .append("código novo da tela. Ele é gerado na hora, com o ")
             .append("endereço atual do projetor.</p>");
        } else {
            h.append("<h1>Conectar ao projetor</h1>")
             .append("<p id=\"msg\">Abrindo o aplicativo…</p>")
             .append("<a class=\"btn\" href=\"").append(mobileLink)
             .append("\">Abrir no Jarvis Mobile</a>")
             .append("<div id=\"dl\" style=\"display:none\">")
             .append("<p>Ainda não tem o controle no celular? ")
             .append("O download já vai começar.</p>")
             .append("<a class=\"btn\" id=\"dlbtn\" href=\"/remote/setup/apk?")
             .append(apkParam).append("\">Baixar o controle</a>")
             .append("<ol><li>Instale o aplicativo (o celular pode ")
             .append("pedir permissão uma vez)</li>")
             .append("<li>Abra o <b>Jarvis Mobile</b></li>")
             .append("<li>Pronto: ele se conecta sozinho. ")
             .append("<b>Não precisa ler o QR Code de novo.</b></li></ol>")
             .append("<p>Se demorar mais de 10 minutos para instalar, ")
             .append("aí sim aponte a câmera de novo para o QR Code ")
             .append("na tela do projetor.</p></div>")
             .append("<script>")
             .append("setTimeout(function(){location.href='")
             .append(mobileLink).append("';},300);")
             .append("setTimeout(function(){")
             .append("if(document.hidden)return;")
             .append("document.getElementById('dl').style.display='block';")
             .append("document.getElementById('msg').textContent=")
             .append("'Se o aplicativo não abriu, baixe ele aqui:';")
             .append("document.getElementById('dlbtn').click();")
             .append("},1800);")
             .append("</script>");
        }
        h.append("</body></html>");
        return h.toString();
    }

    private JSONObject upload(InputStream in, String query, String lenHeader)
            throws Exception {
        java.util.Map<String, String> q = parseQuery(query);
        String name = safeName(q.get("name"));
        String expected = q.get("sha256");
        long len;
        try {
            len = Long.parseLong(lenHeader == null ? "-1" : lenHeader);
        } catch (Exception e) {
            len = -1;
        }
        JSONObject out = new JSONObject();
        if (name == null || len < 0 || len > MAX_UPLOAD) {
            out.put("ok", false);
            out.put("error", "bad_upload");
            return out;
        }
        File tmp = new File(inboxDir(), name + ".part");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        FileOutputStream fos = new FileOutputStream(tmp);
        long read = 0;
        try {
            byte[] buf = new byte[16384];
            while (read < len) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, len - read));
                if (n < 0) break;
                fos.write(buf, 0, n);
                digest.update(buf, 0, n);
                read += n;
            }
        } finally {
            fos.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) sb.append(String.format("%02x", b));
        String sha = sb.toString();
        if (read != len || (expected != null && !expected.equalsIgnoreCase(sha))) {
            tmp.delete();
            out.put("ok", false);
            out.put("error", "hash_or_size_mismatch");
            out.put("sha256", sha);
            return out;
        }
        File dest = new File(inboxDir(), name);
        if (dest.exists()) dest.delete();
        boolean renamed = tmp.renameTo(dest);
        State.log(appContext, "file_upload " + name + " bytes=" + read);
        out.put("ok", renamed);
        out.put("name", name);
        out.put("bytes", read);
        out.put("sha256", sha);
        out.put("dir", "jarvis_inbox");
        return out;
    }

    private Intent settingsIntent(String target) {
        String action;
        if ("wifi".equals(target)) action = Settings.ACTION_WIFI_SETTINGS;
        else if ("bluetooth".equals(target)) action = Settings.ACTION_BLUETOOTH_SETTINGS;
        else if ("display".equals(target)) action = Settings.ACTION_DISPLAY_SETTINGS;
        else if ("sound".equals(target)) action = Settings.ACTION_SOUND_SETTINGS;
        else if ("apps".equals(target)) action = Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS;
        else if ("storage".equals(target)) action = Settings.ACTION_INTERNAL_STORAGE_SETTINGS;
        else if ("developer".equals(target)) action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS;
        else if ("about".equals(target)) action = Settings.ACTION_DEVICE_INFO_SETTINGS;
        else if ("home".equals(target)) action = Settings.ACTION_HOME_SETTINGS;
        else if ("default_apps".equals(target)) action = Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS;
        else if ("date".equals(target)) action = Settings.ACTION_DATE_SETTINGS;
        else if ("locale".equals(target)) action = Settings.ACTION_LOCALE_SETTINGS;
        else if ("security".equals(target)) action = Settings.ACTION_SECURITY_SETTINGS;
        else if ("cast".equals(target)) action = Settings.ACTION_CAST_SETTINGS;
        else if ("input_method".equals(target)) action = Settings.ACTION_INPUT_METHOD_SETTINGS;
        else if ("usage_access".equals(target)) action = Settings.ACTION_USAGE_ACCESS_SETTINGS;
        else if ("settings".equals(target)) action = Settings.ACTION_SETTINGS;
        else return null;
        return new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /**
     * Adaptive MJPEG mirror: sends a JPEG frame only when the captured
     * image actually changed (hash diff), capped near 8 fps, so a static
     * projector screen costs almost nothing on the LAN. Requires the
     * user's MediaProjection consent session to be active.
     */
    private void streamMjpeg(Socket socket) throws Exception {
        if (!CaptureManager.isActive()) {
            respond(socket, 409, error("capture_not_authorized"));
            return;
        }
        socket.setSoTimeout(0);
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=jarvisframe\r\n"
                + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.flush();
        int sentHash = 0;
        long deadline = System.currentTimeMillis() + 10 * 60 * 1000L;
        while (CaptureManager.isActive()
                && System.currentTimeMillis() < deadline) {
            byte[] jpeg = CaptureManager.lastJpeg();
            int hash = CaptureManager.lastHash();
            if (jpeg != null && hash != sentHash) {
                os.write(("--jarvisframe\r\nContent-Type: image/jpeg\r\n"
                        + "Content-Length: " + jpeg.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                os.write(jpeg);
                os.write("\r\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                sentHash = hash;
            }
            Thread.sleep(60L);
        }
    }

    private void respondHtml(Socket socket, String html) throws Exception {
        byte[] payload = html.getBytes(StandardCharsets.UTF_8);
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + payload.length
                + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.write(payload);
        os.flush();
    }


    /**
     * Laser click at the current cursor position. Injection route is
     * `input tap` from the app uid; on stock Android that is denied
     * (INJECT_EVENTS is signature/shell), so the result reports the
     * real exit code instead of pretending. dry=true only reports the
     * target coordinates (used to verify without touching the video).
     */
    private JSONObject laserClick(boolean dry) throws Exception {
        JSONObject o = new JSONObject();
        int px = LaserCursor.pixelX();
        int py = LaserCursor.pixelY();
        o.put("x", LaserCursor.x());
        o.put("y", LaserCursor.y());
        o.put("target_x", LaserCursor.targetX());
        o.put("target_y", LaserCursor.targetY());
        o.put("pixel_x", px);
        o.put("pixel_y", py);
        o.put("laser_showing", LaserCursor.isShowing());
        LaserCursor.flash(appContext);
        if (dry) {
            o.put("ok", true);
            o.put("dry", true);
            o.put("executed", false);
            return o;
        }
        ShellSession.JSONObjectExec r = ShellSession.exec(appContext,
                "input tap " + px + " " + py, 5);
        o.put("executed", true);
        o.put("exit_code", r.exitCode);
        o.put("ok", r.exitCode == 0 && !r.timedOut);
        if (r.exitCode != 0) {
            o.put("error", "click_injection_failed");
            o.put("hint", "sem acessibilidade, clique dentro de app exige "
                    + "shell autorizado (ADB temporario) ou HID Bluetooth");
            String outText = r.output == null ? "" : r.output.trim();
            if (outText.length() > 300) outText = outText.substring(0, 300);
            o.put("output", outText);
        }
        State.log(appContext, "laser_click " + px + "," + py
                + " exit=" + r.exitCode);
        return o;
    }

    /**
     * Phone laser page (v4.14): gyroscope pointer with center
     * calibration, sensitivity and smoothing sliders, click button and
     * a touchpad fallback. Motion sensors need a secure context, so
     * this page is meant to be opened on the HTTPS port; over plain
     * HTTP the touchpad still works and the page says why.
     */
    private String laserHtml(String token) {
        String safeToken = token == null ? "" : token.replaceAll("[^A-Za-z0-9]", "");
        return "<!doctype html><html lang=pt-BR><head><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>Jarvis — mouse laser</title>"
            + "<style>body{background:#07101e;color:#fff;font-family:sans-serif;"
            + "margin:14px}button{background:#12223c;color:#fff;border:1px solid #2d507d;"
            + "border-radius:12px;padding:16px;margin:4px;font-size:17px;flex:1}"
            + ".row{display:flex;flex-wrap:wrap}input[type=range]{width:100%;height:36px}"
            + "#pad{background:#0b1a30;border:2px dashed #2d507d;border-radius:14px;"
            + "height:180px;display:flex;align-items:center;justify-content:center;"
            + "color:#9fc6e8;touch-action:none;margin:8px 0}"
            + "#click{background:#5c1010;border-color:#a33;font-size:22px;padding:22px}"
            + "#status{color:#9fc6e8;min-height:44px}</style></head><body>"
            + "<h2>Mouse laser do projetor</h2>"
            + "<p id=status>1) Toque em Ativar giroscópio. 2) Aponte o celular "
            + "para o centro da tela e toque em Calibrar centro. 3) Mova como "
            + "um laser e ajuste a sensibilidade.</p>"
            + "<div class=row><button id=gyro>Ativar giroscópio</button>"
            + "<button id=cal>Calibrar centro</button></div>"
            + "<div class=row><button id=click>CLIQUE</button></div>"
            + "<label>Sensibilidade (graus para atravessar a tela): "
            + "<b id=sensVal>28</b></label>"
            + "<input id=sens type=range min=10 max=60 value=28>"
            + "<label>Suavização: <b id=smoothVal>55</b>%</label>"
            + "<input id=smooth type=range min=0 max=90 value=55>"
            + "<div class=row><button id=invx>Inverter X</button>"
            + "<button id=invy>Inverter Y</button>"
            + "<button id=off>Desligar laser</button></div>"
            + "<div class=row><button id=standby>Standby (apagar tela)</button>"
            + "<button id=wake>Acordar projetor</button></div>"
            + "<div id=pad>Reserva sem giroscópio: arraste o dedo aqui</div>"
            + "<script>const T='" + safeToken + "';"
            + "let cx=0.5,cy=0.5,tx=0.5,ty=0.5,a0=null,b0=null,lastA=null,lastB=null,lastG=null;"
            + "let q0=null,rightX=1,rightY=0;"
            + "let invX=1,invY=1,sensor=false,lastSend=0,sentX=-1,sentY=-1;"
            + "let accepted=null,pending=null,calSamples=null,calStart=0;"
            + "let rafId=0,lastFrame=0,rejected=0,lastScreenAngle=null;"
            + "let fx=null,fy=null,fdx=0,fdy=0,filterT=0,vx=0,vy=0,ax=0,ay=0;"
            + "let moveInFlight=false,moveQueued=null,moveSeq=0,moveWaiters=[];let ws=null,wsReady=false;const laserSession=Math.random().toString(36).slice(2);"
            + "const st=document.getElementById('status');"
            + "function post(url,body){return fetch(url,{method:'POST',"
            + "headers:{'X-Jarvis-Token':T,'Content-Type':'application/json'},"
            + "body:JSON.stringify(body||{})}).catch(()=>null)}"
            + "function clamp(v){return Math.max(0,Math.min(1,v))}"
            + "function wrap(d){while(d>180)d-=360;while(d<-180)d+=360;return d}"
            + "function median(a){const s=a.slice().sort((x,y)=>x-y);"
            + "const m=s.length>>1;return s.length%2?s[m]:(s[m-1]+s[m])/2}"
            + "function dead(v){const dz=0.45;return v-dz*Math.tanh(v/dz)}"
            + "function lowAlpha(cutoff,dt){const tau=1/(2*Math.PI*cutoff);"
            + "return 1/(1+tau/Math.max(dt,0.001))}"
            + "function resetFilter(){fx=fy=prx=pry=null;fdx=fdy=0;filterT=0;"
            + "vx=vy=ax=ay=0}"
            + "function oneEuro(x,y,now){const sm=+document.getElementById('smooth').value;"
            + "if(fx===null||!filterT){fx=prx=x;fy=pry=y;fdx=fdy=0;filterT=now;return{x:fx,y:fy}}"
            + "let dt=(now-filterT)/1000;filterT=now;"
            + "if(!(dt>0)||dt>0.25){fx=prx=x;fy=pry=y;fdx=fdy=0;return{x:fx,y:fy}}"
            + "dt=Math.max(dt,0.004);const da=lowAlpha(4,dt);"
            + "fdx+=da*((x-prx)/dt-fdx);fdy+=da*((y-pry)/dt-fdy);prx=x;pry=y;"
            + "const minCutoff=9.5-sm*0.055,beta=0.35;"
            + "const cxCut=minCutoff+beta*Math.abs(fdx);"
            + "const cyCut=minCutoff+beta*Math.abs(fdy);"
            + "fx+=lowAlpha(cxCut,dt)*(x-fx);"
            + "fy+=lowAlpha(cyCut,dt)*(y-fy);return{x:fx,y:fy}}"
            + "function curve(v,sens){const n=Math.max(-1,Math.min(1,v/sens));"
            + "return Math.sign(n)*Math.pow(Math.abs(n),1.35)*0.5}"
            + "function screenAngle(){let a=0;if(screen.orientation&&"
            + "typeof screen.orientation.angle==='number')a=screen.orientation.angle;"
            + "else if(typeof window.orientation==='number')a=window.orientation;"
            + "return ((a%360)+360)%360}"
            + "function orientDelta(dx,dy){const a=screenAngle();"
            + "if(a===90)return{x:dy,y:-dx};if(a===180)return{x:-dx,y:-dy};"
            + "if(a===270)return{x:-dy,y:dx};return{x:dx,y:dy}}"
            // v4.25: decoupled axes. Euler alpha/beta deltas couple when
            // the hand is rolled/pitched (yaw leaks into beta, worse near
            // beta=90), so the left side sank. Instead keep the full
            // calibration orientation as a quaternion and read the
            // world-frame relative rotation vector: its z component is
            // pure yaw, its component along the calibration right axis
            // is pure pitch. Roll about the pointing axis moves neither.
            + "function quat(a,b,g){const d=Math.PI/360;"
            + "const qa=[Math.cos(a*d),0,0,Math.sin(a*d)];"
            + "const qb=[Math.cos(b*d),Math.sin(b*d),0,0];"
            + "const qg=[Math.cos(g*d),0,Math.sin(g*d),0];"
            + "return qmul(qmul(qa,qb),qg)}"
            + "function qmul(p,q){return[p[0]*q[0]-p[1]*q[1]-p[2]*q[2]-p[3]*q[3],"
            + "p[0]*q[1]+p[1]*q[0]+p[2]*q[3]-p[3]*q[2],"
            + "p[0]*q[2]-p[1]*q[3]+p[2]*q[0]+p[3]*q[1],"
            + "p[0]*q[3]+p[1]*q[2]-p[2]*q[1]+p[3]*q[0]]}"
            + "function setCalQuat(q){q0=q;"
            + "let rx=1-2*(q[2]*q[2]+q[3]*q[3]),ry=2*(q[1]*q[2]+q[3]*q[0]);"
            + "const n=Math.hypot(rx,ry);"
            + "if(n>1e-6){rightX=rx/n;rightY=ry/n}else{rightX=1;rightY=0}}"
            + "function rotDelta(a,b,g){const q=quat(a,b,g);"
            + "let r=qmul(q,[q0[0],-q0[1],-q0[2],-q0[3]]);"
            + "if(r[0]<0)r=r.map(v=>-v);"
            + "const s=Math.hypot(r[1],r[2],r[3]);"
            + "if(s<1e-9)return{x:0,y:0};"
            + "const ang=2*Math.atan2(s,r[0])*180/Math.PI;"
            + "const wx=r[1]/s*ang,wy=r[2]/s*ang,wz=r[3]/s*ang;"
            + "return{x:-wz,y:-(wx*rightX+wy*rightY)}}"
            + "function queueMove(x,y){moveQueued={x:x,y:y,"
            + "smooth:+document.getElementById('smooth').value,seq:++moveSeq,"
            + "session:laserSession,t:performance.now()};"
            + "if(wsReady&&ws&&ws.bufferedAmount<8192){"
            + "try{ws.send(JSON.stringify(moveQueued));moveQueued=null;"
            + "lastSend=performance.now();sentX=x;sentY=y;return}catch(e){}}"
            + "pumpMove()}"
            + "function connectWs(){try{ws=new WebSocket('wss://'+location.host"
            + "+'/laser/ws?token='+T);ws.onopen=()=>{wsReady=true};"
            + "ws.onclose=()=>{wsReady=false;setTimeout(connectWs,2000)};"
            + "ws.onerror=()=>{try{ws.close()}catch(e){}}}catch(e){}}"
            + "connectWs();"
            + "function pumpMove(){if(moveInFlight||!moveQueued)return;"
            + "const packet=moveQueued;moveQueued=null;moveInFlight=true;"
            + "lastSend=performance.now();sentX=packet.x;sentY=packet.y;"
            + "post('/laser/move',packet).then(()=>{moveInFlight=false;"
            + "if(moveQueued)pumpMove();else{const w=moveWaiters;moveWaiters=[];"
            + "w.forEach(fn=>fn())}})}"
            + "function send(force){const now=performance.now();"
            + "if(!force&&now-lastSend<8)return;"
            + "if(!force&&Math.abs(cx-sentX)<0.00015&&Math.abs(cy-sentY)<0.00015)return;"
            + "if(force){queueMove(cx,cy);return}"
            + "const lead=0.008,cap=0.008;"
            + "queueMove(clamp(cx+Math.max(-cap,Math.min(cap,vx*lead))),"
            + "clamp(cy+Math.max(-cap,Math.min(cap,vy*lead))))}"
            + "function flushMove(){send(true);"
            + "if(wsReady)return new Promise(r=>setTimeout(r,30));"
            + "if(!moveInFlight&&!moveQueued)return Promise.resolve();"
            + "return new Promise(r=>moveWaiters.push(r))}"
            + "function ensureLoop(){if(!rafId)rafId=requestAnimationFrame(frame)}"
            + "function frame(now){rafId=0;const dtMs=lastFrame?"
            + "Math.max(4,Math.min(50,now-lastFrame)):16;lastFrame=now;"
            + "const dt=dtMs/1000,dx=tx-cx,dy=ty-cy,err=Math.hypot(dx,dy);"
            + "const speed=Math.hypot(vx,vy);"
            + "if(err<0.00025&&speed<0.002){cx=tx;cy=ty;vx=vy=ax=ay=0;"
            + "send(true);lastFrame=0;return}"
            + "const sm=+document.getElementById('smooth').value;"
            + "const response=0.008+sm*0.00025;"
            + "let dvx=dx/response,dvy=dy/response;"
            + "const dv=Math.hypot(dvx,dvy),maxSpeed=3;"
            + "if(dv>maxSpeed){dvx*=maxSpeed/dv;dvy*=maxSpeed/dv}"
            + "let nax=(dvx-vx)/dt,nay=(dvy-vy)/dt;"
            + "const maxAccel=120,accel=Math.hypot(nax,nay);"
            + "if(accel>maxAccel){nax*=maxAccel/accel;nay*=maxAccel/accel}"
            + "const maxJerk=3000,jx=nax-ax,jy=nay-ay,jerk=Math.hypot(jx,jy);"
            + "const maxDelta=maxJerk*dt;"
            + "if(jerk>maxDelta){nax=ax+jx*maxDelta/jerk;nay=ay+jy*maxDelta/jerk}"
            + "ax=nax;ay=nay;vx+=ax*dt;vy+=ay*dt;"
            + "let stepX=vx*dt,stepY=vy*dt;"
            + "if((dx>0&&stepX>dx)||(dx<0&&stepX<dx)){stepX=dx;vx=dx/dt}"
            + "if((dy>0&&stepY>dy)||(dy<0&&stepY<dy)){stepY=dy;vy=dy/dt}"
            + "cx=clamp(cx+stepX);cy=clamp(cy+stepY);"
            + "if(cx===0||cx===1)vx=0;if(cy===0||cy===1)vy=0;"
            + "send(false);ensureLoop()}"
            + "function finishCalibration(){const first=calSamples[0].a;"
            + "a0=(first+median(calSamples.map(s=>wrap(s.a-first)))+360)%360;"
            + "b0=median(calSamples.map(s=>s.b));"
            + "const qs=calSamples.filter(s=>Number.isFinite(s.g))"
            + ".map(s=>quat(s.a,s.b,s.g));"
            + "if(qs.length){let best=qs[0],bestCost=Infinity;"
            + "for(const cand of qs){let cost=0;"
            + "for(const other of qs){const dot=Math.abs(cand[0]*other[0]"
            + "+cand[1]*other[1]+cand[2]*other[2]+cand[3]*other[3]);"
            + "cost+=1-Math.min(1,dot)}"
            + "if(cost<bestCost){bestCost=cost;best=cand}}"
            + "setCalQuat(best)}else q0=null;"
            + "calSamples=null;"
            + "accepted=null;pending=null;resetFilter();tx=ty=cx=cy=0.5;send(true);"
            + "st.textContent='Centro calibrado por amostras. Filtro anti-salto '"
            + "+'ativo; regule a sensibilidade.'}"
            + "function onOrient(e){if(!Number.isFinite(e.alpha)||"
            + "!Number.isFinite(e.beta))return;const now=e.timeStamp||performance.now();"
            + "lastA=e.alpha;lastB=e.beta;lastG=e.gamma;"
            + "if(!sensor){sensor=true;st.textContent='Giroscópio ativo. '"
            + "+'Aponte para o centro e calibre.'}"
            + "const angle=screenAngle();if(lastScreenAngle!==null&&"
            + "angle!==lastScreenAngle){accepted=null;pending=null;resetFilter();"
            + "st.textContent='Orientação do celular mudou. Calibre o centro de novo.'}"
            + "lastScreenAngle=angle;"
            + "if(calSamples){calSamples.push({a:e.alpha,b:e.beta,g:e.gamma});"
            + "if(calSamples.length>=18||now-calStart>=700)finishCalibration();return}"
            + "if(a0===null){a0=e.alpha;b0=e.beta;"
            + "if(Number.isFinite(e.gamma))setCalQuat(quat(e.alpha,e.beta,e.gamma))}"
            + "const raw=(q0&&Number.isFinite(e.gamma))"
            + "?rotDelta(e.alpha,e.beta,e.gamma)"
            + ":{x:wrap(a0-e.alpha),y:wrap(b0-e.beta)};"
            + "const d=orientDelta(raw.x,raw.y);"
            + "if(accepted){const dt=now-accepted.t;"
            + "if(dt>=0&&dt<250){const jump=Math.hypot(d.x-accepted.x,d.y-accepted.y);"
            + "const allowed=3+0.22*dt;"
            + "if(jump>allowed){rejected++;"
            + "if(pending&&now-pending.t<250&&"
            + "Math.hypot(d.x-pending.x,d.y-pending.y)<3)pending.count++;"
            + "else pending={x:d.x,y:d.y,t:now,count:1};"
            + "if(pending.count<3)return;resetFilter()}"
            + "else pending=null}}"
            + "accepted={x:d.x,y:d.y,t:now};"
            + "const filtered=oneEuro(d.x,d.y,now);"
            + "const sens=+document.getElementById('sens').value;"
            + "tx=clamp(0.5+invX*curve(dead(filtered.x),sens));"
            + "ty=clamp(0.5+invY*curve(dead(filtered.y),sens));ensureLoop()}"
            + "document.getElementById('gyro').onclick=async()=>{"
            + "if(!window.isSecureContext){st.textContent='Sem HTTPS o navegador '"
            + "+'não entrega o giroscópio. Abra o endereço https da porta 18767 '"
            + "+'e aceite o aviso uma vez. O touchpad abaixo funciona assim mesmo.';return}"
            + "try{if(typeof DeviceOrientationEvent!=='undefined'"
            + "&&DeviceOrientationEvent.requestPermission){"
            + "const r=await DeviceOrientationEvent.requestPermission();"
            + "if(r!=='granted'){st.textContent='Permissão de movimento negada.';return}}"
            + "}catch(err){}"
            + "window.removeEventListener('deviceorientation',onOrient);"
            + "window.addEventListener('deviceorientation',onOrient);"
            + "resetFilter();cx=cy=tx=ty=0.5;send(true);"
            + "st.textContent='Esperando o giroscópio… mexa o celular.';"
            + "setTimeout(()=>{if(!sensor)st.textContent='Nenhum evento de sensor. '"
            + "+'Confira a permissão de sensores de movimento do site no navegador.'},2500)};"
            + "document.getElementById('cal').onclick=()=>{"
            + "if(lastA===null){st.textContent='Ative o giroscópio primeiro.';return}"
            + "calSamples=[];calStart=performance.now();"
            + "st.textContent='Calibrando: segure apontando para o centro…';"
            + "setTimeout(()=>{if(calSamples&&calSamples.length>=3)"
            + "finishCalibration();else if(calSamples){calSamples=null;"
            + "st.textContent='Poucas amostras. Mexa um pouco e calibre de novo.'}},900)};"
            + "document.getElementById('click').onclick=async()=>{"
            + "await flushMove();const r=await post('/laser/click',{});"
            + "if(r){const j=await r.json().catch(()=>null);"
            + "st.textContent=j&&j.ok?'Clique enviado.':"
            + "'Clique não injetou neste firmware ('+((j&&j.error)||'erro')+'). '"
            + "+'O cursor é visual; clique dentro de app segue pela rota autorizada.'}};"
            + "document.getElementById('off').onclick=()=>{moveQueued=null;"
            + "post('/laser/hide',{});"
            + "st.textContent='Laser desligado.'};"
            + "document.getElementById('standby').onclick=async()=>{"
            + "if(!confirm('Apagar a tela do projetor (standby)? "
            + "A rede fica acordada para acordar pelo Jarvis.'))return;"
            + "st.textContent='Enviando standby…';"
            + "const r=await post('/cmd',{action:'standby',confirm:true});"
            + "if(!r){st.textContent='Sem resposta do projetor — confira "
            + "o aparelho; o botão físico continua sendo a volta.';return}"
            + "const j=await r.json().catch(()=>null);"
            + "st.textContent=j&&j.executed?'Standby executado: a tela deve "
            + "apagar. Acorde pelo botão Acordar projetor.':"
            + "'Standby não executou ('+((j&&j.error)||'erro')+').'};"
            + "document.getElementById('wake').onclick=async()=>{"
            + "st.textContent='Acordando o projetor…';"
            + "const r=await post('/cmd',{action:'wake'});"
            + "if(!r){st.textContent='Sem resposta do projetor — ele pode "
            + "ter dormido fundo; confira o aparelho.';return}"
            + "const j=await r.json().catch(()=>null);"
            + "st.textContent=j&&j.executed?'Projetor acordado.':"
            + "'Não confirmou acordar ('+((j&&j.error)||'erro')+').'};"
            + "document.getElementById('invx').onclick=e=>{invX*=-1;"
            + "e.target.textContent='Inverter X ('+(invX<0?'ligado':'desligado')+')'};"
            + "document.getElementById('invy').onclick=e=>{invY*=-1;"
            + "e.target.textContent='Inverter Y ('+(invY<0?'ligado':'desligado')+')'};"
            + "document.getElementById('sens').oninput=e=>"
            + "document.getElementById('sensVal').textContent=e.target.value;"
            + "document.getElementById('smooth').oninput=e=>{"
            + "document.getElementById('smoothVal').textContent=e.target.value;"
            + "send(true)};"
            + "const pad=document.getElementById('pad');let px=null,py=null;"
            + "pad.addEventListener('touchstart',e=>{const t=e.touches[0];"
            + "px=t.clientX;py=t.clientY},{passive:true});"
            + "pad.addEventListener('touchmove',e=>{const t=e.touches[0];"
            + "if(px===null)return;tx=clamp(tx+(t.clientX-px)/300);"
            + "ty=clamp(ty+(t.clientY-py)/300);px=t.clientX;py=t.clientY;ensureLoop();"
            + "e.preventDefault()},{passive:false});"
            + "</script></body></html>";
    }

    /**
     * Phone viewer: live mirror plus remote keys. Touch-back honesty:
     * Android blocks touch injection without accessibility/root, so taps
     * here send D-pad/OK/Home through the Jarvis IME route and, when the
     * HID companion runs on this same phone, mouse/key reports through
     * Bluetooth HID — the only route that clicks inside any app.
     */
    private String viewerHtml(String token) {
        String safeToken = token == null ? "" : token.replaceAll("[^A-Za-z0-9]", "");
        return "<!doctype html><html lang=pt-BR><head><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<title>Jarvis — tela do projetor</title>"
                + "<style>body{background:#07101e;color:#fff;font-family:sans-serif;"
                + "margin:12px}img{width:100%;border:2px solid #00c8ff;border-radius:10px}"
                + "button{background:#12223c;color:#fff;border:1px solid #2d507d;"
                + "border-radius:10px;padding:14px;margin:4px;font-size:16px}"
                + ".row{display:flex;flex-wrap:wrap}button{flex:1}</style></head><body>"
                + "<h2>Jarvis — tela do projetor</h2>"
                + "<img src='/stream.mjpg?token=" + safeToken + "' alt='tela do projetor'>"
                + "<p>Se a imagem não aparecer, autorize a captura no projetor: "
                + "Ferramentas Jarvis &gt; Captura de tela.</p>"
                + "<div class=row>"
                + "<button onclick=key('left')>←</button>"
                + "<button onclick=key('up')>↑</button>"
                + "<button onclick=key('down')>↓</button>"
                + "<button onclick=key('right')>→</button>"
                + "<button onclick=key('ok')>OK</button></div>"
                + "<div class=row>"
                + "<button onclick=key('back')>Voltar</button>"
                + "<button onclick=cmd('home')>Home</button>"
                + "<button onclick=key('menu')>Menu</button>"
                + "<button onclick=key('play_pause')>Play/Pause</button></div>"
                + "<div class=row>"
                + "<button onclick=hid('click')>Clique HID</button>"
                + "<button onclick=hidMove(-60,0)>Mouse ←</button>"
                + "<button onclick=hidMove(60,0)>Mouse →</button>"
                + "<button onclick=hidMove(0,-60)>Mouse ↑</button>"
                + "<button onclick=hidMove(0,60)>Mouse ↓</button></div>"
                + "<div class=row>"
                + "<button onclick=powerStandby()>Standby (apagar tela)</button>"
                + "<button onclick=cmd('wake')>Acordar projetor</button></div>"
                + "<p>Clique dentro de qualquer app exige o Jarvis Remote HID "
                + "aberto neste celular e pareado com o projetor. Sem ele, "
                + "as teclas vão pelo teclado Jarvis quando houver campo em foco.</p>"
                + "<script>const T='" + safeToken + "';"
                + "async function post(url,body,token){await fetch(url,{method:'POST',"
                + "headers:{'X-Jarvis-Token':token||T,'Content-Type':'application/json'},"
                + "body:JSON.stringify(body)}).catch(()=>{})}"
                + "function cmd(a){post('/cmd',{action:a})}"
                + "function powerStandby(){if(confirm('Apagar a tela "
                + "do projetor (standby)?'))post('/cmd',"
                + "{action:'standby',confirm:true})}"
                + "function key(k){post('/cmd',{action:'key',key:k});"
                + "post('http://127.0.0.1:18766/',{action:'key',key:k})}"
                + "function hid(a){post('http://127.0.0.1:18766/',{action:a,button:1})}"
                + "function hidMove(dx,dy){post('http://127.0.0.1:18766/',"
                + "{action:'mouse_move',dx:dx,dy:dy})}"
                + "</script></body></html>";
    }

    private static boolean isYoutubeUrl(String url) {
        try {
            String host = android.net.Uri.parse(url).getHost();
            return host != null && (host.equals("youtube.com")
                    || host.endsWith(".youtube.com")
                    || host.equals("youtu.be"));
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        String clean = s.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (clean.length() > MAX_MESSAGE) clean = clean.substring(0, MAX_MESSAGE);
        return clean;
    }

    private static JSONObject error(String code) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", code);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void respond(Socket socket, int status, JSONObject json) throws Exception {
        byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 400 ? "Bad Request"
                : status == 401 ? "Unauthorized" : status == 404 ? "Not Found"
                : status == 409 ? "Conflict"
                : status == 411 ? "Length Required"
                : status == 413 ? "Payload Too Large" : status == 429 ? "Too Many Requests"
                : status == 431 ? "Request Header Fields Too Large" : "Error";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + (Boolean.TRUE.equals(keepAliveResponse.get())
                        ? "Connection: keep-alive\r\nKeep-Alive: timeout=20\r\n\r\n"
                        : "Connection: close\r\n\r\n"))
                .getBytes(StandardCharsets.UTF_8));
        out.write(payload);
        OutputStream os = socket.getOutputStream();
        os.write(out.toByteArray());
        os.flush();
    }

    /**
     * 204 sem corpo (GET /voice/queue com fila vazia). O stop_seq
     * vai no header: e assim que o Remote, falando na rota phone e
     * pollando a fila, percebe um voice_stop e cala o celular.
     */
    private void respondNoContent(Socket socket, long stopSeq)
            throws Exception {
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 204 No Content\r\n"
                + "X-Jarvis-Stop-Seq: " + stopSeq + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    static String localIp() {
        String fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    String host = addr.getHostAddress();
                    if (addr.isLoopbackAddress() || host == null || host.indexOf(':') >= 0) {
                        continue;
                    }
                    String name = ni.getName() == null ? "" : ni.getName();
                    if (name.startsWith("wlan") || name.startsWith("eth")) return host;
                    if (fallback == null) fallback = host;
                }
            }
        } catch (Exception ignored) {
        }
        return fallback == null ? "?" : fallback;
    }
}
