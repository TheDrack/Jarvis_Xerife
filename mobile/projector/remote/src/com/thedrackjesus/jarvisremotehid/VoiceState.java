package com.thedrackjesus.jarvisremotehid;

/**
 * v5.3 voice agent state machine, mirrored with the projector
 * half of the voice slice. The wire names are the shared
 * contract: idle, listening, thinking, executing, speaking.
 * Pure JVM so every transition is unit-testable; the Remote UI
 * only renders the current state (mic button label/color plus a
 * discreet overlay chip) and feeds events in.
 *
 * Invalid transitions keep the current state instead of
 * throwing: a late recognizer callback or a duplicated network
 * reply must never crash or wedge the remote. RESET is the one
 * event accepted from every state (pause/destroy/error path).
 */
final class VoiceState {
    enum State {
        IDLE("idle", "Voz", 0xFFBFE9FF),
        LISTENING("listening", "Ouvindo\u2026", 0xFFFF6B6B),
        THINKING("thinking", "Pensando\u2026", 0xFFFFD166),
        EXECUTING("executing", "Executando\u2026", 0xFF7BF1A8),
        SPEAKING("speaking", "Falando\u2026", 0xFF6ECBFF);

        final String wire;
        final String label;
        /** ARGB dot/button accent for this state. */
        final int colorArgb;

        State(String wire, String label, int colorArgb) {
            this.wire = wire;
            this.label = label;
            this.colorArgb = colorArgb;
        }
    }

    enum Event {
        /** Mic tapped from idle (or while speaking: barge-in). */
        TAP_MIC,
        /** Mic tapped again while listening: cancel. */
        TAP_CANCEL,
        PARTIAL_TEXT,
        FINAL_TEXT,
        /** Recognizer error, timeout, no match, no permission,
         *  or no recognition service on the phone. */
        LISTEN_FAILED,
        PARSED_RECOGNIZED,
        /** Not understood / ambiguous: the reply is spoken. */
        PARSED_UNRECOGNIZED,
        EXECUTION_DONE,
        /** Executed and the projector is speaking the reply. */
        EXECUTION_DONE_SPEAKING,
        /** Failed and the failure is being spoken. */
        EXECUTION_FAILED_SPEAKING,
        EXECUTION_FAILED,
        SPEECH_DONE,
        SPEECH_FAILED,
        RESET
    }

    private VoiceState() {}

    static State next(State state, Event event) {
        if (state == null) state = State.IDLE;
        if (event == null) return state;
        if (event == Event.RESET) return State.IDLE;
        switch (state) {
            case IDLE:
                return event == Event.TAP_MIC
                        ? State.LISTENING : state;
            case LISTENING:
                switch (event) {
                    case PARTIAL_TEXT:
                        return State.LISTENING;
                    case FINAL_TEXT:
                        return State.THINKING;
                    case TAP_CANCEL:
                    case LISTEN_FAILED:
                        return State.IDLE;
                    default:
                        return state;
                }
            case THINKING:
                switch (event) {
                    case PARSED_RECOGNIZED:
                        return State.EXECUTING;
                    case PARSED_UNRECOGNIZED:
                        return State.SPEAKING;
                    default:
                        return state;
                }
            case EXECUTING:
                switch (event) {
                    case EXECUTION_DONE:
                    case EXECUTION_FAILED:
                        return State.IDLE;
                    case EXECUTION_DONE_SPEAKING:
                    case EXECUTION_FAILED_SPEAKING:
                        return State.SPEAKING;
                    default:
                        return state;
                }
            case SPEAKING:
                switch (event) {
                    case SPEECH_DONE:
                    case SPEECH_FAILED:
                        return State.IDLE;
                    case TAP_MIC:
                        // Barge-in by tap: stop talking, listen.
                        return State.LISTENING;
                    default:
                        return state;
                }
            default:
                return state;
        }
    }

    /**
     * Transition graph mirrored exactly from the projector
     * AgentState contract (any state -> idle is reset, same ->
     * same is idempotent; speaking -> executing is invalid on
     * purpose: barge-in stops speech first). The event machine
     * above is the Remote's stricter flow on top of this graph.
     */
    static boolean canTransition(State from, State to) {
        if (from == null || to == null) return false;
        if (to == State.IDLE || from == to) return true;
        switch (from) {
            case IDLE:
                return to == State.LISTENING || to == State.THINKING
                        || to == State.EXECUTING
                        || to == State.SPEAKING;
            case LISTENING:
                return to == State.THINKING || to == State.SPEAKING;
            case THINKING:
                return to == State.EXECUTING || to == State.SPEAKING
                        || to == State.LISTENING;
            case EXECUTING:
                return to == State.SPEAKING || to == State.THINKING;
            case SPEAKING:
                return to == State.LISTENING || to == State.THINKING;
            default:
                return false;
        }
    }

    /** Projector-reported state name -> local state, or null. */
    static State fromWire(String wire) {
        if (wire == null) return null;
        String w = wire.trim().toLowerCase(java.util.Locale.ROOT);
        for (State s : State.values()) {
            if (s.wire.equals(w)) return s;
        }
        return null;
    }

    static boolean isBusy(State state) {
        return state != null && state != State.IDLE;
    }
}
