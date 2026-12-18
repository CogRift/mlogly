package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentOperationStoreTest {
    @Test
    void replaysIdenticalMutationAndPreservesNullValues() {
        AgentOperationStore store = new AgentOperationStore();
        AgentOperationStore.Begin first = store.begin("key-1", "request-1", "memory.writeCell", "fingerprint");
        assertTrue(first.created());
        assertFalse(first.conflict());

        first.operation().complete(AgentJson.object("written", true, "oldValue", null, "newValue", 4));
        AgentOperationStore.Begin replay = store.begin("key-1", "request-2", "memory.writeCell", "fingerprint");

        assertFalse(replay.created());
        assertFalse(replay.conflict());
        assertEquals("COMPLETED", replay.operation().state());
        assertTrue(replay.operation().payload().containsKey("oldValue"));
        assertNull(replay.operation().payload().get("oldValue"));
    }

    @Test
    void rejectsKeyReuseWithDifferentPayloadOrOperation() {
        AgentOperationStore store = new AgentOperationStore();
        store.begin("key-1", "request-1", "processors.pause", "fingerprint-a");

        assertTrue(store.begin("key-1", "request-2", "processors.pause", "fingerprint-b").conflict());
        assertTrue(store.begin("key-2", "request-1", "processors.pause", "fingerprint-a").conflict());
    }

    @Test
    void exposesRunningAndFailedOperationStatus() {
        AgentOperationStore store = new AgentOperationStore();
        AgentOperationStore.Operation operation =
            store.begin("key-1", "request-1", "processors.stop", "fingerprint").operation();

        assertEquals("RUNNING", store.find("request-1").state());
        operation.fail(AgentJson.object("code", "FAILED"));
        assertEquals("FAILED", store.find("key-1").state());
        assertEquals("FAILED", store.find("request-1").status().get("state"));
    }
    @Test
    void ambiguousClientTimeoutCanBeResolvedWithoutReexecutingMutation() {
        AgentOperationStore store = new AgentOperationStore();
        AgentOperationStore.Operation dispatched = store.begin(
            "timeout-key", "request-timeout", "processors.pause", "fingerprint").operation();

        // Simulate the HTTP caller timing out while the game-thread mutation is still running.
        assertEquals("RUNNING", store.find("request-timeout").state());
        AgentOperationStore.Begin retry = store.begin(
            "timeout-key", "request-retry", "processors.pause", "fingerprint");
        assertFalse(retry.created());
        assertSame(dispatched, retry.operation());
        assertEquals("RUNNING", retry.operation().state());

        // The original dispatched operation eventually reports its outcome.
        dispatched.complete(AgentJson.object("paused", true));
        AgentOperationStore.Begin resolved = store.begin(
            "timeout-key", "request-replay", "processors.pause", "fingerprint");
        assertFalse(resolved.created());
        assertEquals("COMPLETED", resolved.operation().state());
        assertEquals(Boolean.TRUE, resolved.operation().payload().get("paused"));
    }

    @Test
    void persistsCompletedMutationAcrossProviderRestart(@TempDir Path directory) {
        Path journal = directory.resolve("operation-journal.json");
        AgentOperationStore first = new AgentOperationStore(journal);
        AgentOperationStore.Operation operation = first.begin(
            "durable-key", "request-before-restart", "memory.writeCell", "same-fingerprint").operation();
        operation.complete(AgentJson.object("written", true, "oldValue", null, "newValue", 19,
            "metadata", AgentJson.object("bank", 2)));

        AgentOperationStore restarted = new AgentOperationStore(journal);
        AgentOperationStore.Operation restored = restarted.find("durable-key");
        assertNotNull(restored);
        assertEquals("COMPLETED", restored.state());
        assertEquals(19, ((Number) restored.payload().get("newValue")).intValue());
        assertTrue(restored.payload().containsKey("oldValue"));
        assertNull(restored.payload().get("oldValue"));
        assertEquals(2L, ((Number) ((Map<?, ?>) restored.payload().get("metadata")).get("bank")).longValue());

        AgentOperationStore.Begin replay = restarted.begin(
            "durable-key", "new-request-id", "memory.writeCell", "same-fingerprint");
        assertFalse(replay.created());
        assertFalse(replay.conflict());
        assertEquals("COMPLETED", replay.operation().state());
        assertEquals(Boolean.TRUE, restarted.status().get("durable"));
    }

    @Test
    void recoversRunningMutationAsAbortedAndNeverReplaysIt(@TempDir Path directory) {
        Path journal = directory.resolve("operation-journal.json");
        AgentOperationStore first = new AgentOperationStore(journal);
        first.begin("pending-key", "request-pending", "processors.pause", "fingerprint");

        AgentOperationStore restarted = new AgentOperationStore(journal);
        AgentOperationStore.Operation restored = restarted.find("pending-key");
        assertNotNull(restored);
        assertEquals("ABORTED", restored.state());
        assertEquals("PROVIDER_RESTARTED", restored.error().get("code"));

        AgentOperationStore.Begin replay = restarted.begin(
            "pending-key", "retry-request", "processors.pause", "fingerprint");
        assertFalse(replay.created());
        assertEquals("ABORTED", replay.operation().state());
        assertEquals("ABORTED", restarted.find("request-pending").state());
    }

    @Test
    void refusesNewMutationWhenTheBoundedJournalIsFull(@TempDir Path directory) {
        AgentOperationStore store = new AgentOperationStore(directory.resolve("operation-journal.json"));
        for (int i = 0; i < 1024; i++) {
            store.begin("key-" + i, "request-" + i, "processors.pause", "fingerprint-" + i);
        }
        assertThrows(IllegalStateException.class,
            () -> store.begin("overflow", "request-overflow", "processors.pause", "fingerprint-overflow"));
        assertEquals(1024, store.status().get("activeOperations"));
    }

    @Test
    void persistsFailedOutcomeAndRejectsCorruptJournal(@TempDir Path directory) throws IOException {
        Path journal = directory.resolve("operation-journal.json");
        AgentOperationStore first = new AgentOperationStore(journal);
        first.begin("failed-key", "request-failed", "processors.stop", "fingerprint")
            .operation().fail(AgentJson.object("code", "FAILED", "retryable", false));
        AgentOperationStore restarted = new AgentOperationStore(journal);
        assertEquals("FAILED", restarted.find("failed-key").state());
        assertEquals("FAILED", restarted.find("failed-key").error().get("code"));

        Path corrupt = directory.resolve("corrupt.json");
        Files.writeString(corrupt, "{not-json");
        assertThrows(IllegalStateException.class, () -> new AgentOperationStore(corrupt));
    }

}
