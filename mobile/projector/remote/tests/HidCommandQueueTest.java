package com.thedrackjesus.jarvisremotehid;

import java.util.List;

public final class HidCommandQueueTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        HidCommandQueue q = new HidCommandQueue();
        check(q.offer(new HidCommandQueue.Command(
                HidCommandQueue.KEY, 0x52, 0, 0, null, 1000), 1000),
                "queue accepts D-pad while connecting");
        check(q.offer(new HidCommandQueue.Command(
                HidCommandQueue.CLICK, 1, 512, 300, null, 1100), 1100),
                "queue accepts click with pointer target");
        List<HidCommandQueue.Command> drained = q.drain(1200);
        check(drained.size() == 2
                && drained.get(0).kind == HidCommandQueue.KEY
                && drained.get(1).x == 512,
                "queue drains in press order");
        check(q.size(1200) == 0, "queue empty after drain");

        q.offer(new HidCommandQueue.Command(
                HidCommandQueue.KEY, 0x28, 0, 0, null, 0), 0);
        check(q.drain(21000).isEmpty(), "stale queued OK expires");

        boolean all = true;
        for (int i = 0; i < 40; i++) {
            all &= q.offer(new HidCommandQueue.Command(
                    HidCommandQueue.KEY, i, 0, 0, null, 30000), 30000)
                    || i >= 32;
        }
        check(all && q.size(30000) == 32, "queue is bounded");

        // v4.1 fallback claim: exactly one route executes a command.
        HidCommandQueue q2 = new HidCommandQueue();
        HidCommandQueue.Command ok = new HidCommandQueue.Command(
                HidCommandQueue.KEY, 0x28, 0, 0, null, 40000);
        HidCommandQueue.Command up = new HidCommandQueue.Command(
                HidCommandQueue.KEY, 0x52, 0, 0, null, 40010);
        q2.offer(ok, 40000);
        q2.offer(up, 40010);
        check(q2.remove(ok), "fallback timer claims queued OK");
        check(!q2.remove(ok), "same command cannot be claimed twice");
        List<HidCommandQueue.Command> rest = q2.drain(40100);
        check(rest.size() == 1 && rest.get(0) == up,
                "HID drain after fallback claim has no duplicate OK");
        check(!q2.remove(up), "drained command cannot fall back later");
        System.out.println("HidCommandQueueTest: all checks passed");
    }
}
