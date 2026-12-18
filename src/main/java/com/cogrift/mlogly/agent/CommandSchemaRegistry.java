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
    private static final Map<String, Descriptor> DESCRIPTORS = new ConcurrentHashMap<>();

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
        if (descriptor.validatorRevision().length() > 128) {
            throw new IllegalArgumentException("validatorRevision exceeds 128 characters");
        }
        long requiredArguments = descriptor.arguments().stream().filter(Argument::required).count();
        if (descriptor.minArgs() < 0 || descriptor.maxArgs() < descriptor.minArgs()
            || descriptor.maxArgs() > descriptor.arguments().size() || descriptor.arguments().size() > 64
            || requiredArguments > descriptor.minArgs()) {
            throw new IllegalArgumentException("Invalid command argument arity");
        }
        if (descriptor.requiredCapabilities().size() > 32) throw new IllegalArgumentException("Too many capabilities");
        if (descriptor.arguments().stream().map(Argument::name).distinct().count() != descriptor.arguments().size()) {
            throw new IllegalArgumentException("Argument names must be unique");
        }
        for (Argument argument : descriptor.arguments()) validateArgument(argument);
        for (String capability : descriptor.requiredCapabilities()) requireText(capability, "capability");
    }

    private static void validateArgument(Argument argument) {
        if (argument.name() == null || !ARGUMENT_ID.matcher(argument.name()).matches()) {
            throw new IllegalArgumentException("Invalid argument name");
        }
        requireText(argument.type(), "argument type");
        if (argument.required() && argument.defaultValue() != null) {
            throw new IllegalArgumentException("Required argument cannot have a default");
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
        if (argument.description().length() > 256) {
            throw new IllegalArgumentException("Argument description exceeds 256 characters");
        }
        if (argument.enumValues().size() > 256 || argument.enumValues().stream()
            .anyMatch(value -> value == null || value.length() > 256)) {
            throw new IllegalArgumentException("Enum values exceed bounds");
        }
        if (AgentJson.stringify(argument.defaultValue()).length() > 1024) {
            throw new IllegalArgumentException("Argument default value exceeds 1024 JSON characters");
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
                             String schemaRevision, String validatorRevision, Validator validator) {
        public Descriptor {
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
            requiredCapabilities = requiredCapabilities == null ? List.of() : List.copyOf(requiredCapabilities);
            validatorRevision = validatorRevision == null ? "" : validatorRevision;
        }

        public Map<String, Object> toJson() {
            List<Map<String, Object>> args = arguments.stream().map(Argument::toJson).toList();
            return AgentJson.object(
                "commandId", commandId, "source", "active-mod-parser",
                "sourceModId", sourceModId, "syntaxKey", syntaxKey,
                "displayName", displayName, "category", category,
                "minArgs", minArgs, "maxArgs", maxArgs, "arguments", args,
                "requiredCapabilities", requiredCapabilities,
                "schemaAvailable", true, "schemaComplete", true,
                "schemaRevision", schemaRevision, "validatorRevision", validatorRevision,
                "semanticValidatorAvailable", validator != null
            );
        }
    }

    @FunctionalInterface
    public interface Validator {
        List<Diagnostic> validate(String source, ValidationContext context);
    }

    public record Diagnostic(String code, String message, String argument) {}
    public record Validation(boolean validatorAvailable, List<Map<String, Object>> diagnostics) {}
    public record ValidationContext(Integer processorId, String processorKind, boolean privileged) {}
}
