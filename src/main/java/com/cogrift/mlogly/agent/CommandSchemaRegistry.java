package com.cogrift.mlogly.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Typed metadata extension point for commands registered in LAssembler.customParsers. */
public final class CommandSchemaRegistry {
    private static final Pattern COMMAND_ID = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern ARGUMENT_ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final java.util.Set<String> ARGUMENT_TYPES = java.util.Set.of(
        "enum", "number", "integer", "boolean", "string", "expression", "expression-or-symbol", "symbol",
        "building", "unit", "building-type", "unit-type", "item-type", "liquid-type", "team", "processor",
        "memory-cell", "memory-bank", "senseable", "target", "op", "comp", "native"
    );
    private static final java.util.Set<String> EFFECT_CLASSES = java.util.Set.of(
        "pure", "readOnly", "idempotentWrite", "nonIdempotentWrite", "blocking", "throws"
    );
    private static final java.util.Set<String> SAFE_POINTS = java.util.Set.of(
        "always", "afterCommit", "never", "conditional", "unknown"
    );
    private static final java.util.Set<String> REPLAY_POLICIES = java.util.Set.of(
        "safe", "unsafe", "requiresCheckpoint", "unknown"
    );
    private static final java.util.Set<String> OUTPUT_TYPES = java.util.Set.of(
        "void", "number", "integer", "boolean", "string", "object", "building", "unit", "native", "unknown"
    );
    private static final Map<String, Descriptor> DESCRIPTORS = new ConcurrentHashMap<>();
    public static final int API_VERSION = 2;
    public static final int EFFECT_SCHEMA_VERSION = 1;

    private CommandSchemaRegistry() {}

    public static void register(Descriptor descriptor) {
        validateDescriptor(Objects.requireNonNull(descriptor, "descriptor"));
        if (DESCRIPTORS.putIfAbsent(descriptor.commandId(), descriptor) != null) {
            throw new IllegalStateException("Command schema already registered: " + descriptor.commandId());
        }
    }

    public static void replace(Descriptor descriptor) {
        validateDescriptor(Objects.requireNonNull(descriptor, "descriptor"));
        DESCRIPTORS.put(descriptor.commandId(), descriptor);
    }

    public static void unregister(String commandId) { DESCRIPTORS.remove(commandId); }
    public static Descriptor find(String commandId) { return DESCRIPTORS.get(commandId); }

    private static void validateDescriptor(Descriptor descriptor) {
        if (descriptor.commandId() == null || !COMMAND_ID.matcher(descriptor.commandId()).matches()) {
            throw new IllegalArgumentException("Invalid commandId");
        }
        requireText(descriptor.sourceModId(), "sourceModId");
        requireText(descriptor.syntaxKey(), "syntaxKey");
        requireText(descriptor.displayName(), "displayName");
        requireText(descriptor.category(), "category");
        requireText(descriptor.schemaRevision(), "schemaRevision");
        if (!OUTPUT_TYPES.contains(descriptor.outputType())) {
            throw new IllegalArgumentException("Unsupported output type: " + descriptor.outputType());
        }
        if (descriptor.validatorRevision().length() > 128) {
            throw new IllegalArgumentException("validatorRevision exceeds 128 characters");
        }
        long requiredArguments = descriptor.arguments().stream().filter(Argument::required).count();
        boolean optionalSeen = false;
        for (Argument argument : descriptor.arguments()) {
            if (!argument.required()) optionalSeen = true;
            else if (optionalSeen) throw new IllegalArgumentException("Required arguments must precede optional arguments");
        }
        if (descriptor.minArgs() < 0 || descriptor.maxArgs() < descriptor.minArgs()
            || descriptor.maxArgs() != descriptor.arguments().size() || descriptor.arguments().size() > 64
            || requiredArguments != descriptor.minArgs()) {
            throw new IllegalArgumentException("Invalid command argument arity");
        }
        if (descriptor.requiredCapabilities().size() > 32) throw new IllegalArgumentException("Too many capabilities");
        if (descriptor.arguments().stream().map(Argument::name).distinct().count() != descriptor.arguments().size()) {
            throw new IllegalArgumentException("Argument names must be unique");
        }
        for (Argument argument : descriptor.arguments()) validateArgument(argument);
        for (String capability : descriptor.requiredCapabilities()) requireText(capability, "capability");
        validateEffects(descriptor.effectMetadata());
    }

    private static void validateArgument(Argument argument) {
        if (argument.name() == null || !ARGUMENT_ID.matcher(argument.name()).matches()) {
            throw new IllegalArgumentException("Invalid argument name");
        }
        requireText(argument.type(), "argument type");
        if (!ARGUMENT_TYPES.contains(argument.type())) {
            throw new IllegalArgumentException("Unsupported argument type: " + argument.type());
        }
        if (argument.required() && argument.defaultValue() != null) {
            throw new IllegalArgumentException("Required argument cannot have a default");
        }
        if ((argument.minValue() != null || argument.maxValue() != null)
            && !("number".equals(argument.type()) || "integer".equals(argument.type()))) {
            throw new IllegalArgumentException("Numeric bounds require number or integer argument type");
        }
        if (argument.minValue() != null && !Double.isFinite(argument.minValue())) {
            throw new IllegalArgumentException("minValue must be finite");
        }
        if (argument.maxValue() != null && !Double.isFinite(argument.maxValue())) {
            throw new IllegalArgumentException("maxValue must be finite");
        }
        if (argument.minValue() != null && argument.maxValue() != null
            && argument.minValue() > argument.maxValue()) throw new IllegalArgumentException("minValue exceeds maxValue");
        if ("enum".equals(argument.type()) && argument.enumValues().isEmpty()) {
            throw new IllegalArgumentException("Enum arguments must declare allowed values");
        }
        if (!"enum".equals(argument.type()) && !argument.enumValues().isEmpty()) {
            throw new IllegalArgumentException("Only enum arguments may declare enumValues");
        }
        if ("integer".equals(argument.type())
            && ((argument.minValue() != null && argument.minValue() != Math.rint(argument.minValue()))
                || (argument.maxValue() != null && argument.maxValue() != Math.rint(argument.maxValue())))) {
            throw new IllegalArgumentException("Integer argument bounds must be integers");
        }
        if (argument.description().length() > 256) {
            throw new IllegalArgumentException("Argument description exceeds 256 characters");
        }
        if (argument.enumValues().size() > 256 || argument.enumValues().stream()
            .anyMatch(value -> value == null || value.length() > 256)
            || argument.enumValues().stream().distinct().count() != argument.enumValues().size()) {
            throw new IllegalArgumentException("Enum values exceed bounds or contain duplicates");
        }
        validateDefault(argument);
        if (AgentJson.stringify(argument.defaultValue()).length() > 1024) {
            throw new IllegalArgumentException("Argument default value exceeds 1024 JSON characters");
        }
    }

    public static ArgumentValidation validateArguments(String commandId, Object statement) {
        Descriptor descriptor = DESCRIPTORS.get(commandId);
        if (descriptor == null || statement == null) {
            return new ArgumentValidation(false, List.of(AgentJson.object(
                "code", "ARGUMENT_SCHEMA_UNAVAILABLE", "message", "No registered descriptor or parsed statement")));
        }

        List<Map<String, Object>> diagnostics = new ArrayList<>();
        boolean complete = true;
        for (int i = 0; i < descriptor.arguments().size(); i++) {
            Argument argument = descriptor.arguments().get(i);
            final int argumentIndex = i;
            java.lang.reflect.Field field;
            try {
                field = statement.getClass().getField(argument.name());
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    throw new NoSuchFieldException("static fields are not argument values");
                }
            } catch (ReflectiveOperationException failure) {
                complete = false;
                diagnostics.add(AgentJson.object(
                    "code", "ARGUMENT_FIELD_MISSING", "argIndex", i,
                    "argument", argument.name(), "expectedType", argument.type(),
                    "message", "The parsed statement does not expose this public argument field"));
                continue;
            }

            Object value;
            try {
                value = field.get(statement);
            } catch (IllegalAccessException failure) {
                complete = false;
                diagnostics.add(AgentJson.object(
                    "code", "ARGUMENT_FIELD_UNREADABLE", "argIndex", i,
                    "argument", argument.name(), "message", "The parsed argument field is not readable"));
                continue;
            }

            if (value == null) {
                if (argument.required()) {
                    diagnostics.add(AgentJson.object(
                        "code", "REQUIRED_ARGUMENT_MISSING", "argIndex", i,
                        "argument", argument.name(), "expectedType", argument.type()));
                }
                continue;
            }

            String valueText = value instanceof Enum<?> enumValue ? enumValue.name() : String.valueOf(value);
            String actualType = value.getClass().getSimpleName();
            boolean matches = switch (argument.type()) {
                case "enum" -> (value instanceof Enum<?> || value instanceof String)
                    && argument.enumValues().contains(valueText);
                case "boolean" -> value instanceof Boolean
                    || (value instanceof String text && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")));
                case "number", "integer" -> validateNumericValue(argument, value, diagnostics, i, actualType);
                case "string", "expression", "expression-or-symbol", "symbol" -> value instanceof String;
                default -> value instanceof String || value instanceof Number || value instanceof Enum<?>;
            };

            if (!matches && diagnostics.stream().noneMatch(d -> Integer.valueOf(argumentIndex).equals(d.get("argIndex")))) {
                diagnostics.add(AgentJson.object(
                    "code", "ARGUMENT_TYPE_MISMATCH", "argIndex", i,
                    "argument", argument.name(), "expectedType", argument.type(),
                    "actualType", actualType));
            }
            if (argument.type().equals("number") || argument.type().equals("integer")) {
                if (value instanceof String text && !isNumericLiteral(text)) complete = false;
            }
        }
        return new ArgumentValidation(complete, List.copyOf(diagnostics));
    }

    private static boolean validateNumericValue(Argument argument, Object value,
                                                List<Map<String, Object>> diagnostics,
                                                int index, String actualType) {
        Double numeric = null;
        if (value instanceof Number number) numeric = number.doubleValue();
        else if (value instanceof String text && isNumericLiteral(text)) numeric = Double.parseDouble(text);
        else if (value instanceof String) return true; // expression: semantic validator owns evaluation
        if (numeric == null || !Double.isFinite(numeric)) return false;
        if ("integer".equals(argument.type()) && numeric != Math.rint(numeric)) {
            diagnostics.add(AgentJson.object("code", "INTEGER_REQUIRED", "argIndex", index,
                "argument", argument.name(), "actualType", actualType));
            return false;
        }
        if ((argument.minValue() != null && numeric < argument.minValue())
            || (argument.maxValue() != null && numeric > argument.maxValue())) {
            diagnostics.add(AgentJson.object("code", "VALUE_OUT_OF_RANGE", "argIndex", index,
                "argument", argument.name(), "value", numeric,
                "minValue", argument.minValue(), "maxValue", argument.maxValue()));
            return false;
        }
        return true;
    }

    private static boolean isNumericLiteral(String value) {
        try {
            return Double.isFinite(Double.parseDouble(value));
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static void validateDefault(Argument argument) {
        Object value = argument.defaultValue();
        if (value == null) return;
        boolean valid = switch (argument.type()) {
            case "enum" -> value instanceof String text && argument.enumValues().contains(text);
            case "number" -> value instanceof Number number && Double.isFinite(number.doubleValue());
            case "integer" -> value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() == number.longValue();
            case "boolean" -> value instanceof Boolean;
            case "string", "expression", "expression-or-symbol", "symbol" -> value instanceof String;
            default -> value instanceof String;
        };
        if (!valid) throw new IllegalArgumentException("Default value does not match argument type: " + argument.name());
        if (value instanceof Number number) {
            if (argument.minValue() != null && number.doubleValue() < argument.minValue()) {
                throw new IllegalArgumentException("Default value is below minValue: " + argument.name());
            }
            if (argument.maxValue() != null && number.doubleValue() > argument.maxValue()) {
                throw new IllegalArgumentException("Default value is above maxValue: " + argument.name());
            }
        }
    }

    private static List<String> normalizeEffects(List<String> supplied) {
        if (supplied == null || supplied.isEmpty()) return List.of();
        if (supplied.stream().distinct().count() != supplied.size()) return List.copyOf(supplied);
        java.util.Set<String> values = new java.util.LinkedHashSet<>(supplied);
        if (values.stream().anyMatch(value -> !EFFECT_CLASSES.contains(value))) return List.copyOf(supplied);
        String stateEffect = values.contains("nonIdempotentWrite") ? "nonIdempotentWrite"
            : values.contains("idempotentWrite") ? "idempotentWrite"
            : values.contains("readOnly") ? "readOnly"
            : values.contains("pure") ? "pure" : null;
        List<String> normalized = new ArrayList<>();
        boolean hasModifier = values.contains("blocking") || values.contains("throws");
        if (stateEffect != null && !("pure".equals(stateEffect) && hasModifier)) normalized.add(stateEffect);
        if (values.contains("blocking")) normalized.add("blocking");
        if (values.contains("throws")) normalized.add("throws");
        return List.copyOf(normalized);
    }

    private static void validateEffects(EffectMetadata effects) {
        if (effects == null) throw new IllegalArgumentException("effectMetadata is required");
        if (effects.effectClasses().size() > EFFECT_CLASSES.size()
            || effects.effectClasses().stream().anyMatch(value -> !EFFECT_CLASSES.contains(value))
            || effects.effectClasses().stream().distinct().count() != effects.effectClasses().size()) {
            throw new IllegalArgumentException("Unsupported or duplicate effect class");
        }
        if (!SAFE_POINTS.contains(effects.safePointAfter())) {
            throw new IllegalArgumentException("Unsupported safePointAfter value");
        }
        if (!REPLAY_POLICIES.contains(effects.replayPolicy())) {
            throw new IllegalArgumentException("Unsupported replayPolicy value");
        }
        boolean effectsKnown = !effects.effectClasses().isEmpty();
        if (effects.effectClasses().contains("nonIdempotentWrite") && "safe".equals(effects.replayPolicy())) {
            throw new IllegalArgumentException("nonIdempotentWrite cannot claim replayPolicy=safe");
        }
        if (effectsKnown && ("unknown".equals(effects.safePointAfter()) || "unknown".equals(effects.replayPolicy()))) {
            throw new IllegalArgumentException("Known effects require explicit safe-point and replay metadata");
        }
        if (!effectsKnown && (!"unknown".equals(effects.safePointAfter()) || !"unknown".equals(effects.replayPolicy()))) {
            throw new IllegalArgumentException("Unknown effects must not claim safe-point or replay metadata");
        }
        CostModel cost = effects.costModel();
        if (cost == null) throw new IllegalArgumentException("costModel is required");
        if (cost.instructionEstimate() == null) {
            if (!cost.modelRevision().isEmpty() || !"unknown".equals(cost.estimateKind())) {
                throw new IllegalArgumentException("Unknown cost model must not claim a revision or estimate kind");
            }
        } else {
            requireText(cost.modelRevision(), "cost model revision");
            if (cost.instructionEstimate() < 0 || cost.instructionEstimate() > 1_000_000) {
                throw new IllegalArgumentException("instructionEstimate is outside the permitted range");
            }
            if (!java.util.Set.of("exact", "estimated", "lowerBound", "upperBound").contains(cost.estimateKind())) {
                throw new IllegalArgumentException("Unsupported cost estimate kind");
            }
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 128) {
            throw new IllegalArgumentException(field + " must contain 1..128 characters");
        }
    }

    public static Map<String, Object> describe(String commandId) {
        Descriptor descriptor = find(commandId);
        return descriptor == null ? null : descriptor.toJson();
    }

    public static Validation validate(String commandId, String source, ValidationContext context) {
        Descriptor descriptor = find(commandId);
        if (descriptor == null) return new Validation(false, List.of());
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        if (context == null) context = new ValidationContext(null, "unbound", false);

        if (!descriptor.requiredCapabilities().isEmpty()) {
            if (context.processorId() == null) {
                diagnostics.add(diagnostic("PROCESSOR_CONTEXT_REQUIRED",
                    "An active processor is required for this command", null));
            } else {
                for (String required : descriptor.requiredCapabilities()) {
                    if (!supports(required, context)) diagnostics.add(diagnostic(
                        "PROCESSOR_CAPABILITY_MISMATCH",
                        "Processor does not satisfy capability: " + required, required));
                }
            }
        }

        boolean validatorAvailable = descriptor.validator() != null;
        if (validatorAvailable) {
            try {
                List<Diagnostic> result = descriptor.validator().validate(source, context);
                if (result != null) {
                    for (Diagnostic item : result) {
                        diagnostics.add(diagnostic(item.code(), item.message(), item.argument()));
                    }
                }
            } catch (RuntimeException failure) {
                String message = failure.getMessage();
                diagnostics.add(diagnostic("SEMANTIC_VALIDATOR_FAILED",
                    message == null ? failure.getClass().getSimpleName() : message, null));
            }
        }
        return new Validation(validatorAvailable, List.copyOf(diagnostics));
    }

    private static boolean supports(String capability, ValidationContext context) {
        return switch (capability) {
            case "logic-processor" -> context.processorKind() != null
                && context.processorKind().endsWith("processor");
            case "micro-processor", "hyper-processor", "world-processor" ->
                capability.equals(context.processorKind());
            case "privileged-processor" -> context.privileged();
            case "non-privileged-processor" -> !context.privileged();
            default -> false;
        };
    }

    private static Map<String, Object> diagnostic(String code, String message, String argument) {
        Map<String, Object> result = AgentJson.object("code", code, "message", message);
        if (argument != null) result.put("argument", argument);
        return result;
    }

    public record Argument(String name, String type, boolean required, Object defaultValue,
                           List<String> enumValues, Double minValue, Double maxValue, String description) {
        public Argument {
            enumValues = enumValues == null ? List.of() : List.copyOf(enumValues);
            description = description == null ? "" : description;
        }

        private Map<String, Object> toJson() {
            return AgentJson.object("name", name, "type", type, "required", required,
                "defaultValue", defaultValue, "enumValues", enumValues,
                "minValue", minValue, "maxValue", maxValue, "description", description);
        }
    }

    public record Descriptor(String commandId, String sourceModId, String syntaxKey,
                             String displayName, String category, int minArgs, int maxArgs,
                             List<Argument> arguments, List<String> requiredCapabilities,
                             String schemaRevision, String validatorRevision, String outputType,
                             EffectMetadata effectMetadata, Validator validator) {
        /** Source-compatible constructor for v2 registrations that did not declare an output type. */
        public Descriptor(String commandId, String sourceModId, String syntaxKey,
                          String displayName, String category, int minArgs, int maxArgs,
                          List<Argument> arguments, List<String> requiredCapabilities,
                          String schemaRevision, String validatorRevision,
                          EffectMetadata effectMetadata, Validator validator) {
            this(commandId, sourceModId, syntaxKey, displayName, category, minArgs, maxArgs,
                arguments, requiredCapabilities, schemaRevision, validatorRevision, "unknown", effectMetadata, validator);
        }

        /** Source-compatible constructor for v1 registrations; effect/cost facts remain explicitly unknown. */
        public Descriptor(String commandId, String sourceModId, String syntaxKey,
                          String displayName, String category, int minArgs, int maxArgs,
                          List<Argument> arguments, List<String> requiredCapabilities,
                          String schemaRevision, String validatorRevision, Validator validator) {
            this(commandId, sourceModId, syntaxKey, displayName, category, minArgs, maxArgs,
                arguments, requiredCapabilities, schemaRevision, validatorRevision, "unknown", EffectMetadata.unknown(), validator);
        }

        public Descriptor {
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
            requiredCapabilities = requiredCapabilities == null ? List.of() : List.copyOf(requiredCapabilities);
            validatorRevision = validatorRevision == null ? "" : validatorRevision;
            outputType = outputType == null ? "unknown" : outputType;
            effectMetadata = effectMetadata == null ? EffectMetadata.unknown() : effectMetadata;
        }

        public Map<String, Object> toJson() {
            List<Map<String, Object>> args = arguments.stream().map(Argument::toJson).toList();
            boolean effectMetadataAvailable = !effectMetadata.effectClasses().isEmpty();
            CostModel cost = effectMetadata.costModel();
            return AgentJson.object(
                "commandId", commandId, "source", "active-mod-parser",
                "sourceModId", sourceModId, "syntaxKey", syntaxKey,
                "displayName", displayName, "category", category,
                "minArgs", minArgs, "maxArgs", maxArgs, "arguments", args,
                "requiredCapabilities", requiredCapabilities, "outputType", outputType,
                "schemaAvailable", true, "schemaComplete", true,
                "schemaRevision", schemaRevision, "validatorRevision", validatorRevision,
                "semanticValidatorAvailable", validator != null,
                "effectSchemaVersion", EFFECT_SCHEMA_VERSION,
                "effectMetadataAvailable", effectMetadataAvailable,
                "effectClasses", effectMetadata.effectClasses(),
                "safePointAfter", effectMetadata.safePointAfter(),
                "replayPolicy", effectMetadata.replayPolicy(),
                "costModel", AgentJson.object(
                    "available", cost.instructionEstimate() != null,
                    "modelRevision", cost.modelRevision(),
                    "instructionEstimate", cost.instructionEstimate(),
                    "estimateKind", cost.estimateKind()
                )
            );
        }
    }

    public record EffectMetadata(List<String> effectClasses, String safePointAfter,
                                 String replayPolicy, CostModel costModel) {
        public EffectMetadata {
            effectClasses = normalizeEffects(effectClasses);
            safePointAfter = safePointAfter == null ? "unknown" : safePointAfter;
            replayPolicy = replayPolicy == null ? "unknown" : replayPolicy;
            costModel = costModel == null ? CostModel.unknown() : costModel;
        }

        public static EffectMetadata unknown() {
            return new EffectMetadata(List.of(), "unknown", "unknown", CostModel.unknown());
        }
    }

    public record CostModel(String modelRevision, Integer instructionEstimate, String estimateKind) {
        public CostModel {
            modelRevision = modelRevision == null ? "" : modelRevision;
            estimateKind = estimateKind == null ? "unknown" : estimateKind;
        }

        public static CostModel unknown() {
            return new CostModel("", null, "unknown");
        }
    }

    @FunctionalInterface
    public interface Validator {
        List<Diagnostic> validate(String source, ValidationContext context);
    }

    public record Diagnostic(String code, String message, String argument) {}
    public record ArgumentValidation(boolean complete, List<Map<String, Object>> diagnostics) {}

    public record Validation(boolean validatorAvailable, List<Map<String, Object>> diagnostics) {}
    public record ValidationContext(Integer processorId, String processorKind, boolean privileged) {}
}
