package com.thedrackjesus.jarvisremotehid;

import java.util.LinkedHashMap;
import java.util.Map;

/** Pure-JVM usage/failure counters for HID disconnect diagnosis. */
final class UsageLog {
    private final Map<String, Long> counts = new LinkedHashMap<>();
    private String lastSource = "none";
    private long lastSourceMs;
    private long connectedSinceMs;
    private long disconnects;
    private long appStatusChanges;
    private long sendFalse;
    private long fallbackOk;
    private long fallbackFail;

    synchronized void note(String source, long nowMs) {
        if (source == null || source.length() == 0) source = "unknown";
        Long v = counts.get(source);
        counts.put(source, v == null ? 1L : v + 1L);
        lastSource = source;
        lastSourceMs = nowMs;
    }

    synchronized void connected(long nowMs) { connectedSinceMs = nowMs; }
    synchronized long disconnected(long nowMs) {
        disconnects++;
        long duration = connectedSinceMs == 0 ? -1 : nowMs - connectedSinceMs;
        connectedSinceMs = 0;
        return duration;
    }
    synchronized void appStatus() { appStatusChanges++; }
    synchronized void sendFalse() { sendFalse++; }
    synchronized void fallback(boolean ok) {
        if (ok) fallbackOk++; else fallbackFail++;
    }
    synchronized String lastSource() { return lastSource; }

    synchronized String snapshot(long nowMs, long sent, long failed,
                                 boolean registered, boolean connected) {
        StringBuilder sb = new StringBuilder();
        sb.append("usage last=").append(lastSource)
          .append(" last_age_ms=").append(lastSourceMs == 0 ? -1 : nowMs - lastSourceMs)
          .append(" connected=").append(connected)
          .append(" registered=").append(registered)
          .append(" conn_ms=").append(connectedSinceMs == 0 ? -1 : nowMs - connectedSinceMs)
          .append(" disconnects=").append(disconnects)
          .append(" app_status_changes=").append(appStatusChanges)
          .append(" reports_sent=").append(sent)
          .append(" reports_failed=").append(failed)
          .append(" send_report_false=").append(sendFalse)
          .append(" fallback_ok=").append(fallbackOk)
          .append(" fallback_fail=").append(fallbackFail)
          .append(" counts=");
        boolean first = true;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }
}
