package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class AgentEnvelopeSchemaTest {
    @Test
    void requestSchemaAcceptsValidRequestAndRejectsMissingOrUnexpectedFields() throws Exception {
        Map<String, Object> schema = load("request.schema.json");
        Map<String, Object> valid = AgentJson.object(
            "apiVersion", "1.0", "requestId", "00000000-0000-4000-8000-000000000001",
            "op", "core.getCapabilities", "payload", Map.of(), "meta", AgentJson.object("timeoutMs", 10000));
        assertMatches(valid, schema);

        Map<String, Object> missing = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r1", "payload", Map.of(), "meta", Map.of());
        assertThrows(AssertionError.class, () -> assertMatches(missing, schema));

        Map<String, Object> extra = new java.util.LinkedHashMap<>(valid);
        extra.put("uncontracted", true);
        assertThrows(AssertionError.class, () -> assertMatches(extra, schema));

        Map<String, Object> invalidTimeout = new java.util.LinkedHashMap<>(valid);
        invalidTimeout.put("meta", AgentJson.object("timeoutMs", 30001));
        assertThrows(AssertionError.class, () -> assertMatches(invalidTimeout, schema));
    }

    @Test
    void responseSchemaAcceptsBothSuccessAndErrorEnvelopes() throws Exception {
        Map<String, Object> schema = load("response.schema.json");
        Map<String, Object> success = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r1", "status", "ok",
            "payload", AgentJson.object("ready", true), "error", null, "meta", Map.of());
        Map<String, Object> error = AgentJson.object(
            "apiVersion", "1.0", "requestId", "r2", "status", "error",
            "payload", null,
            "error", AgentJson.object("code", "NOT_FOUND", "message", "Unknown operation", "retryable", false),
            "meta", Map.of());
        assertMatches(success, schema);
        assertMatches(error, schema);
        assertResponseConsistency(success);
        assertResponseConsistency(error);

        Map<String, Object> inconsistent = new java.util.LinkedHashMap<>(success);
        inconsistent.put("status", "error");
        assertThrows(AssertionError.class, () -> assertResponseConsistency(inconsistent));
    }

    @Test
    void websocketBackpressureControlUsesTheStandardErrorEnvelope() throws Exception {
        Map<String, Object> schema = load("response.schema.json");
        Map<String, Object> envelope = AgentBackpressureError.envelope();
        assertMatches(envelope, schema);
        assertResponseConsistency(envelope);
        Map<?, ?> error = (Map<?, ?>) envelope.get("error");
        assertEquals("BACKPRESSURE", error.get("code"));
        assertTrue(Boolean.TRUE.equals(error.get("retryable")));
    }

    @Test
    void eventSchemaRequiresSequenceAndSubscriptionIdentity() throws Exception {
        Map<String, Object> schema = load("event.schema.json");
        Map<String, Object> event = AgentJson.object(
            "apiVersion", "1.0", "event", "debug.trace.gap",
            "payload", AgentJson.object("afterSequence", 4, "latestSequence", 10),
            "sequence", 11, "subscriptionId", "sub-1");
        assertMatches(event, schema);

        Map<String, Object> invalid = new java.util.LinkedHashMap<>(event);
        invalid.remove("subscriptionId");
        assertThrows(AssertionError.class, () -> assertMatches(invalid, schema));

        Map<String, Object> invalidSequence = new java.util.LinkedHashMap<>(event);
        invalidSequence.put("sequence", 0);
        assertThrows(AssertionError.class, () -> assertMatches(invalidSequence, schema));
    }

    private static Map<String, Object> load(String name) throws Exception {
        String path = "/agent-api/v1/" + name;
        try (InputStream input = AgentEnvelopeSchemaTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "missing schema resource " + path);
            return AgentJson.parseObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void assertMatches(Object instance, Map<String, Object> schema) {
        assertTrue(instance instanceof Map<?, ?>, "instance must be an object");
        Map<?, ?> object = (Map<?, ?>) instance;
        Object requiredValue = schema.get("required");
        if (requiredValue instanceof List<?> required) {
            for (Object name : required) assertTrue(object.containsKey(name), "missing required property " + name);
        }

        Object propertiesValue = schema.get("properties");
        assertTrue(propertiesValue instanceof Map<?, ?>);
        Map<?, ?> properties = (Map<?, ?>) propertiesValue;
        if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            for (Object key : object.keySet()) assertTrue(properties.containsKey(key), "unexpected property " + key);
        }

        for (Map.Entry<?, ?> entry : object.entrySet()) {
            Object propertySchemaValue = properties.get(entry.getKey());
            if (propertySchemaValue instanceof Map<?, ?> propertySchema) {
                assertProperty(entry.getValue(), propertySchema, String.valueOf(entry.getKey()));
            }
        }
    }

    private static void assertProperty(Object value, Map<?, ?> schema, String path) {
        Object typeValue = schema.get("type");
        if (typeValue instanceof String type) assertType(value, type, path);
        if (typeValue instanceof List<?> types) {
            assertTrue(types.stream().map(String::valueOf).anyMatch(type -> matchesType(value, type)),
                path + " has an invalid JSON type");
        }
        if (schema.containsKey("const")) assertEquals(schema.get("const"), value, path + " const mismatch");
        if (schema.get("enum") instanceof List<?> values) assertTrue(values.contains(value), path + " enum mismatch");
        if (schema.get("pattern") instanceof String pattern) {
            assertTrue(value instanceof String && Pattern.matches(pattern, (String) value), path + " pattern mismatch");
        }
        if (value instanceof String text) {
            if (schema.get("minLength") instanceof Number min) assertTrue(text.length() >= min.intValue(), path + " too short");
            if (schema.get("maxLength") instanceof Number max) assertTrue(text.length() <= max.intValue(), path + " too long");
        }
        if (value instanceof Number number) {
            if (schema.get("minimum") instanceof Number min) assertTrue(number.doubleValue() >= min.doubleValue(), path + " below minimum");
            if (schema.get("maximum") instanceof Number max) assertTrue(number.doubleValue() <= max.doubleValue(), path + " above maximum");
        }
        if (value instanceof Map<?, ?> nested && schema.get("properties") instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> child = (Map<String, Object>) nested;
            @SuppressWarnings("unchecked")
            Map<String, Object> childSchema = (Map<String, Object>) schema;
            assertMatches(child, childSchema);
        }
    }

    private static void assertType(Object value, String type, String path) {
        assertTrue(matchesType(value, type), path + " must be JSON " + type);
    }

    private static boolean matchesType(Object value, String type) {
        return switch (type) {
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            case "string" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "integer" -> value instanceof Number number && number.doubleValue() == number.longValue();
            case "number" -> value instanceof Number;
            case "null" -> value == null;
            default -> false;
        };
    }

    private static void assertResponseConsistency(Map<String, Object> response) {
        if ("ok".equals(response.get("status"))) {
            assertTrue(response.get("payload") instanceof Map<?, ?>);
            assertNull(response.get("error"));
        } else if ("error".equals(response.get("status"))) {
            assertNull(response.get("payload"));
            assertTrue(response.get("error") instanceof Map<?, ?>);
        } else {
            fail("unknown response status");
        }
    }
}
