package com.thedrackjesus.jarvislauncher;

/**
 * Pending phone pairing created by the single QR scan (v4.70).
 * The QR itself is dynamic (current IP + current permanent token,
 * owner decision 22/12/2026) and only shown on demand. When the
 * phone browser opens the setup page, this session remembers
 * which LAN address scanned it for ~10 minutes, so after the
 * user installs and first opens the Remote, the app can claim
 * the current credential automatically from that same address:
 * one scan total, no second QR read in the normal path.
 * Pure logic, in memory on purpose (restart = scan again, the
 * safe direction). No token is stored here.
 */
final class PendingPairSession {
    static final long TTL_MS = 10L * 60L * 1000L;

    private String phoneIp;
    private long expiresAtMs;
    private boolean consumed;
    private boolean scopedOnly;
    private long lastClaimAtMs;

    /** A fresh scan replaces any previous pending session. */
    synchronized void begin(String ip, long nowMs) {
        begin(ip, nowMs, false);
    }

    /**
     * scopedOnly: sessao armada por QR de codigo (primeiro uso
     * automatico/recuperacao/modo cliente) so entrega cliente
     * escopado no claim, mesmo em modo dono.
     */
    synchronized void begin(String ip, long nowMs, boolean scoped) {
        phoneIp = ip == null ? null : ip.trim();
        expiresAtMs = nowMs + TTL_MS;
        consumed = false;
        scopedOnly = scoped;
    }

    synchronized boolean scopedOnly() {
        return scopedOnly;
    }

    synchronized void clear() {
        phoneIp = null;
        expiresAtMs = 0L;
        consumed = false;
        scopedOnly = false;
    }

    /** Clears only if the pending session belongs to this address. */
    synchronized void clearIf(String ip) {
        if (ip != null && ip.trim().equals(phoneIp)) clear();
    }

    synchronized boolean active(long nowMs) {
        return phoneIp != null && !phoneIp.isEmpty() && !consumed
                && nowMs <= expiresAtMs;
    }

    synchronized boolean validFor(String ip, long nowMs) {
        return active(nowMs) && ip != null
                && ip.trim().equals(phoneIp);
    }

    synchronized long expiresAtMs() { return expiresAtMs; }
    synchronized long lastClaimAtMs() { return lastClaimAtMs; }

    /**
     * Single-use claim from the exact address that scanned.
     * Wrong address, expiry and reuse are all denied; a wrong
     * address does not consume the legitimate session.
     */
    synchronized boolean claim(String ip, long nowMs) {
        if (!validFor(ip, nowMs)) return false;
        consumed = true;
        lastClaimAtMs = nowMs;
        return true;
    }
}
