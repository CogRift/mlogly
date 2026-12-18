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
            1, 2,
            List.of(
                new CommandSchemaRegistry.Argument("target", "building", true, null,
                    List.of(), null, null, "Target building"),
                new CommandSchemaRegistry.Argument("mode", "enum", false, "safe",
                    List.of("safe", "fast"), null, null, "Execution mode")
            ),
            List.of("logic-processor", "privileged-processor"),
            "test-schema-v1", "test-validator-v1", "void",
            new CommandSchemaRegistry.EffectMetadata(
                List.of("idempotentWrite"), "afterCommit", "safe",
                new CommandSchemaRegistry.CostModel("test-cost-v1", 2, "estimated")),
            validator
        );
    }

    @Test
    void registersAndPublishesCompleteTypedDescriptor() {
        CommandSchemaRegistry.register(descriptor(null));
        Map<String, Object> json = CommandSchemaRegistry.describe(COMMAND);

        assertEquals(COMMAND, json.get("commandId"));
        assertEquals("test-mod", json.get("sourceModId"));
        assertEquals("mlogly-test", json.get("syntaxKey"));
        assertEquals(1, json.get("minArgs"));
        assertEquals(List.of("logic-processor", "privileged-processor"), json.get("requiredCapabilities"));
        assertTrue(Boolean.FALSE.equals(json.get("semanticValidatorAvailable")));
        assertTrue(Boolean.TRUE.equals(json.get("schemaComplete")));
        assertTrue(Boolean.TRUE.equals(json.get("effectMetadataAvailable")));
        assertEquals(List.of("idempotentWrite"), json.get("effectClasses"));
        assertEquals("afterCommit", json.get("safePointAfter"));
        assertEquals("safe", json.get("replayPolicy"));
        Map<?, ?> cost = (Map<?, ?>) json.get("costModel");
        assertEquals(2, cost.get("instructionEstimate"));
        assertEquals("test-cost-v1", cost.get("modelRevision"));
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
    void rejectsUnknownArgumentTypesInvalidDefaultsAndIncompleteEffectMetadata() {
        var unknownType = new CommandSchemaRegistry.Argument(
            "target", "guess", true, null, List.of(), null, null, "");
        var badType = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_type", "test-mod", "bad", "Bad", "test",
            1, 1, List.of(unknownType), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badType));

        var invalidDefault = new CommandSchemaRegistry.Argument(
            "mode", "enum", false, "turbo", List.of("safe", "fast"), null, null, "");
        var badDefault = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_default", "test-mod", "bad", "Bad", "test",
            0, 1, List.of(invalidDefault), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badDefault));

        var unknownEffects = new CommandSchemaRegistry.EffectMetadata(
            List.of("unclassified"), "unknown", "unknown", CommandSchemaRegistry.CostModel.unknown());
        var badEffects = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_effects", "test-mod", "bad", "Bad", "test",
            0, 0, List.of(), List.of(), "v1", "", unknownEffects, null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badEffects));

        var badCost = new CommandSchemaRegistry.EffectMetadata(
            List.of("pure"), "always", "safe",
            new CommandSchemaRegistry.CostModel("test-cost-v1", -1, "estimated"));
        var negativeCost = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_cost", "test-mod", "bad", "Bad", "test",
            0, 0, List.of(), List.of(), "v1", "", badCost, null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(negativeCost));

        var invalidOutput = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_output", "test-mod", "bad-output", "Bad output", "test",
            0, 0, List.of(), List.of(), "v1", "", "random-pointer",
            CommandSchemaRegistry.EffectMetadata.unknown(), null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(invalidOutput));

        var invalidNumericBounds = new CommandSchemaRegistry.Argument(
            "count", "integer", false, null, List.of(), 1.5, 5.0, "");
        var badBounds = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_integer_bounds", "test-mod", "bad-bounds", "Bad bounds", "test",
            0, 1, List.of(invalidNumericBounds), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badBounds));

        var enumOnString = new CommandSchemaRegistry.Argument(
            "label", "string", false, null, List.of("a", "b"), null, null, "");
        var badEnumPlacement = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_enum_placement", "test-mod", "bad-enum-placement", "Bad enum", "test",
            0, 1, List.of(enumOnString), List.of(), "v1", "", null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(badEnumPlacement));
    }

    @Test
    void legacyRegistrationRemainsCompatibleButDoesNotInventEffectFacts() {
        var legacy = new CommandSchemaRegistry.Descriptor(
            "mlogly_legacy_schema", "legacy-mod", "legacy", "Legacy", "test",
            0, 0, List.of(), List.of(), "legacy-v1", "", null);
        CommandSchemaRegistry.register(legacy);
        Map<String, Object> json = CommandSchemaRegistry.describe("mlogly_legacy_schema");
        assertEquals("unknown", json.get("outputType"));
        assertEquals(Boolean.FALSE, json.get("effectMetadataAvailable"));
        assertEquals(List.of(), json.get("effectClasses"));
        CommandSchemaRegistry.unregister("mlogly_legacy_schema");
    }

    @Test
    void normalizesCompositeEffectsUsingTheVersionedJoinAlgebra() {
        var effects = new CommandSchemaRegistry.EffectMetadata(
            List.of("pure", "readOnly", "idempotentWrite", "nonIdempotentWrite", "blocking", "throws"),
            "afterCommit", "unsafe", CommandSchemaRegistry.CostModel.unknown());
        var descriptor = new CommandSchemaRegistry.Descriptor(
            "mlogly_effect_join", "test-mod", "effect-join", "Effect join", "test",
            0, 0, List.of(), List.of(), "v1", "", effects, null);

        CommandSchemaRegistry.register(descriptor);
        assertEquals(List.of("nonIdempotentWrite", "blocking", "throws"),
            CommandSchemaRegistry.describe("mlogly_effect_join").get("effectClasses"));
        CommandSchemaRegistry.unregister("mlogly_effect_join");

        var unsafeReplayClaim = new CommandSchemaRegistry.EffectMetadata(
            List.of("nonIdempotentWrite"), "afterCommit", "safe",
            CommandSchemaRegistry.CostModel.unknown());
        var invalid = new CommandSchemaRegistry.Descriptor(
            "mlogly_bad_replay", "test-mod", "bad-replay", "Bad replay", "test",
            0, 0, List.of(), List.of(), "v1", "", unsafeReplayClaim, null);
        assertThrows(IllegalArgumentException.class, () -> CommandSchemaRegistry.register(invalid));
    }

    @Test
    void validatesParsedArgumentFieldsEnumsRangesAndDynamicExpressionCompleteness() {
        CommandSchemaRegistry.register(descriptor(null));
        var valid = CommandSchemaRegistry.validateArguments(COMMAND, new TypedStatement("core", "safe"));
        assertTrue(valid.complete());
        assertTrue(valid.diagnostics().isEmpty());

        var invalidEnum = CommandSchemaRegistry.validateArguments(
            COMMAND, new TypedStatement("core", "turbo"));
        assertFalse(invalidEnum.diagnostics().isEmpty());

        var missingField = CommandSchemaRegistry.validateArguments(
            COMMAND, new MissingTypedStatement());
        assertFalse(missingField.complete());
        assertFalse(missingField.diagnostics().isEmpty());
        CommandSchemaRegistry.unregister(COMMAND);

        var numeric = new CommandSchemaRegistry.Descriptor(
            "mlogly_numeric", "test-mod", "numeric", "Numeric", "test",
            1, 1, List.of(new CommandSchemaRegistry.Argument(
                "amount", "number", true, null, List.of(), 1.0, 10.0, "")),
            List.of(), "numeric-v1", "", "void",
            CommandSchemaRegistry.EffectMetadata.unknown(), null);
        CommandSchemaRegistry.register(numeric);
        var outOfRange = CommandSchemaRegistry.validateArguments(
            "mlogly_numeric", new NumericStatement("11"));
        assertTrue(outOfRange.diagnostics().stream().anyMatch(d -> "VALUE_OUT_OF_RANGE".equals(d.get("code"))));

        var dynamic = CommandSchemaRegistry.validateArguments(
            "mlogly_numeric", new NumericStatement("sensor1+1"));
        assertFalse(dynamic.complete());
        assertTrue(dynamic.diagnostics().isEmpty());
        CommandSchemaRegistry.unregister("mlogly_numeric");
    }

    public static final class TypedStatement {
        public String target;
        public String mode;
        TypedStatement(String target, String mode) { this.target = target; this.mode = mode; }
    }

    public static final class MissingTypedStatement {
        public String other = "value";
    }

    public static final class NumericStatement {
        public String amount;
        NumericStatement(String amount) { this.amount = amount; }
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
