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
 * this APK through ADB bound to loopback only
 * (service.adb.listen_addrs=tcp:127.0.0.1:5555, tcp.port and the
 * persist prop zeroed), so port 5555 is never reachable from the
 * LAN. The helper channel itself requires the local secret from
 * State.helperSecret (shell-owned 0600 file), so another local app
 * cannot inject keys just by reaching loopback UDP.
 */
final class InputHelperBootstrap {
    private static volatile boolean watching;
    private static volatile long lastAttemptTs;
    private static volatile String lastResult = "not_checked";

    private InputHelperBootstrap() {}

    static String lastResult() { return lastResult; }

    static synchronized void ensureWatching(final Context ctx) {
        if (watching) return;
        watching = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        if (!pingHelper(ctx)) {
                            long now = System.currentTimeMillis();
                            if (now - lastAttemptTs > 45000L) {
                                lastAttemptTs = now;
                                bootstrap(ctx);
                            }
                        }
                    } catch (Exception ignored) {}
                    try { Thread.sleep(15000L); }
                    catch (InterruptedException e) { return; }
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
        InputStream in = ctx.getAssets().open("jarvis-input-helper.jar");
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
        try {
            File jar = extractJar(ctx);
            // Secret staged next to the jar; the shell command copies
            // it to a shell-owned 0600 file and deletes this copy.
            File staged = new File(jar.getParentFile(),
                    "jarvis-input-helper.secret");
            FileOutputStream sout = new FileOutputStream(staged);
            sout.write(State.helperSecret(ctx)
                    .getBytes(StandardCharsets.UTF_8));
            sout.close();
            // ADB loopback only: listen_addrs pins adbd to 127.0.0.1,
            // tcp.port/persist zeroed so no all-interfaces listener
            // exists now or after reboot. Restarting adbd kills any
            // old helper; the command below starts the new one.
            sh(ctx, "setprop persist.adb.tcp.port 0; "
                    + "setprop service.adb.tcp.port 0; "
                    + "setprop service.adb.listen_addrs "
                    + "tcp:127.0.0.1:5555; "
                    + "setprop ctl.restart adbd");
            String cmd = "cp " + jar.getAbsolutePath()
                    + " /data/local/tmp/jarvis-input-helper.jar; "
                    + "cp " + staged.getAbsolutePath()
                    + " /data/local/tmp/jarvis-input-helper.secret; "
                    + "chmod 600 "
                    + "/data/local/tmp/jarvis-input-helper.secret; "
                    + "rm -f " + staged.getAbsolutePath() + "; "
                    // Kill any previous helper (old unauthenticated
                    // build would hold UDP 18769), excluding self.
                    + "for d in /proc/[0-9]*; do pid=${d#/proc/}; "
                    + "if [ \"$pid\" != \"$$\" ] && grep -qa "
                    + "JarvisInputHelper $d/cmdline 2>/dev/null; "
                    + "then kill $pid 2>/dev/null; fi; done; sleep 1; "
                    + "setsid sh -c 'CLASSPATH=/data/local/tmp/"
                    + "jarvis-input-helper.jar exec app_process /system/bin "
                    + "JarvisInputHelper "
                    + "/data/local/tmp/jarvis-input-helper.secret "
                    + ">> /data/local/tmp/jarvis-input-helper.log 2>&1' "
                    + "</dev/null >/dev/null 2>&1 & echo started";
            boolean sent = false;
            for (int i = 0; i < 20 && !sent; i++) {
                try { Thread.sleep(700L); } catch (InterruptedException ignored) {}
                sent = adbShell(cmd);
            }
            boolean alive = false;
            for (int i = 0; i < 15 && !alive; i++) {
                try { Thread.sleep(500L); } catch (InterruptedException ignored) {}
                alive = pingHelper(ctx);
            }
            lastResult = (sent && alive)
                    ? "bootstrapped_loopback_auth" : "bootstrap_failed";
            State.log(ctx, "input_helper " + lastResult);
        } catch (Exception e) {
            lastResult = "bootstrap_error_" + e.getClass().getSimpleName();
            State.log(ctx, "input_helper " + lastResult);
        } finally {
            // Keep adbd pinned to loopback (watchdog re-bootstrap
            // needs it; restarting adbd would kill the helper).
            // LAN cannot reach 5555; persist stays zeroed.
            sh(ctx, "setprop persist.adb.tcp.port 0; "
                    + "setprop service.adb.tcp.port 0; "
                    + "setprop service.adb.listen_addrs "
                    + "tcp:127.0.0.1:5555");
        }
    }

    // Minimal ADB client for unauthenticated loopback adbd.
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

    private static boolean adbShell(String shellCmd) {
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
            if (!readFully(in, header)) return false;
            int cmd = get32(header, 0);
            int len = get32(header, 12);
            if (len > 0 && len < 65536) {
                byte[] payload = new byte[len];
                if (!readFully(in, payload)) return false;
            }
            if (cmd != A_CNXN) return false; // AUTH or other: give up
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
                len = get32(header, 12);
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
