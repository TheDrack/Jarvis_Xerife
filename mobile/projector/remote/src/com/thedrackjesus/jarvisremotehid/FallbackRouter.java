package com.thedrackjesus.jarvisremotehid;

/**
 * v4.1 Wi-Fi fallback routing for discrete remote commands
 * (D-pad/OK/Home/Back/volume/play, click, scroll, text).
 *
 * Bluetooth HID stays primary. A command pressed while HID is
 * disconnected gets a short grace window (~250 ms of continuous
 * disconnection) for the reconnect already in flight to land; if
 * HID is still down when the window closes -- or was already down
 * for longer than the window when the button was pressed -- the
 * command goes once over Wi-Fi UDP (remote_key / remote_tap /
 * remote_scroll / remote_text, launcher dedupes sid+seq) instead
 * of waiting in the HID queue. Pure JVM so it is unit-testable.
 */
final class FallbackRouter {
    static final long FALLBACK_AFTER_MS = 250;

    enum Route { HID, WAIT, WIFI }

    private FallbackRouter() {}

    /**
     * disconnectedSinceMs is when the current continuous HID
     * disconnection was first observed (0 = unknown / connected).
     * Unknown is treated as "just disconnected": wait the window.
     */
    static Route route(boolean hidConnected, long disconnectedSinceMs,
                       long nowMs) {
        if (hidConnected) return Route.HID;
        if (disconnectedSinceMs <= 0) return Route.WAIT;
        return nowMs - disconnectedSinceMs >= FALLBACK_AFTER_MS
                ? Route.WIFI : Route.WAIT;
    }

    /** Milliseconds left in the grace window (0 when it closed). */
    static long waitMs(long disconnectedSinceMs, long nowMs) {
        if (disconnectedSinceMs <= 0) return FALLBACK_AFTER_MS;
        long left = disconnectedSinceMs + FALLBACK_AFTER_MS - nowMs;
        return left > 0 ? left : 0;
    }

    /** Launcher remote_* action for a queued command kind. */
    static String actionFor(int kind) {
        switch (kind) {
            case HidCommandQueue.KEY:
            case HidCommandQueue.CONSUMER:
                return "remote_key";
            case HidCommandQueue.CLICK:
                return "remote_tap";
            case HidCommandQueue.SCROLL:
                return "remote_scroll";
            case HidCommandQueue.TEXT:
                return "remote_text";
            default:
                return null;
        }
    }

    /**
     * Launcher remote_key name for a HID keyboard usage (KEY) or
     * consumer usage (CONSUMER); null when the launcher has no
     * such key (command must not be sent over Wi-Fi).
     */
    static String keyName(int kind, int value) {
        if (kind == HidCommandQueue.KEY) {
            switch (value) {
                case 0x52: return "up";        // HidMouseBridge.KEY_UP
                case 0x51: return "down";      // KEY_DOWN
                case 0x50: return "left";      // KEY_LEFT
                case 0x4F: return "right";     // KEY_RIGHT
                case 0x28: return "ok";        // KEY_ENTER
                case 0x2A: return "backspace";
                default: return null;
            }
        }
        if (kind == HidCommandQueue.CONSUMER) {
            switch (value) {
                case 0xE9: return "vol_up";    // CONSUMER_VOL_UP
                case 0xEA: return "vol_down";  // CONSUMER_VOL_DOWN
                case 0xCD: return "play_pause";// CONSUMER_PLAY_PAUSE
                case 0xB6: return "prev";      // CONSUMER_MEDIA_PREV
                case 0xB5: return "next";      // CONSUMER_MEDIA_NEXT
                case 0x223: return "home";     // CONSUMER_AC_HOME
                case 0x224: return "back";     // CONSUMER_AC_BACK
                default: return null;
            }
        }
        return null;
    }
}
