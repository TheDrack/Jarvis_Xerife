package com.thedrackjesus.jarvisremotehid;

/**
 * Connection-help state machine (v5.1): open -> check saved
 * projector -> silent rediscovery (IP changed) -> plain-language
 * instructions -> in-app QR scan -> validate -> connected.
 * A failed validation returns to instructions and must never
 * overwrite the previous configuration (the caller validates
 * before saving). Pure logic for JVM tests.
 */
final class ConnectFlow {
    enum State {
        IDLE, CHECKING, REDISCOVERING, INSTRUCTIONS,
        SCANNING, VALIDATING, CONNECTED
    }

    enum Event {
        OPEN, CHECK_OK, CHECK_FAIL,
        REDISCOVERY_OK, REDISCOVERY_FAIL,
        SCAN_TAPPED, QR_READ, QR_INVALID,
        VALIDATE_OK, VALIDATE_FAIL,
        CAMERA_DENIED, SCAN_CANCELLED, DISMISSED
    }

    private ConnectFlow() {}

    static State next(State state, Event event) {
        if (state == null) state = State.IDLE;
        if (event == null) return state;
        switch (event) {
            case OPEN:
                return State.CHECKING;
            case CHECK_OK:
            case REDISCOVERY_OK:
            case VALIDATE_OK:
                return State.CONNECTED;
            case CHECK_FAIL:
                return State.REDISCOVERING;
            case REDISCOVERY_FAIL:
                return State.INSTRUCTIONS;
            case SCAN_TAPPED:
                return state == State.INSTRUCTIONS
                        || state == State.IDLE
                        || state == State.CONNECTED
                        ? State.SCANNING : state;
            case QR_READ:
                return state == State.SCANNING
                        ? State.VALIDATING : state;
            case QR_INVALID:
                // Keep scanning; caller shows a plain message.
                return state;
            case VALIDATE_FAIL:
            case CAMERA_DENIED:
            case SCAN_CANCELLED:
                return State.INSTRUCTIONS;
            case DISMISSED:
                return State.IDLE;
            default:
                return state;
        }
    }

    static boolean showInstructions(State state) {
        return state == State.INSTRUCTIONS;
    }

    static boolean showScanner(State state) {
        return state == State.SCANNING
                || state == State.VALIDATING;
    }
}
