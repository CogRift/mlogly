package com.cogrift.mlogly.agent;

import java.util.Map;
import java.util.UUID;

/** Standard response envelope sent before closing a slow WebSocket client. */
final class AgentBackpressureError {
    private AgentBackpressureError() {}

    static Map<String, Object> envelope() {
        return AgentJson.object(
            "apiVersion", AgentApiV1.API_VERSION,
            "requestId", "server-backpressure-" + UUID.randomUUID(),
            "status", "error",
            "payload", null,
            "error", AgentJson.object(
                "code", "BACKPRESSURE",
                "message", "The WebSocket client is not consuming events quickly enough",
                "retryable", true,
                "details", AgentJson.object("retryAfterMs", 250)
            ),
            "meta", AgentJson.object("providerId", AgentHttpServer.PROVIDER_ID,
                "modVersion", AgentHttpServer.PROVIDER_VERSION)
        );
    }
}
