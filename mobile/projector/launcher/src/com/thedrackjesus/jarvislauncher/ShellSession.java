package com.thedrackjesus.jarvislauncher;

import android.content.Context;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Full interactive shell in the Jarvis app uid, replacing the need to open
 * SimpleSSHD/Termux for remote work. This is the same privilege level the
 * SSH shell had: no root, no accessibility, Android still confirms
 * install/uninstall/overlay/capture on screen. Sessions are authenticated
 * by the LAN token in LanServer before reaching here; command content is
 * never written to the audit log (only session open/close events).
 */
final class ShellSession {
    private static final int MAX_OUTPUT = 512 * 1024;
    private static final int MAX_SESSIONS = 4;
    private static final Map<String, ShellSession> SESSIONS = new HashMap<>();

    final String id;
    private final Process process;
    private final OutputStream stdin;
    private final StringBuilder output = new StringBuilder();
    private long totalWritten = 0;
    private volatile boolean alive = true;
    final long createdTs = System.currentTimeMillis();

    private ShellSession(Context ctx) throws Exception {
        this.id = UUID.randomUUID().toString().substring(0, 8);
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-i");
        pb.redirectErrorStream(true);
        File home = ctx.getFilesDir();
        if (home != null) {
            pb.directory(home);
            pb.environment().put("HOME", home.getAbsolutePath());
        }
        pb.environment().put("TERM", "xterm-256color");
        pb.environment().put("PS1", "jarvis-projetor:$PWD $ ");
        this.process = pb.start();
        this.stdin = process.getOutputStream();
        final InputStream stdout = process.getInputStream();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = stdout.read(buf)) > 0) {
                        append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                } catch (Exception ignored) {
                }
                alive = false;
            }
        }, "jarvis-shell-" + id);
        reader.setDaemon(true);
        reader.start();
    }

    static synchronized ShellSession open(Context ctx) throws Exception {
        // Reap dead sessions; cap concurrency for the 1.9GB projector.
        java.util.Iterator<Map.Entry<String, ShellSession>> it =
                SESSIONS.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().alive) it.remove();
        }
        if (SESSIONS.size() >= MAX_SESSIONS) {
            throw new IllegalStateException("too_many_sessions");
        }
        ShellSession s = new ShellSession(ctx);
        SESSIONS.put(s.id, s);
        State.log(ctx, "shell_open " + s.id);
        return s;
    }

    static synchronized ShellSession get(String id) {
        return id == null ? null : SESSIONS.get(id);
    }

    static synchronized int count() {
        return SESSIONS.size();
    }

    synchronized void write(String text) throws Exception {
        stdin.write(text.getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    private synchronized void append(String text) {
        output.append(text);
        totalWritten += text.length();
        if (output.length() > MAX_OUTPUT) {
            output.delete(0, output.length() - MAX_OUTPUT);
        }
    }

    /** Output since absolute offset; returns {text, nextOffset}. */
    synchronized Object[] readSince(long offset) {
        long base = totalWritten - output.length();
        int from = (int) Math.max(0, Math.min(output.length(), offset - base));
        return new Object[]{output.substring(from), totalWritten};
    }

    boolean alive() {
        return alive;
    }

    synchronized void close(Context ctx) {
        alive = false;
        try {
            stdin.write("exit\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (Exception ignored) {
        }
        try {
            process.destroy();
        } catch (Exception ignored) {
        }
        synchronized (ShellSession.class) {
            SESSIONS.remove(id);
        }
        State.log(ctx, "shell_close " + id);
    }

    /** One-shot command with timeout, same uid. Output capped. */
    static JSONObjectExec exec(Context ctx, String command, int timeoutSec)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", command);
        pb.redirectErrorStream(true);
        File home = ctx.getFilesDir();
        if (home != null) {
            pb.directory(home);
            pb.environment().put("HOME", home.getAbsolutePath());
        }
        final Process p = pb.start();
        final StringBuilder sb = new StringBuilder();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                try {
                    InputStream in = p.getInputStream();
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        synchronized (sb) {
                            if (sb.length() < MAX_OUTPUT) {
                                sb.append(new String(buf, 0, n,
                                        StandardCharsets.UTF_8));
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        int timeout = Math.max(1, Math.min(timeoutSec, 120));
        boolean done = p.waitFor(timeout, java.util.concurrent.TimeUnit.SECONDS);
        int exit = -1;
        if (done) {
            exit = p.exitValue();
        } else {
            p.destroyForcibly();
        }
        reader.join(1000L);
        JSONObjectExec r = new JSONObjectExec();
        synchronized (sb) {
            r.output = sb.toString();
        }
        r.exitCode = exit;
        r.timedOut = !done;
        return r;
    }

    static final class JSONObjectExec {
        String output = "";
        int exitCode = -1;
        boolean timedOut;
    }
}
