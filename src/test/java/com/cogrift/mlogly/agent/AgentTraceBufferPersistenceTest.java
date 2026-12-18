package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentTraceBufferPersistenceTest {
    @Test
    void persistsSamplesAndContinuesSequenceAcrossRestart(@TempDir Path directory) {
        Path file = directory.resolve("trace-history.json");
        String firstProvider;
        try (AgentTraceBuffer first = new AgentTraceBuffer(file)) {
            firstProvider = (String) first.status().get("providerInstanceId");
            first.record("processor.observed", 11, 0, true);
            first.record("processor.state-sampled", 11, 1, true);
            first.flushNow();
            assertEquals(2L, ((Number) first.status().get("persistedThroughSequence")).longValue());
        }

        try (AgentTraceBuffer restarted = new AgentTraceBuffer(file)) {
            Map<String, Object> recovered = restarted.after(0, 10);
            List<?> events = (List<?>) recovered.get("events");
            assertEquals(2, events.size());
            assertEquals(2L, ((Number) recovered.get("latestSequence")).longValue());
            assertEquals("sampled", recovered.get("coverage"));
            assertNotEquals(firstProvider, recovered.get("providerInstanceId"));
            assertEquals(firstProvider, ((Map<?, ?>) events.get(0)).get("providerInstanceId"));

            restarted.record("processor.state-sampled", 11, 2, true);
            restarted.flushNow();
        }

        try (AgentTraceBuffer third = new AgentTraceBuffer(file)) {
            Map<String, Object> recovered = third.after(1, 10);
            assertEquals(3L, ((Number) recovered.get("latestSequence")).longValue());
            List<?> events = (List<?>) recovered.get("events");
            assertEquals(2, events.size());
            assertEquals(2L, ((Number) ((Map<?, ?>) events.get(0)).get("sequence")).longValue());
            assertEquals(3L, ((Number) ((Map<?, ?>) events.get(1)).get("sequence")).longValue());
        }
    }

    @Test
    void boundsHistoryAndReportsGapAfterOldEventsAreEvicted(@TempDir Path directory) throws java.io.IOException {
        Path file = directory.resolve("trace-history.json");
        try (AgentTraceBuffer trace = new AgentTraceBuffer(file)) {
            for (int i = 0; i < 5002; i++) trace.record("processor.sample", 1, i, true);
            trace.flushNow();

            Map<String, Object> firstPage = trace.after(0, 10);
            assertTrue(Boolean.TRUE.equals(firstPage.get("gap")));
            assertEquals(3L, ((Number) firstPage.get("earliestAvailableSequence")).longValue());
            assertEquals(5002L, ((Number) firstPage.get("latestSequence")).longValue());
            assertEquals(5000, ((Number) trace.status().get("eventCount")).intValue());
        }
        assertTrue(Files.size(file) < 4 * 1024 * 1024);
    }

    @Test
    void corruptHistoryIsReportedAndCanBeReplacedByFreshSamples(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("trace-history.json");
        Files.writeString(file, "{broken");
        try (AgentTraceBuffer trace = new AgentTraceBuffer(file)) {
            assertFalse(Boolean.TRUE.equals(trace.status().get("healthy")));
            trace.record("processor.observed", 2, 0, true);
            trace.flushNow();
            assertTrue(Boolean.TRUE.equals(trace.status().get("healthy")));
        }

        try (AgentTraceBuffer recovered = new AgentTraceBuffer(file)) {
            assertEquals(1, ((List<?>) recovered.after(0, 10).get("events")).size());
            assertTrue(Boolean.TRUE.equals(recovered.status().get("healthy")));
        }
    }

    @Test
    void inMemoryModeDoesNotClaimDurability() {
        try (AgentTraceBuffer trace = new AgentTraceBuffer()) {
            trace.record("processor.observed", 1, 0, false);
            assertFalse(Boolean.TRUE.equals(trace.status().get("durable")));
            assertEquals(1, ((List<?>) trace.after(0, 10).get("events")).size());
        }
    }
}
