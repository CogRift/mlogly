package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CommandSchemaRegistryTest {
    private static final String COMMAND = "mlogly_test_schema";

    @AfterEach
    void cleanup() {
        CommandSchemaRegistry.unregister(COMMAND);
    }

    private static CommandSchemaRegistry.Descriptor descriptor(CommandSchemaRegistry.Validator validator) {
        return new CommandSchemaRegistry.Descriptor(
            COMMAND, "test-mod", "mlogly-test", "Test schema command", "test",
            2, 2,
            List.of(
                new CommandSchemaRegistry.Argument("target", "building", true, null,
                    List.of(), null, null, "Target building"),
                new CommandSchemaRegistry.Argument("mode", "enum", false, "safe",
                    List.of("safe", "fast"), null, null, "Execution mode")
            ),
            List.of("logic-processor", "privileged-processor"),
            "test-schema-v1", "test-validator-v1", validator
        );
    }

    @Test
    void registersAndPublishesCompleteTypedDescriptor() {
        CommandSchemaRegistry.register(descriptor(null));
        Map<String, Object> json = CommandSchemaRegistry.describe(COMMAND);

        assertEquals(COMMAND, json.get("commandId"));
        assertEquals("test-mod", json.get("sourceModId"));
        assertEquals("mlogly-test", json.get("syntaxKey"));
        assertEquals(2, json.get("minArgs"));
        assertEquals(List.of("logic-processor", "privileged-processor"), json.get("requiredCapabilities"));
        assertTrue(Boolean.FALSE.equals(json.get("semanticValidatorAvailable")));
        assertTrue(Boolean.TRUE.equals(json.get("schemaComplete")));
        List<?> args = (List<?>) json.get("arguments");
        assertEquals("building", ((Map<?, ?>) args.get(0)).get("type"));
        assertEquals(List.of("safe", "fast"), ((Map<?, ?>) args.get(1)).get("enumValues"));
    }

    @Test
    void rejectsDuplicateRegistrationAndInvalidSchemas() {
        CommandSchemaRegistry.register(descriptor(null));
        assertThrows(IllegalStateException.class, () -> CommandSchemaRegistry.register(descriptor(null)));

        var invalidArity = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_arity", "test-mod", "bad", "Bad", "test",
            3, 3, List.of(), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(invalidArity));

        var invalidEnum = new CommandSchemaRegistry.Argument(
            "mode", "enum", false, null, List.of(), null, null, "");
        var badEnum = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_enum", "test-mod", "bad", "Bad", "test",
            0, 1, List.of(invalidEnum), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badEnum));
    }

    @Test
    void enforcesProcessorCapabilitiesAndSemanticValidator() {
        CommandSchemaRegistry.register(descriptor((source, context) ->
            source.contains("allowed")
                ? List.of()
                : List.of(new CommandSchemaRegistry.Diagnostic(
                    "TEST_SEMANTIC_REJECT", "The command source is not allowed", "target"))));

        var mismatch = CommandSchemaRegistry.validate(COMMAND, "mlogly-test target",
            new CommandSchemaRegistry.ValidationContext(7, "micro-processor", false));
        assertTrue(mismatch.validatorAvailable());
        assertTrue(mismatch.diagnostics().stream()
            .anyMatch(item -> "PROCESSOR_CAPABILITY_MISMATCH".equals(item.get("code"))));

        var rejected = CommandSchemaRegistry.validate(COMMAND, "mlogly-test target",
            new CommandSchemaRegistry.ValidationContext(7, "logic-processor", true));
        assertTrue(rejected.diagnostics().stream()
            .anyMatch(item -> "TEST_SEMANTIC_REJECT".equals(item.get("code"))));

        var accepted = CommandSchemaRegistry.validate(COMMAND, "mlogly-test allowed",
            new CommandSchemaRegistry.ValidationContext(7, "logic-processor", true));
        assertTrue(accepted.diagnostics().isEmpty());
    }

    @Test
    void reportsMissingProcessorContextWhenRequired() {
        CommandSchemaRegistry.register(descriptor(null));
        var validation = CommandSchemaRegistry.validate(COMMAND, "mlogly-test target", null);

        assertFalse(validation.validatorAvailable());
        assertEquals("PROCESSOR_CONTEXT_REQUIRED", validation.diagnostics().get(0).get("code"));
    }
}
