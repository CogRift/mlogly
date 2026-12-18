package com.cogrift.mlogly.agent;

import com.cogrift.mlogly.GameIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AgentApiV1Test {
    private AgentApiV1 api;

    @BeforeEach
    void setUp() {
        api = new AgentApiV1(
            new GameIdentity(8, 160, 5, "official", "release", "test-commit"),
            new AgentTraceBuffer()
        );
    }

    @Test
    void pingAndCapabilitiesUseVersionedEnvelope() {
        AgentApiV1.Response ping = call("core.ping", Map.of(), Map.of());
        assertEquals(200, ping.httpStatus());
        assertEquals("ok", ping.body().get("status"));
        Map<?, ?> pingPayload = (Map<?, ?>) ping.body().get("payload");
        assertEquals(Boolean.TRUE, pingPayload.get("alive"));

        AgentApiV1.Response capabilities = call("core.getCapabilities", Map.of(), Map.of());
        assertEquals(200, capabilities.httpStatus());
        Map<?, ?> payload = (Map<?, ?>) capabilities.body().get("payload");
        Map<?, ?> namespaces = (Map<?, ?>) payload.get("namespaces");
        assertTrue(((java.util.List<?>) namespaces.get("processors")).contains("processors.list"));
        assertTrue(((java.util.List<?>) namespaces.get("memory")).contains("memory.writeBank"));
        assertTrue(((java.util.List<?>) namespaces.get("schematics")).contains("schematics.inspectBase64"));
        assertTrue(((java.util.List<?>) namespaces.get("schematics")).contains("schematics.importBase64"));
        assertTrue(((java.util.List<?>) namespaces.get("schematics")).contains("schematics.exportBase64"));
        assertTrue(((java.util.List<?>) namespaces.get("build")).contains("build.patchProgram"));
        assertTrue(((java.util.List<?>) namespaces.get("objects")).contains("objects.getSchema"));
        Map<?, ?> patchLimits = (Map<?, ?>) payload.get("limits");
        assertEquals(256, patchLimits.get("maxProgramPatchEdits"));
        assertEquals(SchematicBase64Support.MAX_DECOMPRESSED_BYTES,
            patchLimits.get("maxSchematicDecompressedBytes"));
        Map<?, ?> objectSchemas = (Map<?, ?>) payload.get("objectSchemaRevisions");
        assertTrue(String.valueOf(objectSchemas.get("building")).startsWith("mindustry-160.5"));
        assertTrue(String.valueOf(objectSchemas.get("unit")).startsWith("mindustry-160.5"));
        assertEquals(2, payload.get("modCommandSchemaApiVersion"));
        assertEquals(1, payload.get("effectSchemaVersion"));
        Map<?, ?> limits = (Map<?, ?>) payload.get("limits");
        assertEquals(128 * 128, limits.get("maxSchematicTiles"));
        assertEquals(64, limits.get("maxSchematicExportDimension"));
        assertEquals("Mindustry v8 build 160.5", payload.get("gameVersion"));
    }

    @Test
    void rejectsUnsupportedApiVersionBeforeDispatch() {
        Map<String, Object> request = request("core.ping", Map.of(), Map.of());
        request.put("apiVersion", "2.0");
        AgentApiV1.Response response = api.handle(AgentJson.stringify(request));

        assertEquals(426, response.httpStatus());
        assertEquals("error", response.body().get("status"));
        assertEquals("UNSUPPORTED_API_VERSION", ((Map<?, ?>) response.body().get("error")).get("code"));
    }

    @Test
    void rejectsMutationsWithoutIdempotencyKey() {
        AgentApiV1.Response response = call("processors.pause",
            AgentJson.object("processorId", 42), Map.of());

        assertEquals(400, response.httpStatus());
        assertEquals("MISSING_IDEMPOTENCY_KEY", ((Map<?, ?>) response.body().get("error")).get("code"));
    }

    @Test
    void requiresLiveSessionForDebugOperations() {
        AgentApiV1.Response missing = call("debug.getTrace", Map.of(), Map.of());
        assertEquals(400, missing.httpStatus());
        assertEquals("SESSION_REQUIRED", ((Map<?, ?>) missing.body().get("error")).get("code"));

        AgentApiV1.Response unknown = call("debug.getTrace", Map.of(),
            AgentJson.object("sessionId", "not-a-session"));
        assertEquals(404, unknown.httpStatus());
        assertEquals("SESSION_NOT_FOUND", ((Map<?, ?>) unknown.body().get("error")).get("code"));
    }

    @Test
    void rejectsMalformedSchematicBase64BeforeGameThreadDispatch() {
        AgentApiV1.Response response = call("schematics.inspectBase64",
            AgentJson.object("base64", "not-a-mindustry-schematic"), Map.of());

        assertEquals(400, response.httpStatus());
        assertEquals("INVALID_SCHEMATIC_BASE64",
            ((Map<?, ?>) response.body().get("error")).get("code"));
    }

    @Test
    void requiresBase64PayloadForSchematicImport() {
        AgentApiV1.Response response = call("schematics.importBase64", Map.of(), Map.of());

        assertEquals(400, response.httpStatus());
        assertEquals("INVALID_SCHEMATIC_BASE64",
            ((Map<?, ?>) response.body().get("error")).get("code"));
    }

    @Test
    void rejectsMalformedEnvelopeAndUnknownCoreOperation() {
        assertEquals(400, api.handle("{").httpStatus());
        AgentApiV1.Response response = call("core.unknown", Map.of(), Map.of());
        assertEquals(404, response.httpStatus());
        assertEquals("UNSUPPORTED_OP", ((Map<?, ?>) response.body().get("error")).get("code"));
    }

    private AgentApiV1.Response call(String operation, Map<String, Object> payload, Map<String, Object> meta) {
        return api.handle(AgentJson.stringify(request(operation, payload, meta)));
    }

    private Map<String, Object> request(String operation, Map<String, Object> payload, Map<String, Object> meta) {
        return AgentJson.object(
            "apiVersion", "1.0",
            "requestId", UUID.randomUUID().toString(),
            "op", operation,
            "payload", payload,
            "meta", meta
        );
    }
}
