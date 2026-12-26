package com.thedrackjesus.jarvisremotehid;

public final class VoiceSpeechTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceSpeech.Route route(boolean screenOn,
                                           boolean foreground,
                                           String hint) {
        return VoiceSpeech.decideRoute(screenOn, foreground, hint);
    }

    public static void main(String[] args) {
        // Exclusive routing: one device at a time, never both.
        check(VoiceSpeech.Route.values().length == 2,
                "exactly two routes (phone|projector)");
        check(VoiceSpeech.Route.PHONE.wire.equals("phone"),
                "wire phone");
        check(VoiceSpeech.Route.PROJECTOR.wire.equals("projector"),
                "wire projector");
        check(VoiceSpeech.Route.fromWire("phone")
                == VoiceSpeech.Route.PHONE, "fromWire phone");
        check(VoiceSpeech.Route.fromWire("both") == null,
                "both is not a route anymore");

        // Phone available = screen open AND Remote foreground.
        check(route(true, true, "")
                == VoiceSpeech.Route.PHONE,
                "screen open + foreground speaks only on phone");
        check(route(true, true, "projector")
                == VoiceSpeech.Route.PHONE,
                "stale projector hint does not silence phone");
        check(route(false, true, "")
                == VoiceSpeech.Route.PROJECTOR,
                "screen closed speaks only on projector");
        check(route(false, false, "phone")
                == VoiceSpeech.Route.PROJECTOR,
                "stale phone hint does not wake closed phone");
        check(route(true, false, "")
                == VoiceSpeech.Route.PROJECTOR,
                "Remote background speaks only on projector");
        check(route(false, false, null)
                == VoiceSpeech.Route.PROJECTOR,
                "screen closed + background is projector");

        // Poll cadence + presence freshness.
        check(VoiceSpeech.pollIntervalMs(true, true) == 2000L,
                "poll 2s foreground");
        check(VoiceSpeech.pollIntervalMs(false, false) == 10000L,
                "poll 10s screen closed");
        check(VoiceSpeech.pollIntervalMs(true, false) == 5000L,
                "poll 5s screen open background");
        // While speaking the poll is the stop channel: short
        // cadence whatever the screen/foreground state.
        check(VoiceSpeech.pollIntervalMs(true, true, true)
                == VoiceSpeech.SPEAKING_POLL_MS
                && VoiceSpeech.SPEAKING_POLL_MS <= 500L,
                "poll short while speaking phone route");
        check(VoiceSpeech.pollIntervalMs(false, false, true)
                == VoiceSpeech.SPEAKING_POLL_MS,
                "poll short while speaking, screen closed");
        check(VoiceSpeech.pollIntervalMs(false, false, false)
                == 10000L,
                "idle cadence unchanged when not speaking");
        check(VoiceSpeech.presenceFresh(1000L, 1000L + 20000L),
                "presence fresh inside interval");
        check(!VoiceSpeech.presenceFresh(1000L, 1000L + 60000L),
                "presence stale after a minute");
        check(!VoiceSpeech.presenceFresh(0L, 1000L),
                "no presence is not fresh");

        // Protocol payloads, exact keys.
        check(VoiceSpeech.presencePayload(true, false, true, "5.4")
                .equals("{\"screen_on\":true,\"foreground\":false,"
                        + "\"tts_ready\":true,"
                        + "\"remote_version\":\"5.4\"}"),
                "presence payload");
        check(VoiceSpeech.donePayload("u1",
                VoiceSpeech.Route.PHONE, true, "")
                .equals("{\"utterance_id\":\"u1\","
                        + "\"route\":\"phone\",\"ok\":true}"),
                "done payload phone ok");
        check(VoiceSpeech.donePayload("u2",
                VoiceSpeech.Route.PROJECTOR, false,
                "projector_unreachable")
                .equals("{\"utterance_id\":\"u2\","
                        + "\"route\":\"projector\",\"ok\":false,"
                        + "\"error\":\"projector_unreachable\"}"),
                "done payload projector honest failure");

        VoiceSpeech.QueuedUtterance q = VoiceSpeech.parseQueue(
                "{\"utterance_id\":\"abc\",\"text\":\"Boa noite.\","
                        + "\"route_hint\":\"projector\"}");
        check(q != null && q.utteranceId.equals("abc")
                && q.text.equals("Boa noite.")
                && q.routeHint.equals("projector"),
                "queue item parsed");
        check(VoiceSpeech.parseQueue("") == null,
                "empty queue body is null");
        check(VoiceSpeech.parseQueue("{\"text\":\"oi\"}") == null,
                "queue item without id refused");
        check(VoiceSpeech.parseQueue(null) == null,
                "null queue body tolerated");

        // 500-char cap: queued text is refused, never truncated;
        // locally generated text is capped at a word boundary.
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 70; i++) longText.append("palavra ");
        check(VoiceSpeech.validateText(longText.toString())
                .equals("text_too_long"), "over 500 chars refused");
        check(VoiceSpeech.validateText("  ").equals("empty_text"),
                "blank text refused");
        check(VoiceSpeech.validateText("Boa noite.").isEmpty(),
                "normal text speakable");
        String capped = VoiceSpeech.capLocalText(
                longText.toString());
        check(capped.length() <= VoiceSpeech.MAX_CHARS
                && !capped.endsWith("palavr"),
                "local text capped at word boundary");

        // Honest exclusive outcomes: no silent device switch.
        VoiceSpeech.Outcome o = VoiceSpeech.outcome(
                VoiceSpeech.Route.PROJECTOR, false, false, "",
                "projector_unreachable");
        check(!o.ok && o.route == VoiceSpeech.Route.PROJECTOR
                && o.error.equals("projector_unreachable"),
                "projector unreachable fails honestly, no phone fake");
        o = VoiceSpeech.outcome(VoiceSpeech.Route.PROJECTOR,
                false, true, "", "");
        check(o.ok && o.route == VoiceSpeech.Route.PROJECTOR,
                "projector spoke");
        o = VoiceSpeech.outcome(VoiceSpeech.Route.PHONE,
                true, false, "", "");
        check(o.ok && o.route == VoiceSpeech.Route.PHONE
                && o.error.isEmpty(),
                "phone spoke, projector never involved");
        o = VoiceSpeech.outcome(VoiceSpeech.Route.PHONE,
                false, false, "tts_unavailable", "");
        check(!o.ok && o.route == VoiceSpeech.Route.PHONE
                && o.error.equals("tts_unavailable"),
                "no TTS on phone is an explicit failure");

        // Single queue: FIFO, one active, dedup, rate limit.
        VoiceSpeech.Gate gate = new VoiceSpeech.Gate();
        check(gate.offer("a") == VoiceSpeech.Admission.ACCEPTED,
                "gate accepts a");
        check(gate.offer("a") == VoiceSpeech.Admission.DUPLICATE,
                "gate dedups pending a");
        check(gate.offer("b") == VoiceSpeech.Admission.ACCEPTED,
                "gate accepts b behind a");
        check("a".equals(gate.pollNext(10000L)),
                "gate starts a first (FIFO)");
        check(gate.pollNext(10000L) == null,
                "gate holds b while a is active (single queue)");
        check(gate.offer("a") == VoiceSpeech.Admission.DUPLICATE,
                "gate dedups active a");
        gate.finish("a", new VoiceSpeech.Outcome(
                VoiceSpeech.Route.PHONE, true, ""));
        check(gate.offer("a") == VoiceSpeech.Admission.DUPLICATE,
                "gate dedups finished a (re-poll ack, no re-speak)");
        check(gate.finishedOutcome("a") != null
                && gate.finishedOutcome("a").ok
                && gate.finishedOutcome("a").route
                        == VoiceSpeech.Route.PHONE,
                "finished outcome remembered for ack");
        check(gate.pollNext(10000L) == null
                && gate.retryAfterMs(10000L)
                        == VoiceSpeech.MIN_START_GAP_MS,
                "rate limit holds next start");
        check("b".equals(gate.pollNext(
                10000L + VoiceSpeech.MIN_START_GAP_MS)),
                "rate limit releases after gap");
        gate.finish("b", new VoiceSpeech.Outcome(
                VoiceSpeech.Route.PROJECTOR, false,
                "projector_unreachable"));
        check(!gate.isBusy(), "gate idle after finishes");
        // A finish recorded without an offer (invalid text,
        // queue full) still dedups a re-poll.
        gate.finish("never-offered", new VoiceSpeech.Outcome(
                VoiceSpeech.Route.PROJECTOR, false, "text_too_long"));
        check(gate.offer("never-offered")
                == VoiceSpeech.Admission.DUPLICATE,
                "gate dedups finish recorded without offer");

        // Queue cap + cancel.
        VoiceSpeech.Gate full = new VoiceSpeech.Gate();
        for (int i = 0; i < VoiceSpeech.MAX_PENDING; i++) {
            full.offer("id-" + i);
        }
        check(full.offer("one-too-many")
                == VoiceSpeech.Admission.QUEUE_FULL,
                "queue full refused honestly");
        check(full.cancelPending("id-0"),
                "pending utterance can be cancelled (stop)");
        check(full.offer("id-0")
                == VoiceSpeech.Admission.ACCEPTED,
                "cancelled id can be offered again");

        // ---- stop_seq watch (projector voice_stop -> phone) ----
        // Parsing: queue/presence/done body, 204 header, junk.
        check(Long.valueOf(7L).equals(VoiceSpeech.parseStopSeq(
                "{\"utterance_id\":\"a\",\"text\":\"oi\","
                        + "\"stop_seq\":7}")),
                "stop_seq parsed from queue body");
        check(Long.valueOf(3L).equals(VoiceSpeech.parseStopSeq(
                "{\"ok\":true,\"stop_seq\":3,"
                        + "\"voice\":{\"stop_seq\":3}}")),
                "stop_seq parsed from presence/status body");
        check(VoiceSpeech.parseStopSeq(
                "{\"utterance_id\":\"a\",\"text\":\"oi\"}") == null,
                "missing stop_seq is null, not zero");
        check(VoiceSpeech.parseStopSeq("") == null
                && VoiceSpeech.parseStopSeq(null) == null
                && VoiceSpeech.parseStopSeq("not json") == null,
                "unusable body has no stop_seq");
        check(VoiceSpeech.parseStopSeq(
                "{\"stop_seq\":\"7\"}") == null,
                "string stop_seq refused");
        check(VoiceSpeech.parseStopSeq(
                "{\"stop_seq\":1.5}") == null,
                "fractional stop_seq refused");
        // Spoken text containing the field's characters inside
        // its string value must not pose as the field.
        check(Long.valueOf(2L).equals(VoiceSpeech.parseStopSeq(
                "{\"text\":\"diga \\\"stop_seq\\\":99 agora\","
                        + "\"stop_seq\":2}")),
                "stop_seq inside spoken text ignored");
        check(Long.valueOf(42L).equals(
                VoiceSpeech.parseStopSeqHeader(" 42 ")),
                "stop_seq parsed from 204 header");
        check(VoiceSpeech.parseStopSeqHeader("") == null
                && VoiceSpeech.parseStopSeqHeader(null) == null
                && VoiceSpeech.parseStopSeqHeader("abc") == null,
                "bad 204 header has no stop_seq");

        // Baseline: first reading never stops, however large --
        // stops from before this service lived must not silence
        // speech legitimately in progress.
        VoiceSpeech.StopSeqTracker tracker =
                new VoiceSpeech.StopSeqTracker();
        check(!tracker.hasBaseline(), "tracker starts baseless");
        check(tracker.observe(5L, 1000L)
                == VoiceSpeech.StopObservation.BASELINE,
                "first reading is baseline, no stop");
        check(tracker.hasBaseline() && tracker.lastSeq() == 5L,
                "baseline recorded");
        // Repeated: same value, nothing happened.
        check(tracker.observe(5L, 1400L)
                == VoiceSpeech.StopObservation.UNCHANGED,
                "repeated stop_seq is unchanged");
        check(tracker.observe(5L, 1800L)
                == VoiceSpeech.StopObservation.UNCHANGED,
                "repeated again still unchanged");
        // Increment: voice_stop on the projector.
        check(tracker.observe(6L, 2200L)
                == VoiceSpeech.StopObservation.STOP,
                "increment is a stop");
        check(tracker.observe(6L, 2600L)
                == VoiceSpeech.StopObservation.UNCHANGED,
                "same stop not re-fired on next poll");
        // Several stops between polls still stop once.
        check(tracker.observe(9L, 3000L)
                == VoiceSpeech.StopObservation.STOP,
                "multi-increment between polls is a stop");
        check(tracker.lastSeq() == 9L, "last seq follows stop");

        // Launcher reset: counter goes backwards on restart.
        // Re-baseline without stopping; next real stop caught.
        check(tracker.observe(0L, 4000L)
                == VoiceSpeech.StopObservation.RESET,
                "backwards seq is launcher reset, no stop");
        check(tracker.observe(0L, 4400L)
                == VoiceSpeech.StopObservation.UNCHANGED,
                "reset baseline repeats unchanged");
        check(tracker.observe(1L, 4800L)
                == VoiceSpeech.StopObservation.STOP,
                "stop after reset increments from new baseline");

        // Wrap: long overflow MAX -> MIN is +1, a stop, and
        // counting continues from there.
        VoiceSpeech.StopSeqTracker wrap =
                new VoiceSpeech.StopSeqTracker();
        check(wrap.observe(Long.MAX_VALUE, 1000L)
                == VoiceSpeech.StopObservation.BASELINE,
                "wrap tracker baseline at MAX");
        check(wrap.observe(Long.MIN_VALUE, 1400L)
                == VoiceSpeech.StopObservation.STOP,
                "wrap MAX->MIN is an increment stop");
        check(wrap.observe(Long.MIN_VALUE + 1L, 1800L)
                == VoiceSpeech.StopObservation.STOP,
                "counting continues after wrap");

        // Self-stop: our own voice_stop echo is absorbed, so
        // speech started after it survives; an external stop
        // on top of ours still stops.
        VoiceSpeech.StopSeqTracker self =
                new VoiceSpeech.StopSeqTracker();
        self.observe(2L, 1000L);
        self.noteSelfStop(1100L);
        check(self.observe(3L, 1500L)
                == VoiceSpeech.StopObservation.SELF_STOP,
                "own voice_stop echo absorbed");
        check(self.observe(4L, 1900L)
                == VoiceSpeech.StopObservation.STOP,
                "next increment is a real stop again");
        self.noteSelfStop(2000L);
        check(self.observe(6L, 2400L)
                == VoiceSpeech.StopObservation.STOP,
                "external stop coalesced with ours still stops");
        // Credit expires: a stop command that never landed
        // cannot swallow a much later real stop.
        self.noteSelfStop(3000L);
        check(self.observe(7L,
                3000L + VoiceSpeech.SELF_STOP_ABSORB_MS + 1L)
                == VoiceSpeech.StopObservation.STOP,
                "expired self-stop credit does not absorb");
        // Cancelled credit (command never reached projector).
        VoiceSpeech.StopSeqTracker cancelled =
                new VoiceSpeech.StopSeqTracker();
        cancelled.observe(0L, 1000L);
        cancelled.noteSelfStop(1100L);
        cancelled.cancelSelfStop();
        check(cancelled.pendingSelfStops() == 0
                && cancelled.observe(1L, 1500L)
                        == VoiceSpeech.StopObservation.STOP,
                "cancelled self-stop credit does not absorb");
        // Self-stop before any baseline: first reading is the
        // baseline (local speech already stopped by us).
        VoiceSpeech.StopSeqTracker early =
                new VoiceSpeech.StopSeqTracker();
        early.noteSelfStop(500L);
        check(early.observe(1L, 900L)
                == VoiceSpeech.StopObservation.BASELINE,
                "self-stop before baseline stays baseline");
        check(VoiceSpeech.selfStopDefinitivelyFailed(
                "ConnectException: refused")
                && !VoiceSpeech.selfStopDefinitivelyFailed(
                        "SocketTimeoutException: Read timed out")
                && !VoiceSpeech.selfStopDefinitivelyFailed(""),
                "only connect failures cancel self-stop credit");

        System.out.println("VoiceSpeechTest: all checks passed");
    }
}
