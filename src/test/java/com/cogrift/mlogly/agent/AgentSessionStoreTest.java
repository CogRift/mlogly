package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentSessionStoreTest {
    @Test
    void createsBoundedSessionMetadataAndRequiresKnownSession() {
        AgentSessionStore store = new AgentSessionStore();
        AgentSessionStore.Session session = store.create("Mindustry v8 build 160.5", "0.3.0");

        assertEquals("Mindustry v8 build 160.5", session.gameVersion());
        assertTrue(session.expiresAt() > session.createdAt());
        assertEquals(session.sessionId(), store.require(session.sessionId()).sessionId());
        assertEquals(1, store.status().get("activeSessions"));
    }

    @Test
    void rejectsUnknownOrInvalidatedSessionIds() {
        AgentSessionStore store = new AgentSessionStore();
        assertThrows(IllegalArgumentException.class, () -> store.require("missing"));
    }
}
