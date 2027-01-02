package com.thedrackjesus.jarvislauncher;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Self-healing for the fast shell input helper.
 *
 * The helper must run as shell (InputManager injection), and this
 * firmware kills it when adbd restarts, setsid or not. So the
 * launcher watches it: when the helper stops answering an
 * authenticated ping, it (re)starts it from the jar embedded in
 * this APK through ADB. Proven 21/12 on this firmware: there is
 * no loopback-only adbd bind (listen_addrs creates no listener)
 * and closing ADB kills the helper, so ADB stays open with the
 * persist prop zeroed (reboot never reopens it by itself; this
 * watchdog reopens it when the helper needs it). The helper
 * channel itself requires the local secret from
 * State.helperSecret (shell-owned 0600 file), so another local app
 * cannot inject keys just by reaching loopback UDP.
 */
final class InputHelperBootstrap {
    private static volatile boolean watching;
    private static volatile long lastAttemptEndTs;
    private static volatile int attempts;
    private static volatile int consecutiveFailures;
    private static volatile boolean lastSent;
    private static volatile boolean lastAlive;
    private static volatile boolean lastKeyOk;
    private static volatile String lastResult = "not_checked";

    private InputHelperBootstrap() {}

    static String lastResult() { return lastResult; }
    static boolean lastSent() { return lastSent; }
    static boolean lastAlive() { return lastAlive; }
    static boolean lastKeyOk() { return lastKeyOk; }

    private static void record(Context ctx, String result) {
        lastResult = result;
        State.setHelperBootstrap(ctx, result,
                System.currentTimeMillis(), attempts);
        State.log(ctx, "input_helper " + result
                + " attempts=" + attempts);
    }

    /** A button just failed: do not wait for the retry gate. */
    static void kick(Context ctx) {
        lastAttemptEndTs = 0L;
        ensureWatching(ctx);
    }

    static synchronized void ensureWatching(final Context ctx) {
        if (watching) return;
        watching = true;
        try { AdbAuth.keyPair(ctx); } catch (Exception ignored) {}
        if ("not_checked".equals(lastResult)) {
            lastResult = State.helperBootstrapResult(ctx);
            attempts = State.helperBootstrapAttempts(ctx);
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (true) {
                        boolean alive = false;
                        try {
                            // Three pings before declaring death: a
                            // single 400ms timeout under load must
                            // never trigger an adbd restart, which
                            // would kill a healthy helper.
                            alive = pingHelper(ctx)
                                    || pingHelper(ctx)
                                    || pingHelper(ctx);
                            if (alive) {
                                consecutiveFailures = 0;
                                lastAlive = true;
                                if (!"helper_alive".equals(lastResult)
                                        && !lastResult.startsWith(
                                                "bootstrapped")) {
                                    record(ctx, "helper_alive");
                                }
                            } else if (System.currentTimeMillis()
                                    - lastAttemptEndTs
                                    > HelperHealth.backoffMs(
                                            consecutiveFailures)) {
                                // Backoff: gate fixo martelou
                                // 2.884 tentativas (31/12/2026).
                                attempts++;
                                bootstrap(ctx);
                                if (lastAlive && lastKeyOk) {
                                    consecutiveFailures = 0;
                                } else {
                                    consecutiveFailures++;
                                }
                                lastAttemptEndTs =
                                        System.currentTimeMillis();
                            }
                        } catch (Throwable ignored) {
                            // Watchdog must outlive any single
                            // failure, including Errors.
                        }
                        try {
                            Thread.sleep(alive ? 10000L : 2000L);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                } finally {
                    // Never leave watching=true with a dead thread:
                    // the next service start must re-arm us.
                    watching = false;
                }
            }
        }, "jarvis-input-helper-watch");
        t.setDaemon(true);
        t.start();
    }

    static String authPrefix(Context ctx) {
        return "AUTH " + State.helperSecret(ctx) + " ";
    }

    static boolean pingHelper(Context ctx) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(400);
            byte[] ping = (authPrefix(ctx) + "PING")
                    .getBytes(StandardCharsets.UTF_8);
            sock.send(new DatagramPacket(ping, ping.length,
                    InetAddress.getByName("127.0.0.1"), 18769));
            byte[] buf = new byte[64];
            DatagramPacket reply = new DatagramPacket(buf, buf.length);
            sock.receive(reply);
            String r = new String(reply.getData(), 0, reply.getLength(),
                    StandardCharsets.UTF_8);
            return r.startsWith("PONG");
        } catch (Exception e) {
            return false;
        } finally {
            if (sock != null) sock.close();
        }
    }

    private static File extractJar(Context ctx) throws Exception {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) dir = ctx.getFilesDir();
        File jar = new File(dir, "jarvis-input-helper.jar");
        InputStream in;
        try {
            in = ctx.getAssets().open("jarvis-input-helper.jar");
        } catch (Exception assetMissing) {
            // APK sem o jar embutido (4.82, 31/12/2026): o bootstrap
            // morria aqui e o D-pad ficava morto sem rastro. Reusa o
            // jar ja presente no aparelho; sem nenhum, o erro nomeia
            // a causa em vez de bootstrap_error generico.
            File tmp = new File(
                    "/data/local/tmp/jarvis-input-helper.jar");
            if (tmp.exists() && tmp.length() > 0) return tmp;
            if (jar.exists() && jar.length() > 0) return jar;
            record(ctx, "bootstrap_error_helper_jar_missing");
            throw assetMissing;
        }
        FileOutputStream out = new FileOutputStream(jar);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        out.close();
        jar.setReadable(true, false);
        return jar;
    }

    private static void sh(Context ctx, String cmd) {
        try { ShellSession.exec(ctx, cmd, 10); } catch (Exception ignored) {}
    }

    private static void bootstrap(Context ctx) {
        File staged = null;
        try {
            File jar = extractJar(ctx);
            // Secret staged next to the jar; the shell command copies
            // it to a shell-owned 0600 file and deletes this copy.
            staged = new File(jar.getParentFile(),
                    "jarvis-input-helper.secret");
            FileOutputStream sout = new FileOutputStream(staged);
            sout.write(State.helperSecret(ctx)
                    .getBytes(StandardCharsets.UTF_8));
            sout.close();
            // The whole start sequence runs detached (setsid +
            // background) and the ADB shell returns immediately.
            // Proven 21/12: running it inline, the old /proc kill
            // loop took >8s under load, the ADB socket timed out
            // and closed, adbd killed the shell before setsid ran
            // and the helper never started (buttons dead, jar
            // copied in a retry loop). Kill only pidof candidates,
            // never scan all of /proc, never match our own shell.
            String inner = (jar.getAbsolutePath().startsWith(
                    "/data/local/tmp/") ? "true; "
                    : "cp " + jar.getAbsolutePath()
                    + " /data/local/tmp/jarvis-input-helper.jar; ")
                    + "cp " + staged.getAbsolutePath()
                    + " /data/local/tmp/jarvis-input-helper.secret; "
                    + "chmod 600 "
                    + "/data/local/tmp/jarvis-input-helper.secret; "
                    + "rm -f " + staged.getAbsolutePath() + "; "
                    + "for p in $(pidof app_process); do "
                    + "c=$(tr \"\\000\" \" \" < /proc/$p/cmdline "
                    + "2>/dev/null); "
                    + "case \"$c\" in *JarvisInputHelper*) "
                    + "kill $p 2>/dev/null;; esac; done; sleep 1; "
                    + "CLASSPATH=/data/local/tmp/"
                    + "jarvis-input-helper.jar exec app_process "
                    + "/system/bin JarvisInputHelper "
                    + "/data/local/tmp/jarvis-input-helper.secret "
                    + ">> /data/local/tmp/jarvis-input-helper.log 2>&1";
            String cmd = "setsid sh -c '" + inner + "' "
                    + "</dev/null >/dev/null 2>&1 & echo started";
            // If ADB is already listening, use it as-is: restarting
            // adbd kills the helper on this firmware, so a restart
            // is only for the post-reboot state (no listener yet,
            // persist prop zeroed). listen_addrs must be cleared:
            // the loopback form left adbd with no listener at all.
            boolean sent = adbShell(ctx, cmd);
            lastSent = sent;
            if (!sent) {
                sh(ctx, "setprop persist.adb.tcp.port 0; "
                        + "setprop service.adb.listen_addrs \"\"; "
                        + "setprop service.adb.tcp.port 5555; "
                        + "setprop ctl.restart adbd");
                for (int i = 0; i < 30 && !sent; i++) {
                    try { Thread.sleep(500L); }
                    catch (InterruptedException ignored) {}
                    sent = adbShell(ctx, cmd);
                }
            }
            boolean alive = false;
            for (int i = 0; i < 40 && !alive; i++) {
                try { Thread.sleep(500L); } catch (InterruptedException ignored) {}
                alive = pingHelper(ctx);
            }
            // Ping proves the process; KEY 0 proves injection.
            // Buttons are only "back" when both pass.
            boolean keyOk = alive && helperKeyTest(ctx);
            lastSent = sent;
            lastAlive = alive;
            lastKeyOk = keyOk;
            if (sent && alive && !keyOk) {
                record(ctx, "bootstrap_ping_ok_key_failed");
            } else if (sent && alive
                    && !OwnerRouteGuard.mayCloseAdb(
                            AgentAccess.liveMaintenanceClient(ctx))) {
                // Guarda da rota de dono (31/12/2026): sem
                // credencial maintenance viva, fechar o ADB
                // repete o defeito -- projetor visivel, nada
                // executa. ADB fica aberto, persist zerado.
                record(ctx, OwnerRouteGuard.KEPT_OPEN_NO_OWNER_ROUTE);
            } else if (sent && alive && State.adbCloseKillsHelper(ctx)) {
                // Proven: closing ADB kills the helper on this
                // firmware. Never repeat that test; keep ADB open
                // (persist zeroed) and buttons alive.
                record(ctx,
                        "bootstrapped_adb_open_helper_dies_on_close");
            } else if (sent && alive) {
                // Close ADB again and prove the helper survives it.
                sh(ctx, "setprop persist.adb.tcp.port 0; "
                        + "setprop service.adb.listen_addrs \"\"; "
                        + "setprop service.adb.tcp.port 0; "
                        + "setprop ctl.restart adbd");
                boolean survived = false;
                for (int i = 0; i < 10 && !survived; i++) {
                    try { Thread.sleep(500L); }
                    catch (InterruptedException ignored) {}
                    survived = pingHelper(ctx);
                }
                if (survived) {
                    record(ctx, "bootstrapped_adb_closed");
                } else {
                    State.setAdbCloseKillsHelper(ctx, true);
                    // Firmware kills the helper with adbd: reopen ADB
                    // (persist zeroed) and restart the helper once,
                    // reporting the open state instead of a dead remote.
                    sh(ctx, "setprop persist.adb.tcp.port 0; "
                            + "setprop service.adb.listen_addrs \"\"; "
                            + "setprop service.adb.tcp.port 5555; "
                            + "setprop ctl.restart adbd");
                    boolean resent = false;
                    for (int i = 0; i < 30 && !resent; i++) {
                        try { Thread.sleep(500L); }
                        catch (InterruptedException ignored) {}
                        resent = adbShell(ctx, cmd);
                    }
                    boolean realive = false;
                    for (int i = 0; i < 40 && !realive; i++) {
                        try { Thread.sleep(500L); }
                        catch (InterruptedException ignored) {}
                        realive = pingHelper(ctx);
                    }
                    record(ctx, (resent && realive)
                            ? "bootstrapped_adb_open_helper_dies_on_close"
                            : "bootstrap_failed_after_close");
                }
            } else if (!"bootstrap_ping_ok_key_failed"
                    .equals(lastResult) || !sent || !alive) {
                record(ctx, "bootstrap_failed");
            }
        } catch (Exception e) {
            record(ctx, "bootstrap_error_"
                    + e.getClass().getSimpleName());
        } finally {
            if (staged != null) staged.delete();
            // Never leave the broken loopback pin behind; persist
            // stays zeroed so ADB never reopens on reboot by itself.
            sh(ctx, "setprop persist.adb.tcp.port 0; "
                    + "setprop service.adb.listen_addrs \"\"");
        }
    }

    // Minimal ADB client for loopback adbd, with RSA AUTH
    // (AdbAuth): once adb_keys exists adbd demands it, and the
    // unauthenticated client left buttons dead after reboot.
    private static final int A_AUTH = 0x48545541;
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;

    private static void writePacket(OutputStream out, int cmd, int arg0,
                                    int arg1, byte[] data) throws Exception {
        int crc = 0;
        if (data != null) for (byte b : data) crc += b & 0xff;
        byte[] header = new byte[24];
        put32(header, 0, cmd);
        put32(header, 4, arg0);
        put32(header, 8, arg1);
        put32(header, 12, data == null ? 0 : data.length);
        put32(header, 16, crc);
        put32(header, 20, cmd ^ 0xffffffff);
        out.write(header);
        if (data != null) out.write(data);
        out.flush();
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    private static int get32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static boolean readFully(InputStream in, byte[] buf)
            throws Exception {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) return false;
            got += n;
        }
        return true;
    }

    /** KEY 0 (UNKNOWN) through the helper: harmless on screen,
     *  proves InputManager injection, not just process life. */
    static boolean helperKeyTest(Context ctx) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(2000);
            byte[] b = (authPrefix(ctx) + "KEY 0")
                    .getBytes(StandardCharsets.UTF_8);
            sock.send(new DatagramPacket(b, b.length,
                    InetAddress.getByName("127.0.0.1"), 18769));
            byte[] buf = new byte[64];
            DatagramPacket reply = new DatagramPacket(buf, buf.length);
            sock.receive(reply);
            String r = new String(reply.getData(), 0,
                    reply.getLength(), StandardCharsets.UTF_8);
            return r.startsWith("OK");
        } catch (Exception e) {
            return false;
        } finally {
            if (sock != null) sock.close();
        }
    }

    /** Reserve route: if the helper is down but ADB is reachable
     *  on loopback, inject through the shell `input` command.
     *  Slow (seconds) but buttons never stay dead while the
     *  watchdog restarts the fast helper. A reserve failure kicks
     *  the bootstrap immediately instead of waiting out the gate. */
    static boolean adbReserve(Context ctx, String shellCmd) {
        boolean ok = adbShell(ctx, shellCmd);
        if (!ok) kick(ctx);
        return ok;
    }

    private static boolean adbShell(Context ctx, String shellCmd) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", 5555),
                    2000);
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            writePacket(out, A_CNXN, 0x01000000, 4096,
                    "host::\0".getBytes(StandardCharsets.UTF_8));
            byte[] header = new byte[24];
            int cmd = 0;
            boolean sentSignature = false;
            boolean sentPubkey = false;
            for (int step = 0; step < 6; step++) {
                if (!readFully(in, header)) return false;
                cmd = get32(header, 0);
                int arg0 = get32(header, 4);
                int len = get32(header, 12);
                byte[] payload = null;
                if (len > 0 && len < 65536) {
                    payload = new byte[len];
                    if (!readFully(in, payload)) return false;
                }
                if (cmd == A_CNXN) break;
                if (cmd != A_AUTH) return false;
                if (!sentSignature && payload != null) {
                    // AUTH TOKEN: sign it with our RSA key.
                    writePacket(out, A_AUTH, 2, 0,
                            AdbAuth.signToken(ctx, payload));
                    sentSignature = true;
                } else if (!sentPubkey) {
                    // Signature not authorized yet: offer the
                    // public key (seeded into adb_keys, or the
                    // system dialog if it ever appears).
                    writePacket(out, A_AUTH, 3, 0,
                            (AdbAuth.adbPublicKey(ctx) + "\0")
                                    .getBytes(StandardCharsets.UTF_8));
                    sentPubkey = true;
                } else {
                    return false;
                }
            }
            if (cmd != A_CNXN) return false;
            int localId = 1;
            writePacket(out, A_OPEN, localId, 0,
                    ("shell:" + shellCmd + "\0")
                            .getBytes(StandardCharsets.UTF_8));
            long deadline = System.currentTimeMillis() + 8000L;
            int remoteId = 0;
            while (System.currentTimeMillis() < deadline) {
                if (!readFully(in, header)) return remoteId != 0;
                cmd = get32(header, 0);
                int arg0 = get32(header, 4);
                int len = get32(header, 12);
                if (len > 0 && len < 65536) {
                    byte[] payload = new byte[len];
                    if (!readFully(in, payload)) return remoteId != 0;
                }
                if (cmd == A_OKAY) {
                    remoteId = arg0;
                } else if (cmd == A_WRTE) {
                    writePacket(out, A_OKAY, localId, arg0, null);
                } else if (cmd == A_CLSE) {
                    writePacket(out, A_CLSE, localId, arg0, null);
                    return true;
                }
            }
            return remoteId != 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }
}
