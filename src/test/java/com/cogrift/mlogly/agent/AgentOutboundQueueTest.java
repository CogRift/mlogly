package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentOutboundQueueTest {
    @Test
    void staysBoundedAndTransitionsToOneTerminalBackpressureItem() throws Exception {
        AgentOutboundQueue<String> queue = new AgentOutboundQueue<>(3);
        assertTrue(queue.offer("event-1"));
        assertTrue(queue.offer("event-2"));
        assertTrue(queue.offer("event-3"));
        assertEquals(3, queue.size());

        assertFalse(queue.offer("event-4"));
        assertTrue(queue.overflowed());
        assertEquals(0, queue.size(), "overflow clears stale queued events");
        assertTrue(queue.replaceWithTerminal("BACKPRESSURE"));
        assertEquals(1, queue.size());
        assertFalse(queue.offer("event-5"));
        assertFalse(queue.replaceWithTerminal("second-terminal"));

        assertEquals("BACKPRESSURE", queue.poll(1, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertTrue(queue.isEmpty());
    }

    @Test
    void normalQueuePreservesFifoOrder() throws Exception {
        AgentOutboundQueue<Integer> queue = new AgentOutboundQueue<>(4);
        assertTrue(queue.offer(1));
        assertTrue(queue.offer(2));
        assertEquals(1, queue.poll(1, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertEquals(2, queue.poll(1, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertTrue(queue.isEmpty());
        assertFalse(queue.overflowed());
    }

    @Test
    void rejectsInvalidCapacityAndNullEntries() {
        assertThrows(IllegalArgumentException.class, () -> new AgentOutboundQueue<>(0));
        AgentOutboundQueue<String> queue = new AgentOutboundQueue<>(1);
        assertFalse(queue.offer(null));
        assertFalse(queue.overflowed());
    }
}
