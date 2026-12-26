package com.thedrackjesus.jarvisremotehid;

public final class VoiceStateTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceState.State next(VoiceState.State s,
                                         VoiceState.Event e) {
        return VoiceState.next(s, e);
    }

    public static void main(String[] args) {
        // Wire names are the shared contract with the projector.
        check(VoiceState.State.IDLE.wire.equals("idle"), "wire idle");
        check(VoiceState.State.LISTENING.wire.equals("listening"),
                "wire listening");
        check(VoiceState.State.THINKING.wire.equals("thinking"),
                "wire thinking");
        check(VoiceState.State.EXECUTING.wire.equals("executing"),
                "wire executing");
        check(VoiceState.State.SPEAKING.wire.equals("speaking"),
                "wire speaking");
        check(VoiceState.fromWire("listening")
                == VoiceState.State.LISTENING, "fromWire listening");
        check(VoiceState.fromWire(" Speaking ")
                == VoiceState.State.SPEAKING, "fromWire trims/case");
        check(VoiceState.fromWire("bogus") == null,
                "fromWire unknown is null");
        check(VoiceState.fromWire(null) == null, "fromWire null");

        // Happy path: tap -> partial -> final -> recognized ->
        // executed quietly -> idle.
        VoiceState.State s = VoiceState.State.IDLE;
        s = next(s, VoiceState.Event.TAP_MIC);
        check(s == VoiceState.State.LISTENING, "tap listens");
        s = next(s, VoiceState.Event.PARTIAL_TEXT);
        check(s == VoiceState.State.LISTENING, "partial stays");
        s = next(s, VoiceState.Event.FINAL_TEXT);
        check(s == VoiceState.State.THINKING, "final thinks");
        s = next(s, VoiceState.Event.PARSED_RECOGNIZED);
        check(s == VoiceState.State.EXECUTING, "recognized executes");
        s = next(s, VoiceState.Event.EXECUTION_DONE);
        check(s == VoiceState.State.IDLE, "done returns to idle");

        // Not understood: thinking -> speaking -> idle.
        s = next(VoiceState.State.THINKING,
                VoiceState.Event.PARSED_UNRECOGNIZED);
        check(s == VoiceState.State.SPEAKING,
                "unrecognized speaks the reply");
        check(next(s, VoiceState.Event.SPEECH_DONE)
                == VoiceState.State.IDLE, "speech done idles");
        check(next(s, VoiceState.Event.SPEECH_FAILED)
                == VoiceState.State.IDLE, "speech failure idles");

        // Executed with spoken reply / failed with spoken reply.
        check(next(VoiceState.State.EXECUTING,
                VoiceState.Event.EXECUTION_DONE_SPEAKING)
                == VoiceState.State.SPEAKING, "done+reply speaks");
        check(next(VoiceState.State.EXECUTING,
                VoiceState.Event.EXECUTION_FAILED_SPEAKING)
                == VoiceState.State.SPEAKING, "failed+reply speaks");
        check(next(VoiceState.State.EXECUTING,
                VoiceState.Event.EXECUTION_FAILED)
                == VoiceState.State.IDLE, "quiet failure idles");

        // Listening exits: cancel, error/timeout/no-match.
        check(next(VoiceState.State.LISTENING,
                VoiceState.Event.TAP_CANCEL)
                == VoiceState.State.IDLE, "tap again cancels");
        check(next(VoiceState.State.LISTENING,
                VoiceState.Event.LISTEN_FAILED)
                == VoiceState.State.IDLE, "listen failure idles");

        // Barge-in: tap while speaking listens again.
        check(next(VoiceState.State.SPEAKING,
                VoiceState.Event.TAP_MIC)
                == VoiceState.State.LISTENING, "barge-in tap");

        // Invalid transitions keep state (late callbacks).
        check(next(VoiceState.State.IDLE,
                VoiceState.Event.FINAL_TEXT)
                == VoiceState.State.IDLE, "late final ignored");
        check(next(VoiceState.State.EXECUTING,
                VoiceState.Event.TAP_MIC)
                == VoiceState.State.EXECUTING,
                "tap while executing ignored");
        check(next(VoiceState.State.THINKING,
                VoiceState.Event.SPEECH_DONE)
                == VoiceState.State.THINKING,
                "stale speech-done ignored");
        check(next(null, VoiceState.Event.TAP_MIC)
                == VoiceState.State.LISTENING, "null state is idle");
        check(next(VoiceState.State.LISTENING, null)
                == VoiceState.State.LISTENING, "null event keeps");

        // RESET from everywhere.
        for (VoiceState.State state : VoiceState.State.values()) {
            check(next(state, VoiceState.Event.RESET)
                    == VoiceState.State.IDLE,
                    "reset from " + state.wire);
        }
        check(!VoiceState.isBusy(VoiceState.State.IDLE)
                && VoiceState.isBusy(VoiceState.State.LISTENING),
                "isBusy");

        // Mirrored projector transition graph.
        check(VoiceState.canTransition(VoiceState.State.IDLE,
                VoiceState.State.LISTENING), "graph idle->listening");
        check(VoiceState.canTransition(VoiceState.State.LISTENING,
                VoiceState.State.THINKING), "graph listening->thinking");
        check(VoiceState.canTransition(VoiceState.State.THINKING,
                VoiceState.State.EXECUTING), "graph thinking->executing");
        check(VoiceState.canTransition(VoiceState.State.EXECUTING,
                VoiceState.State.SPEAKING), "graph executing->speaking");
        check(VoiceState.canTransition(VoiceState.State.SPEAKING,
                VoiceState.State.LISTENING), "graph speaking->listening");
        check(!VoiceState.canTransition(VoiceState.State.SPEAKING,
                VoiceState.State.EXECUTING),
                "graph speaking->executing invalid (barge-in first)");
        check(!VoiceState.canTransition(VoiceState.State.LISTENING,
                VoiceState.State.EXECUTING),
                "graph listening->executing invalid");
        check(VoiceState.canTransition(VoiceState.State.EXECUTING,
                VoiceState.State.IDLE), "graph any->idle reset");

        System.out.println("VoiceStateTest: all checks passed");
    }
}
