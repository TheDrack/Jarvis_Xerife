package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * v5.4 voice-output routing (pure JVM): the HY320 has no TTS, the
 * phone does, so the Remote synthesizes pt-BR speech to WAV and
 * speaks on ONE device at a time -- never both. Phone priority
 * when it is available to speak (screen open, Remote in the
 * foreground); otherwise the projector is the only output.
 * (Comandante, 26/12/2026, correcting the first version: "Não em
 * ambos ao mesmo tempo, no que tiver disponível".)
 *
 * Shared protocol with the projector half (do not deviate):
 *   POST /voice/audio   binary WAV PCM16 mono, headers
 *     X-Jarvis-Utterance-Id, X-Jarvis-Play-Delay-Ms (0-3000,
 *     always 0 here: exclusive routing needs no alignment),
 *     X-Jarvis-Route (phone|projector); LAN auth as usual. Audio
 *     is only ever sent on the projector route.
 *   POST /voice/presence {screen_on, foreground, tts_ready,
 *     remote_version} every ~20s while the voice service lives.
 *   GET  /voice/queue   -> {utterance_id, text, route_hint,
 *     stop_seq} or 204 (stop_seq in the X-Jarvis-Stop-Seq
 *     header) when nothing is pending.
 *   POST /voice/done    {utterance_id, route, ok, error?}
 *     route is the route that actually spoke: phone|projector.
 *
 * voice_stop on the projector increments stop_seq; the Remote
 * observes it in queue/presence/done/status replies (see
 * StopSeqTracker) and stops the phone-side speech at once --
 * that is the only way a stop reaches the phone route, since
 * the audio never left the phone.
 *
 * This class owns every decision that can be tested without
 * Android: route by screen/foreground/hint, the single
 * utterance queue with dedup, the 500-char cap, the rate limit,
 * and the honest outcome when the chosen side fails (never a
 * silent switch to the other device). VoiceService only wires
 * it to TTS, MediaPlayer and HTTP.
 */
final class VoiceSpeech {
    private VoiceSpeech() {}

    static final int MAX_CHARS = 500;
    static final int MAX_PLAY_DELAY_MS = 3000;
    static final long PRESENCE_INTERVAL_MS = 20000L;
    static final long PRESENCE_FRESH_MS = 45000L;
    /** Minimum gap between utterance starts (rate limit). */
    static final long MIN_START_GAP_MS = 700L;
    static final int MAX_PENDING = 8;
    static final int MAX_REMEMBERED_IDS = 128;
    /** Queue poll cadence while an utterance is active: short so
     *  a projector voice_stop (stop_seq increment) silences the
     *  phone route fast instead of at the next idle poll. */
    static final long SPEAKING_POLL_MS = 400L;
    /** How long an increment may still be the echo of a
     *  voice_stop this Remote sent itself (see StopSeqTracker). */
    static final long SELF_STOP_ABSORB_MS = 15000L;

    enum Route {
        PHONE("phone", "s\u00f3 celular"),
        PROJECTOR("projector", "projetor");

        final String wire;
        final String label;

        Route(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        static Route fromWire(String wire) {
            if (wire == null) return null;
            String w = wire.trim().toLowerCase(java.util.Locale.ROOT);
            for (Route r : values()) {
                if (r.wire.equals(w)) return r;
            }
            return null;
        }
    }

    /**
     * Exclusive route decision, taken at speech time. The phone
     * speaks only when it is available to speak: screen open AND
     * Remote in the foreground. Screen closed, or Remote in the
     * background, and the projector is the only output. The
     * projector's route_hint is advisory (based on the last
     * presence, up to ~20s old); the live screen/foreground state
     * wins, so a stale hint can neither silence an available
     * phone nor make a closed/background phone speak. There is
     * no mid-utterance switch: if the screen opens while the
     * projector route is failing, the next utterance re-decides.
     */
    static Route decideRoute(boolean screenOn, boolean foreground,
                             String routeHint) {
        return screenOn && foreground
                ? Route.PHONE : Route.PROJECTOR;
    }

    /** Queue poll cadence: fast while the user is looking at the
     *  Remote, slow with the screen closed (battery), in between
     *  when the screen is on but another app is foreground. */
    static long pollIntervalMs(boolean screenOn, boolean foreground) {
        return pollIntervalMs(screenOn, foreground, false);
    }

    /**
     * While an utterance is active the queue poll is also the
     * stop channel: on the phone route it is the only way a
     * projector voice_stop reaches the speaking phone, so it
     * runs at SPEAKING_POLL_MS regardless of screen/foreground.
     * (On the projector route the same cadence drops locally
     * queued utterances before the next one starts.)
     */
    static long pollIntervalMs(boolean screenOn, boolean foreground,
                               boolean speaking) {
        if (speaking) return SPEAKING_POLL_MS;
        if (foreground) return 2000L;
        if (!screenOn) return 10000L;
        return 5000L;
    }

    static boolean presenceFresh(long lastPresenceMs, long nowMs) {
        return lastPresenceMs > 0
                && nowMs - lastPresenceMs <= PRESENCE_FRESH_MS;
    }

    // -------------------------------------------------- payloads

    static String presencePayload(boolean screenOn,
                                  boolean foreground,
                                  boolean ttsReady,
                                  String remoteVersion) {
        return "{\"screen_on\":" + screenOn
                + ",\"foreground\":" + foreground
                + ",\"tts_ready\":" + ttsReady
                + ",\"remote_version\":"
                + VoiceActions.jsonString(remoteVersion == null
                        ? "" : remoteVersion)
                + "}";
    }

    static String donePayload(String utteranceId, Route route,
                              boolean ok, String error) {
        StringBuilder sb = new StringBuilder(
                "{\"utterance_id\":");
        sb.append(VoiceActions.jsonString(
                utteranceId == null ? "" : utteranceId));
        sb.append(",\"route\":").append(VoiceActions.jsonString(
                route == null ? Route.PROJECTOR.wire : route.wire));
        sb.append(",\"ok\":").append(ok);
        if (error != null && !error.trim().isEmpty()) {
            sb.append(",\"error\":")
                    .append(VoiceActions.jsonString(error.trim()));
        }
        return sb.append('}').toString();
    }

    static final class QueuedUtterance {
        final String utteranceId;
        final String text;
        final String routeHint;

        QueuedUtterance(String utteranceId, String text,
                        String routeHint) {
            this.utteranceId = utteranceId;
            this.text = text;
            this.routeHint = routeHint;
        }
    }

    /** Parse a GET /voice/queue body; null when unusable. */
    static QueuedUtterance parseQueue(String body) {
        if (body == null || body.trim().isEmpty()) return null;
        String id = VoiceActions.stringField(body, "utterance_id");
        String text = VoiceActions.stringField(body, "text");
        String hint = VoiceActions.stringField(body, "route_hint");
        if (id.trim().isEmpty() || text.trim().isEmpty()) {
            return null;
        }
        return new QueuedUtterance(id.trim(), text, hint.trim());
    }

    // -------------------------------------------- text cap/limit

    /** "" when speakable, else the honest error code. The cap is
     *  enforced, never silently truncated, for queued utterances:
     *  the projector must shorten its text instead of the user
     *  hearing half a sentence. */
    static String validateText(String text) {
        if (text == null || text.trim().isEmpty()) return "empty_text";
        if (text.trim().length() > MAX_CHARS) return "text_too_long";
        return "";
    }

    /** Cap locally generated replies (ours, may embed a long
     *  transcript) at a word boundary so they stay speakable. */
    static String capLocalText(String text) {
        if (text == null) return "";
        String t = text.trim();
        if (t.length() <= MAX_CHARS) return t;
        String cut = t.substring(0, MAX_CHARS);
        int space = cut.lastIndexOf(' ');
        if (space >= MAX_CHARS * 3 / 4) cut = cut.substring(0, space);
        return cut.trim();
    }

    // --------------------------------------------------- outcome

    static final class Outcome {
        final Route route;
        final boolean ok;
        final String error;

        Outcome(Route route, boolean ok, String error) {
            this.route = route;
            this.ok = ok;
            this.error = error == null ? "" : error;
        }
    }

    /**
     * Honest finish, exclusive: the chosen device either spoke
     * or the utterance failed. A projector-route failure is
     * reported as-is -- never faked by speaking on a closed or
     * background phone, and a phone-route failure never leaks
     * audio to the projector.
     */
    static Outcome outcome(Route planned, boolean phoneOk,
                           boolean projectorOk, String phoneError,
                           String projectorError) {
        if (planned == Route.PROJECTOR) {
            return projectorOk
                    ? new Outcome(Route.PROJECTOR, true, "")
                    : new Outcome(Route.PROJECTOR, false,
                            firstNonEmpty(projectorError,
                                    "projector_unreachable"));
        }
        return phoneOk
                ? new Outcome(Route.PHONE, true, "")
                : new Outcome(Route.PHONE, false,
                        firstNonEmpty(phoneError,
                                "local_playback_failed"));
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    // --------------------------------------------- stop_seq watch

    /**
     * stop_seq from a JSON reply body (queue 200, presence,
     * done, voice_status), or null when absent/unusable. The
     * scan consumes whole JSON strings, so a spoken text that
     * merely contains the characters "stop_seq":99 inside its
     * string value can never pose as the field. A nested copy
     * (voice.stop_seq next to the top-level one) carries the
     * same value; the first real field wins.
     */
    static Long parseStopSeq(String body) {
        if (body == null) return null;
        int n = body.length();
        int i = 0;
        while (i < n) {
            char c = body.charAt(i);
            if (c != '"') { i++; continue; }
            StringBuilder token = new StringBuilder();
            int j = i + 1;
            boolean closed = false;
            while (j < n) {
                char t = body.charAt(j);
                if (t == '\\' && j + 1 < n) {
                    token.append(body.charAt(j + 1));
                    j += 2;
                } else if (t == '"') {
                    closed = true;
                    break;
                } else {
                    token.append(t);
                    j++;
                }
            }
            if (!closed) return null;
            i = j + 1;
            if (!"stop_seq".equals(token.toString())) continue;
            int k = i;
            while (k < n && Character.isWhitespace(body.charAt(k))) {
                k++;
            }
            if (k >= n || body.charAt(k) != ':') continue;
            k++;
            while (k < n && Character.isWhitespace(body.charAt(k))) {
                k++;
            }
            int start = k;
            if (k < n && body.charAt(k) == '-') k++;
            int digits = k;
            while (k < n && Character.isDigit(body.charAt(k))) k++;
            if (k == digits) return null;
            // Integer only: 1.5 / 1e3 is not a sequence number.
            if (k < n && (body.charAt(k) == '.'
                    || body.charAt(k) == 'e'
                    || body.charAt(k) == 'E')) {
                return null;
            }
            try {
                return Long.valueOf(body.substring(start, k));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** stop_seq from the 204 X-Jarvis-Stop-Seq header value. */
    static Long parseStopSeqHeader(String headerValue) {
        if (headerValue == null) return null;
        String v = headerValue.trim();
        if (v.isEmpty()) return null;
        try {
            return Long.valueOf(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    enum StopObservation {
        /** First reading ever: baseline only, never a stop, so
         *  speech already legitimately in progress (started
         *  before the first poll) is not silenced by stops
         *  that happened before this service lived. */
        BASELINE,
        /** Same value as last time: nothing happened. */
        UNCHANGED,
        /** Incremented: voice_stop on the projector. Stop the
         *  local speech and drop queued projector utterances. */
        STOP,
        /** Went backwards: the Launcher restarted and its
         *  counter reset. Re-baseline without stopping -- a
         *  restart is not a stop, and the next real stop
         *  increments from the new baseline and is caught. */
        RESET,
        /** Increment fully explained by voice_stop(s) this
         *  Remote sent itself (it already stopped locally);
         *  absorbing it keeps speech started after our own
         *  stop from being killed by its echo. */
        SELF_STOP
    }

    /**
     * Last stop_seq seen from the Launcher plus the decision
     * for each new reading. The counter is a Java long on the
     * projector, incremented per voice_stop/interrupt and
     * reset to 0 when the Launcher process restarts. Delta
     * arithmetic in long overflow terms makes the wrap
     * (MAX_VALUE -> MIN_VALUE) read as +1, i.e. a stop, while
     * any genuine backwards jump reads as a reset.
     *
     * Self-stops: noteSelfStop() before sending our own
     * voice_stop; the resulting increment is absorbed instead
     * of re-stopping. If more increments arrive than we sent,
     * an external stop is among them and STOP wins. Absorb
     * credit expires after SELF_STOP_ABSORB_MS so a stop
     * command that never landed cannot swallow a later real
     * stop. All methods synchronized (poll/presence/done and
     * the stop sender observe from different threads).
     */
    static final class StopSeqTracker {
        private boolean hasBaseline;
        private long lastSeq;
        private int pendingSelfStops;
        private long selfStopExpiresMs;

        synchronized void noteSelfStop(long nowMs) {
            pendingSelfStops++;
            selfStopExpiresMs = nowMs + SELF_STOP_ABSORB_MS;
        }

        /** Our voice_stop definitively never reached the
         *  projector: give the absorb credit back. */
        synchronized void cancelSelfStop() {
            if (pendingSelfStops > 0) pendingSelfStops--;
        }

        synchronized StopObservation observe(long seq, long nowMs) {
            if (!hasBaseline) {
                hasBaseline = true;
                lastSeq = seq;
                pendingSelfStops = 0;
                return StopObservation.BASELINE;
            }
            long delta = seq - lastSeq;
            lastSeq = seq;
            if (delta == 0L) return StopObservation.UNCHANGED;
            if (delta < 0L) {
                // New Launcher incarnation: self-stop credit
                // belonged to the old one.
                pendingSelfStops = 0;
                return StopObservation.RESET;
            }
            if (nowMs > selfStopExpiresMs) pendingSelfStops = 0;
            if (pendingSelfStops >= delta) {
                pendingSelfStops -= (int) delta;
                return StopObservation.SELF_STOP;
            }
            pendingSelfStops = 0;
            return StopObservation.STOP;
        }

        synchronized boolean hasBaseline() { return hasBaseline; }

        synchronized long lastSeq() { return lastSeq; }

        synchronized int pendingSelfStops() {
            return pendingSelfStops;
        }
    }

    /**
     * True when a failed voice_stop request provably never
     * reached the projector (connect/DNS failure), so its
     * absorb credit can be cancelled. A read timeout or an
     * HTTP error is ambiguous -- the stop may have landed --
     * and keeps the credit until it expires.
     */
    static boolean selfStopDefinitivelyFailed(String error) {
        if (error == null) return false;
        return error.contains("ConnectException")
                || error.contains("UnknownHostException")
                || error.contains("NoRouteToHostException");
    }

    // ------------------------------------------------------ gate

    enum Admission {
        ACCEPTED,
        /** Same utteranceId already queued/active/finished. */
        DUPLICATE,
        /** Single queue is full. */
        QUEUE_FULL
    }

    /**
     * Single utterance queue: one active utterance at a time,
     * FIFO pending, dedup by utteranceId across pending, active
     * and recently finished (so a re-polled queue item is acked
     * from memory instead of spoken twice), plus the start rate
     * limit. All methods synchronized; the service drives it
     * from its worker thread and the UI thread.
     */
    static final class Gate {
        private final Deque<String> pending = new ArrayDeque<>();
        private final Set<String> known = new HashSet<>();
        private final Deque<String> finishedOrder = new ArrayDeque<>();
        private final Map<String, Outcome> finished =
                new HashMap<>();
        private String activeId;
        private long lastStartMs;

        synchronized Admission offer(String utteranceId) {
            if (utteranceId == null || utteranceId.trim().isEmpty()) {
                return Admission.QUEUE_FULL;
            }
            String id = utteranceId.trim();
            if (known.contains(id) || finished.containsKey(id)) {
                return Admission.DUPLICATE;
            }
            if (pending.size() >= MAX_PENDING) {
                return Admission.QUEUE_FULL;
            }
            known.add(id);
            pending.addLast(id);
            return Admission.ACCEPTED;
        }

        /** Next id to speak, or null when busy/empty/rate-held.
         *  retryAfterMs() says how long a rate hold lasts. */
        synchronized String pollNext(long nowMs) {
            if (activeId != null || pending.isEmpty()) return null;
            if (retryAfterMs(nowMs) > 0L) return null;
            activeId = pending.pollFirst();
            lastStartMs = nowMs;
            return activeId;
        }

        synchronized long retryAfterMs(long nowMs) {
            if (lastStartMs <= 0L) return 0L;
            long wait = lastStartMs + MIN_START_GAP_MS - nowMs;
            return Math.max(0L, wait);
        }

        synchronized boolean isActive(String utteranceId) {
            return utteranceId != null
                    && utteranceId.trim().equals(activeId);
        }

        synchronized boolean isBusy() {
            return activeId != null || !pending.isEmpty();
        }

        synchronized int pendingCount() { return pending.size(); }

        /** Finish the active (or a pending) utterance and remember
         *  its outcome for dedup acks. */
        synchronized void finish(String utteranceId, Outcome outcome) {
            if (utteranceId == null) return;
            String id = utteranceId.trim();
            pending.remove(id);
            if (id.equals(activeId)) activeId = null;
            if (outcome != null && !finished.containsKey(id)) {
                finished.put(id, outcome);
                finishedOrder.addLast(id);
                while (finishedOrder.size() > MAX_REMEMBERED_IDS) {
                    String old = finishedOrder.pollFirst();
                    finished.remove(old);
                    known.remove(old);
                }
            }
        }

        /** Drop a pending utterance without speaking it (stop).
         *  Returns true when it was pending. The id stays known
         *  only when an outcome is recorded via finish(). */
        synchronized boolean cancelPending(String utteranceId) {
            if (utteranceId == null) return false;
            String id = utteranceId.trim();
            if (pending.remove(id)) {
                known.remove(id);
                return true;
            }
            return false;
        }

        synchronized Outcome finishedOutcome(String utteranceId) {
            if (utteranceId == null) return null;
            return finished.get(utteranceId.trim());
        }
    }
}
