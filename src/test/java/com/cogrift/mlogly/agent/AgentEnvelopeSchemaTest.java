package com.cogrift.mlogly.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AgentEnvelopeSchemaTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonSchemaFactory FACTORY =
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);

    @Test
    void requestSchemaValidatesDraft202012RequiredTypesPatternsAndBounds() throws Exception {
        JsonSchema schema = load("request.schema.json");
        Map<String, Object> valid = AgentJson.object(
            "apiVersion", "1.0", "requestId", "00000000-0000-4000-8000-000000000001",
            "op", "core.getCapabilities", "payload", Map.of(), "meta", AgentJson.object("timeoutMs", 10000));
        assertValid(schema, valid);

        Map<String, Object> missing = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r1", "payload", Map.of(), "meta", Map.of());
        assertInvalid(schema, missing);

        Map<String, Object> extra = new java.util.LinkedHashMap<>(valid);
        extra.put("uncontracted", true);
        assertInvalid(schema, extra);

        Map<String, Object> invalidTimeout = new java.util.LinkedHashMap<>(valid);
        invalidTimeout.put("meta", AgentJson.object("timeoutMs", 30001));
        assertInvalid(schema, invalidTimeout);

        Map<String, Object> invalidOperation = new java.util.LinkedHashMap<>(valid);
        invalidOperation.put("op", "Core.getCapabilities");
        assertInvalid(schema, invalidOperation);
    }

    @Test
    void responseSchemaEnforcesSuccessAndErrorDiscriminatedUnion() throws Exception {
        JsonSchema schema = load("response.schema.json");
        Map<String, Object> success = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r1", "status", "ok",
            "payload", AgentJson.object("ready", true), "error", null, "meta", Map.of());
        Map<String, Object> error = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r2", "status", "error",
            "payload", null,
            "error", AgentJson.object("code", "NOT_FOUND", "message", "Unknown operation", "retryable", false),
            "meta", Map.of());
        assertValid(schema, success);
        assertValid(schema, error);

        Map<String, Object> inconsistentSuccess = new java.util.LinkedHashMap<>(success);
        inconsistentSuccess.put("status", "error");
        assertInvalid(schema, inconsistentSuccess);

        Map<String, Object> incompleteError = new java.util.LinkedHashMap<>(error);
        incompleteError.put("error", AgentJson.object("code", "BROKEN", "message", "Missing retryable"));
        assertInvalid(schema, incompleteError);
    }

    @Test
    void websocketBackpressureControlUsesTheStandardErrorEnvelope() throws Exception {
        JsonSchema schema = load("response.schema.json");
        Map<String, Object> envelope = AgentBackpressureError.envelope();
        assertValid(schema, envelope);
        Map<?, ?> error = (Map<?, ?>) envelope.get("error");
        assertEquals("BACKPRESSURE", error.get("code"));
        assertTrue(Boolean.TRUE.equals(error.get("retryable")));
    }

    @Test
    void eventSchemaRequiresMonotonicSequenceAndSubscriptionIdentity() throws Exception {
        JsonSchema schema = load("event.schema.json");
        Map<String, Object> event = AgentJson.object(
            "apiVersion", "1.0", "event", "debug.trace.gap",
            "payload", AgentJson.object("afterSequence", 4, "latestSequence", 10),
            "sequence", 11, "subscriptionId", "sub-1");
        assertValid(schema, event);

        Map<String, Object> missingIdentity = new java.util.LinkedHashMap<>(event);
        missingIdentity.remove("subscriptionId");
        assertInvalid(schema, missingIdentity);

        Map<String, Object> invalidSequence = new java.util.LinkedHashMap<>(event);
        invalidSequence.put("sequence", 0);
        assertInvalid(schema, invalidSequence);

        Map<String, Object> invalidEventName = new java.util.LinkedHashMap<>(event);
        invalidEventName.put("event", "Debug.trace");
        assertInvalid(schema, invalidEventName);
    }

    private static JsonSchema load(String name) throws Exception {
        String path = "/agent-api/v1/" + name;
        try (InputStream input = AgentEnvelopeSchemaTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "missing schema resource " + path);
            return FACTORY.getSchema(input);
        }
    }

    private static void assertValid(JsonSchema schema, Object instance) throws Exception {
        JsonNode node = MAPPER.readTree(AgentJson.stringify(instance));
        Set<ValidationMessage> errors = schema.validate(node);
        assertTrue(errors.isEmpty(), () -> "Expected schema-valid instance; errors: " + errors);
    }

    private static void assertInvalid(JsonSchema schema, Object instance) throws Exception {
        JsonNode node = MAPPER.readTree(AgentJson.stringify(instance));
        Set<ValidationMessage> errors = schema.validate(node);
        assertFalse(errors.isEmpty(), "Expected schema validation to reject the instance");
    }
}
