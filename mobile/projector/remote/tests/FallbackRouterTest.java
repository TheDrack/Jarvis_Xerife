package com.thedrackjesus.jarvisremotehid;

public final class FallbackRouterTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        // HID connected always wins, however long it was down before.
        check(FallbackRouter.route(true, 1000, 999999)
                == FallbackRouter.Route.HID, "connected -> HID");

        // Fresh disconnection: grace window, then Wi-Fi at ~250 ms.
        check(FallbackRouter.route(false, 1000, 1000)
                == FallbackRouter.Route.WAIT, "just disconnected -> wait");
        check(FallbackRouter.route(false, 1000, 1249)
                == FallbackRouter.Route.WAIT, "249 ms down -> still wait");
        check(FallbackRouter.route(false, 1000, 1250)
                == FallbackRouter.Route.WIFI, "250 ms down -> Wi-Fi");
        check(FallbackRouter.route(false, 1000, 60000)
                == FallbackRouter.Route.WIFI,
                "long disconnected (bond lost) -> Wi-Fi immediately");

        // Unknown disconnect start behaves as just disconnected.
        check(FallbackRouter.route(false, 0, 5000)
                == FallbackRouter.Route.WAIT, "unknown start -> wait");
        check(FallbackRouter.waitMs(0, 5000) == 250,
                "unknown start waits full window");
        check(FallbackRouter.waitMs(1000, 1100) == 150,
                "waitMs counts down the window");
        check(FallbackRouter.waitMs(1000, 2000) == 0,
                "waitMs closes at zero");

        // Every discrete command maps to a launcher remote_* action.
        check("remote_key".equals(FallbackRouter.actionFor(
                HidCommandQueue.KEY)), "key -> remote_key");
        check("remote_key".equals(FallbackRouter.actionFor(
                HidCommandQueue.CONSUMER)), "consumer -> remote_key");
        check("remote_tap".equals(FallbackRouter.actionFor(
                HidCommandQueue.CLICK)), "click -> remote_tap");
        check("remote_scroll".equals(FallbackRouter.actionFor(
                HidCommandQueue.SCROLL)), "scroll -> remote_scroll");
        check("remote_text".equals(FallbackRouter.actionFor(
                HidCommandQueue.TEXT)), "text -> remote_text");
        check(FallbackRouter.actionFor(99) == null,
                "unknown kind has no Wi-Fi action");

        // Key names match the launcher remote_key vocabulary.
        check("up".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x52)), "KEY_UP -> up");
        check("down".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x51)), "KEY_DOWN -> down");
        check("left".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x50)), "KEY_LEFT -> left");
        check("right".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x4F)), "KEY_RIGHT -> right");
        check("ok".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x28)), "KEY_ENTER -> ok");
        check("backspace".equals(FallbackRouter.keyName(
                HidCommandQueue.KEY, 0x2A)), "backspace -> backspace");
        check("vol_up".equals(FallbackRouter.keyName(
                HidCommandQueue.CONSUMER, 0xE9)), "vol up");
        check("vol_down".equals(FallbackRouter.keyName(
                HidCommandQueue.CONSUMER, 0xEA)), "vol down");
        check("play_pause".equals(FallbackRouter.keyName(
                HidCommandQueue.CONSUMER, 0xCD)), "play/pause");
        check("home".equals(FallbackRouter.keyName(
                HidCommandQueue.CONSUMER, 0x223)), "home");
        check("back".equals(FallbackRouter.keyName(
                HidCommandQueue.CONSUMER, 0x224)), "back");
        check(FallbackRouter.keyName(HidCommandQueue.KEY, 0x29) == null,
                "escape has no launcher key -> not sent");
        check(FallbackRouter.keyName(HidCommandQueue.CLICK, 1) == null,
                "click is not a key");
        System.out.println("FallbackRouterTest: all checks passed");
    }
}
