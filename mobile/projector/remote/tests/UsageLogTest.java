package com.thedrackjesus.jarvisremotehid;

public class UsageLogTest {
    public static void main(String[] args) {
        UsageLog u = new UsageLog();
        u.connected(1000);
        u.note("touchpad_move", 1100);
        u.note("touchpad_move", 1200);
        u.note("laser_move", 1300);
        u.appStatus();
        u.sendFalse();
        u.fallback(true);
        u.fallback(false);
        long duration = u.disconnected(2500);
        if (duration != 1500) throw new AssertionError("duration " + duration);
        String s = u.snapshot(2600, 42, 3, true, false);
        String[] must = {"last=laser_move", "disconnects=1",
                "app_status_changes=1", "send_report_false=1",
                "fallback_ok=1", "fallback_fail=1",
                "touchpad_move:2", "laser_move:1"};
        for (String m : must) {
            if (!s.contains(m)) throw new AssertionError(m + " missing in " + s);
        }
        System.out.println("UsageLogTest ok: " + s);
    }
}
