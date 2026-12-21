package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Bounded queue for discrete HID commands pressed while Bluetooth is
 * still connecting. Commands expire instead of firing minutes later. */
final class HidCommandQueue {
    static final int KEY = 1;
    static final int CONSUMER = 2;
    static final int CLICK = 3;
    static final int SCROLL = 4;
    static final int TEXT = 5;

    static final class Command {
        final int kind;
        final int value;
        final int x;
        final int y;
        final String text;
        final long createdMs;

        Command(int kind, int value, int x, int y, String text, long nowMs) {
            this.kind = kind;
            this.value = value;
            this.x = x;
            this.y = y;
            this.text = text;
            this.createdMs = nowMs;
        }
    }

    private static final int MAX = 32;
    private static final long TTL_MS = 20000;
    private final ArrayDeque<Command> queue = new ArrayDeque<>();

    synchronized boolean offer(Command command, long nowMs) {
        prune(nowMs);
        if (queue.size() >= MAX) return false;
        queue.addLast(command);
        return true;
    }

    synchronized List<Command> drain(long nowMs) {
        prune(nowMs);
        List<Command> out = new ArrayList<>(queue);
        queue.clear();
        return out;
    }

    /**
     * Claim one queued command by identity (v4.1 Wi-Fi fallback).
     * Returns true only if it was still queued, so whichever route
     * claims it first -- HID drain on connect or the fallback timer
     * -- is the only one that executes it. Never both.
     */
    synchronized boolean remove(Command command) {
        return queue.remove(command);
    }

    synchronized int size(long nowMs) {
        prune(nowMs);
        return queue.size();
    }

    private void prune(long nowMs) {
        while (!queue.isEmpty()
                && nowMs - queue.peekFirst().createdMs > TTL_MS) {
            queue.removeFirst();
        }
    }
}
