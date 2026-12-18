package com.cogrift.mlogly.agent;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Bounded per-client queue with a one-way overflow transition to a terminal backpressure frame. */
final class AgentOutboundQueue<T> {
    private final ArrayBlockingQueue<T> queue;
    private volatile boolean overflowed;
    private volatile boolean terminalQueued;

    AgentOutboundQueue(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        queue = new ArrayBlockingQueue<>(capacity);
    }

    synchronized boolean offer(T item) {
        if (item == null || overflowed || terminalQueued) return false;
        if (queue.offer(item)) return true;
        overflowed = true;
        queue.clear();
        return false;
    }

    synchronized boolean replaceWithTerminal(T terminal) {
        if (!overflowed || terminal == null || terminalQueued) return false;
        queue.clear();
        boolean accepted = queue.offer(terminal);
        terminalQueued = accepted;
        return accepted;
    }

    T poll(long timeout, TimeUnit unit) throws InterruptedException {
        return queue.poll(timeout, unit);
    }

    boolean isEmpty() { return queue.isEmpty(); }
    int size() { return queue.size(); }
    boolean overflowed() { return overflowed; }

    void clear() { queue.clear(); }
}
