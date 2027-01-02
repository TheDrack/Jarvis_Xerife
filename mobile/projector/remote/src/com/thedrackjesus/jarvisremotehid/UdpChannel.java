package com.thedrackjesus.jarvisremotehid;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v3.7 connectionless remote channel: every command is one UDP
 * datagram straight to the projector (port 18766), fire-and-forget.
 * No Bluetooth connection to wait for, no TCP handshake per button.
 * Discrete commands are sent twice with the same seq (launcher
 * dedupes sid+seq, so execution is exactly-once even if both land);
 * continuous moves are latest-wins paced by the caller and sent once
 * (a lost move is replaced by the next one ~16 ms later).
 * Acks ("OK <seq>") only feed the status line; nothing blocks on them.
 */
final class UdpChannel {
    static final int PORT = 18766;
    private static final String SID =
            Long.toHexString(System.nanoTime() & 0xffffffffL);
    private static final AtomicLong SEQ = new AtomicLong();
    private static DatagramSocket socket;
    // v3.9: one serial sender. A fresh thread per command let a move
    // overtake the click that followed it (or land after it), so the
    // pointer moved instead of / after clicking. Queue order = seq
    // order = wire order.
    // v4.2 latency: discrete buttons and continuous moves have
    // separate sender lanes, so a move flood (or the duplicate of a
    // button) can never delay the next command. Ordering click-after-
    // move is preserved host-side (stale-seq drop + pending-move drain
    // before buttons in the launcher).
    private static final java.util.concurrent.ExecutorService TX_BUTTON =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.ExecutorService TX_MOVE =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static volatile long lastAckMs;
    private static volatile long lastAckSeq = -1;
    private static volatile long sent;
    // Resultado real da execucao no projetor (ACK pos-execucao):
    // OK <seq> ou ERR <seq> <erro>. Antes qualquer ACK era lido
    // como sucesso e botao morto nao deixava rastro.
    interface ResultListener {
        void onResult(long seq, boolean ok, String error, long ms);
    }
    private static volatile ResultListener resultListener;
    private static final java.util.concurrent.ConcurrentHashMap<Long, Long>
            PENDING = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService
            TIMEOUTS = java.util.concurrent.Executors
                    .newSingleThreadScheduledExecutor();

    static void setResultListener(ResultListener l) {
        resultListener = l;
    }

    private UdpChannel() {}

    static long lastAckMs() { return lastAckMs; }
    static long sent() { return sent; }

    private static synchronized DatagramSocket socket() throws Exception {
        if (socket == null || socket.isClosed()) {
            socket = new DatagramSocket();
            socket.setSoTimeout(0);
            final DatagramSocket s = socket;
            Thread rx = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[128];
                    while (!s.isClosed()) {
                        try {
                            DatagramPacket p =
                                    new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            String m = new String(p.getData(), 0,
                                    p.getLength(), StandardCharsets.UTF_8);
                            boolean okAck = m.startsWith("OK ");
                            boolean errAck = m.startsWith("ERR ");
                            if (okAck || errAck) {
                                lastAckMs = System.currentTimeMillis();
                                String rest = m.substring(
                                        okAck ? 3 : 4).trim();
                                String[] parts = rest.split(" ", 2);
                                try {
                                    long ackSeq = Long.parseLong(parts[0]);
                                    lastAckSeq = ackSeq;
                                    Long t0 = PENDING.remove(ackSeq);
                                    ResultListener l = resultListener;
                                    if (l != null && t0 != null) {
                                        l.onResult(ackSeq, okAck,
                                                errAck && parts.length > 1
                                                        ? parts[1] : "",
                                                lastAckMs - t0);
                                    }
                                } catch (Exception ignored) {}
                            }
                        } catch (Exception e) {
                            if (s.isClosed()) return;
                        }
                    }
                }
            }, "jarvis-udp-rx");
            rx.setDaemon(true);
            rx.start();
        }
        return socket;
    }

    /** Non-blocking for the UI: hands off to a short sender thread. */
    static void send(final String ip, final String token,
                     final JSONObject payload, final boolean duplicate) {
        final long seq = SEQ.incrementAndGet();
        String act = payload.optString("action", "");
        boolean move = act.endsWith("_move");
        if (!move) {
            PENDING.put(seq, System.currentTimeMillis());
            TIMEOUTS.schedule(new Runnable() {
                @Override public void run() {
                    Long t0 = PENDING.remove(seq);
                    ResultListener l = resultListener;
                    if (t0 != null && l != null) {
                        l.onResult(seq, false, "no_ack_timeout",
                                System.currentTimeMillis() - t0);
                    }
                }
            }, 1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        (move ? TX_MOVE : TX_BUTTON).execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject o = new JSONObject(payload.toString());
                    o.put("token", token == null ? "" : token.trim());
                    o.put("sid", SID);
                    o.put("seq", seq);
                    byte[] bytes = o.toString()
                            .getBytes(StandardCharsets.UTF_8);
                    String host = ip == null || ip.trim().isEmpty()
                            ? "192.168.0.6" : ip.trim();
                    InetAddress addr = InetAddress.getByName(host);
                    DatagramPacket pkt = new DatagramPacket(
                            bytes, bytes.length, addr, PORT);
                    socket().send(pkt);
                    sent++;
                    if (duplicate) {
                        // Back-to-back, no sleep: the duplicate only
                        // guards against a lost datagram, and sleeping
                        // here delayed every following command.
                        socket().send(pkt); // same seq: deduped host-side
                        sent++;
                    }
                } catch (Throwable ignored) {}
            }
        });
    }
}
