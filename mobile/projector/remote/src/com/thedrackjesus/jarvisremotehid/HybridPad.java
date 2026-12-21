package com.thedrackjesus.jarvisremotehid;

/**
 * Hybrid touchpad (v3.8, corrected design): one surface, no OK,
 * no manual mode. Two ways to move the same pointer:
 *
 *  - Hold in the arrow zone (outer ring of the pad): pointer moves
 *    continuously in that direction, accelerating while held
 *    (like holding a D-pad direction, but for the mouse).
 *  - Drag anywhere: pointer follows the finger relatively.
 *
 * Tap does nothing (OK lives on its own button). A quick move past
 * slop wins over hold, so starting a drag from the edge still
 * drags. Pure JVM; units dp/ms, pad coordinates normalized 0..1
 * for zone detection plus dp deltas for drag.
 */
final class HybridPad {
    enum Kind { NONE, MOUSE }
    static final class Event {
        final Kind kind; final double dx, dy; // dp
        Event(Kind k, double dx, double dy) { kind = k; this.dx = dx; this.dy = dy; }
        static final Event NONE = new Event(Kind.NONE, 0, 0);
    }

    static final double SLOP = 12;          // dp before drag wins
    static final long HOLD_ENGAGE_MS = 110; // still in arrow zone -> hold-move
    static final double ZONE_RADIUS = 0.30; // normalized dist from center
    static final double SPEED_START = 140;  // dp/s
    static final double SPEED_MAX = 950;    // dp/s
    static final double ACCEL = 700;        // dp/s^2

    private enum Mode { IDLE, UNDECIDED, DRAG, HOLD }
    private Mode mode = Mode.IDLE;
    private double downX, downY, lastX, lastY;
    private long downT, lastTickT;
    private double dirX, dirY; // unit vector for hold
    private boolean inZone;
    private double radius;

    /** nx,ny: normalized 0..1 position in pad; x,y: dp position. */
    void down(double nx, double ny, double x, double y, long t) {
        mode = Mode.UNDECIDED;
        downX = lastX = x; downY = lastY = y; downT = lastTickT = t;
        double cx = nx - 0.5, cy = ny - 0.5;
        double r = Math.hypot(cx, cy);
        inZone = r >= ZONE_RADIUS; radius = r;
        if (r > 0.001) { dirX = cx / r; dirY = cy / r; }
        else { dirX = 0; dirY = 0; }
    }

    Event move(double x, double y, long t) {
        if (mode == Mode.IDLE) return Event.NONE;
        double dx = x - lastX, dy = y - lastY;
        lastX = x; lastY = y;
        if (mode == Mode.DRAG)
            return (dx == 0 && dy == 0) ? Event.NONE
                    : new Event(Kind.MOUSE, dx, dy);
        if (mode == Mode.HOLD) return Event.NONE; // tick drives it
        // UNDECIDED: moving past slop = drag, wherever it started.
        if (Math.hypot(x - downX, y - downY) >= SLOP) {
            mode = Mode.DRAG;
            return new Event(Kind.MOUSE, x - downX, y - downY);
        }
        return Event.NONE;
    }

    /** Call every ~16ms while finger is down. */
    Event tick(long t) {
        if (mode == Mode.UNDECIDED && inZone
                && t - downT >= HOLD_ENGAGE_MS
                && Math.hypot(lastX - downX, lastY - downY) < SLOP) {
            mode = Mode.HOLD;
            lastTickT = t;
            return Event.NONE;
        }
        if (mode != Mode.HOLD) return Event.NONE;
        long dtMs = t - lastTickT;
        if (dtMs <= 0) return Event.NONE;
        lastTickT = t;
        double heldSec = Math.max(0, (t - downT - HOLD_ENGAGE_MS) / 1000.0);
        // Edge motion: farther from center = faster base speed,
        // plus acceleration the longer it is held.
        double edge = Math.max(0, Math.min(1,
                (radius - ZONE_RADIUS) / (0.72 - ZONE_RADIUS)));
        double base = SPEED_START + edge * 520;
        double speed = Math.min(SPEED_MAX, base + ACCEL * heldSec);
        double d = speed * dtMs / 1000.0;
        return new Event(Kind.MOUSE, dirX * d, dirY * d);
    }

    Event up(long t) { mode = Mode.IDLE; return Event.NONE; }
    void cancel() { mode = Mode.IDLE; }
    boolean isHold() { return mode == Mode.HOLD; }
}
