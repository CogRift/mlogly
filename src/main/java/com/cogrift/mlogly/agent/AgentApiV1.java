package com.cogrift.mlogly.agent;

import arc.Core;
import arc.files.Fi;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.logic.LAssembler;
import mindustry.logic.LCategory;
import mindustry.logic.LExecutor;
import mindustry.logic.LStatement;
import mindustry.logic.LStatements;
import mindustry.logic.LVar;
import mindustry.game.Schematic;
import mindustry.game.Schematics;
import mindustry.world.blocks.logic.LogicBlock;
import mindustry.world.blocks.logic.MemoryBlock;

import com.cogrift.mlogly.GameIdentity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Provisional Agent API v1 candidate for the pinned Mindustry target.
 * World access is always marshalled onto the Mindustry application thread.
 */
public final class AgentApiV1 {
    public static final String API_VERSION = "1.0";
    public static final String API_PATH = "/api/v1/agent";
    private static final int MAX_CODE_CHARS = 100_000;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_TRACE_PAGE_SIZE = 1000;
    private static final int MAX_TIMEOUT_MS = 30_000;
    private static final int MAX_SCHEMATIC_EXPORT_DIMENSION = Vars.maxSchematicSize;
    private Schematics schematicCodec;

    private final GameIdentity game;
    private final AgentTraceBuffer trace;
    private final AgentOperationStore operations;
    private final AgentSessionStore sessions;
    private final String webSocketUrl;
    // All reads/writes happen on the Mindustry application thread.
    private final Set<Integer> stoppedProcessors = new HashSet<>();
    private volatile String commandSchemaHash = "unavailable";

    public AgentApiV1(GameIdentity game, AgentTraceBuffer trace) {
        this(game, trace, new AgentSessionStore(), null, null);
    }

    public AgentApiV1(GameIdentity game, AgentTraceBuffer trace, AgentSessionStore sessions, String webSocketUrl) {
        this(game, trace, sessions, webSocketUrl, null);
    }

    public AgentApiV1(GameIdentity game, AgentTraceBuffer trace, AgentSessionStore sessions,
                      String webSocketUrl, Path operationJournalFile) {
        this.game = game;
        this.trace = trace;
        this.sessions = sessions;
        this.webSocketUrl = webSocketUrl;
        this.operations = new AgentOperationStore(operationJournalFile);
    }

    public Response handle(String body) {
        String requestId = "";
        Map<String, Object> meta = Map.of();
        try {
            Map<String, Object> request = AgentJson.parseObject(body);
            requestId = text(request.get("requestId"), "requestId");
            if (requestId.length() > 128) throw new ApiException("INVALID_REQUEST", "requestId is too long", 400, false);

            String apiVersion = text(request.get("apiVersion"), "apiVersion");
            if (!apiVersion.equals(API_VERSION)) {
                throw new ApiException("UNSUPPORTED_API_VERSION", "Supported API version is 1.0", 426, false);
            }

            String operation = text(request.get("op"), "op");
            if (!operation.matches("[a-z][A-Za-z0-9]*\\.[a-zA-Z][A-Za-z0-9]*")) {
                throw new ApiException("INVALID_OPERATION", "Operation must be namespace-qualified", 400, false);
            }

            Map<String, Object> payload = mapOrEmpty(request.get("payload"));
            meta = mapOrEmpty(request.get("meta"));
            int timeoutMs = boundedInt(meta.get("timeoutMs"), 5000, 100, MAX_TIMEOUT_MS, "meta.timeoutMs");

            if (operation.equals("core.ping")) {
                return ok(requestId, AgentJson.object(
                    "alive", true,
                    "providerId", AgentHttpServer.PROVIDER_ID,
                    "gameVersion", game.displayVersion()
                ));
            }
            if (operation.equals("core.getCapabilities")) {
                return ok(requestId, capabilities());
            }
            if (operation.equals("core.getVersion")) {
                return ok(requestId, version());
            }
            if (operation.equals("core.getOperationStatus")) {
                return operationStatus(requestId, payload);
            }

            if (!supportedOperation(operation)) {
                throw new ApiException("UNSUPPORTED_OP", "Unknown operation: " + operation, 404, false);
            }

            if (operation.equals("schematics.inspectBase64") || operation.equals("schematics.importBase64")) {
                validateSchematicBase64(payload);
            }

            validateSession(operation, meta);

            boolean mutation = isMutation(operation, payload);
            AgentOperationStore.Operation operationRecord = null;
            if (mutation) {
                String idempotencyKey = optionalText(meta.get("idempotencyKey"));
                if (idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
                    throw new ApiException("MISSING_IDEMPOTENCY_KEY",
                        "meta.idempotencyKey is mandatory for every mutation", 400, false);
                }

                String fingerprint = sha256(operation + "\n" + AgentJson.stringify(payload));
                AgentOperationStore.Begin begin;
                try {
                    begin = operations.begin(idempotencyKey, requestId, operation, fingerprint);
                } catch (IllegalStateException unavailable) {
                    throw new ApiException("IDEMPOTENCY_JOURNAL_UNAVAILABLE",
                        "The mutation was not dispatched because its idempotency reservation could not be persisted",
                        503, true, AgentJson.object("reason", safeMessage(unavailable)));
                }
                if (begin.conflict()) {
                    throw new ApiException("IDEMPOTENCY_CONFLICT",
                        "The idempotency key is already associated with a different operation or payload", 409, false);
                }
                operationRecord = begin.operation();
                if (!begin.created()) {
                    return replay(requestId, operationRecord);
                }
            }

            CompletableFuture<Object> future = dispatchOnGameThread(operation, payload, timeoutMs, operationRecord);
            try {
                Object result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
                return ok(requestId, mapOrEmpty(result));
            } catch (TimeoutException timeout) {
                if (operationRecord != null) {
                    return partial(requestId, AgentJson.object(
                        "operationId", operationRecord.operationId(),
                        "idempotencyKey", operationRecord.idempotencyKey(),
                        "state", operationRecord.state()
                    ), errorValue("TIMEOUT", "The operation is still running; query core.getOperationStatus before retrying",
                        true, AgentJson.object("operationId", operationRecord.operationId())));
                }
                throw new ApiException("TIMEOUT", "The game-thread operation exceeded timeoutMs", 408, true);
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof ApiException api) throw api;
                throw new ApiException("INTERNAL_ERROR", safeMessage(cause), 500, false);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ApiException("INTERRUPTED", "The request thread was interrupted", 503, true);
            }
        } catch (ApiException failure) {
            return error(requestId, failure);
        } catch (IllegalArgumentException malformed) {
            return error(requestId, new ApiException("INVALID_REQUEST", malformed.getMessage(), 400, false));
        } catch (Throwable failure) {
            return error(requestId, new ApiException("INTERNAL_ERROR", safeMessage(failure), 500, false));
        }
    }

    private void validateSession(String operation, Map<String, Object> meta) {
        String sessionId = optionalText(meta.get("sessionId"));
        boolean sessionRequired = operation.startsWith("debug.") && !operation.equals("debug.createSession");
        if (sessionId.isBlank()) {
            if (sessionRequired) {
                throw new ApiException("SESSION_REQUIRED", "meta.sessionId is required for debug operations", 400, false);
            }
            return;
        }

        try {
            sessions.require(sessionId);
        } catch (IllegalArgumentException invalid) {
            throw new ApiException("SESSION_NOT_FOUND", "The debug session is unknown or expired", 404, false);
        }
    }

    private CompletableFuture<Object> dispatchOnGameThread(String operation, Map<String, Object> payload,
                                                            int timeoutMs,
                                                            AgentOperationStore.Operation operationRecord) {
        CompletableFuture<Object> future = new CompletableFuture<>();
        if (Core.app == null) {
            ApiException unavailable = new ApiException("GAME_THREAD_UNAVAILABLE",
                "Mindustry application thread is not available", 503, true);
            completeFailure(operationRecord, unavailable);
            future.completeExceptionally(unavailable);
            return future;
        }

        try {
            Core.app.post(() -> {
                try {
                    Map<String, Object> result = dispatchGameOperation(operation, payload);
                    if (operationRecord != null) operationRecord.complete(result);
                    future.complete(result);
                } catch (Throwable failure) {
                    ApiException api = failure instanceof ApiException known
                        ? known : new ApiException("INTERNAL_ERROR", safeMessage(failure), 500, false);
                    completeFailure(operationRecord, api);
                    future.completeExceptionally(api);
                }
            });
        } catch (Throwable failure) {
            ApiException unavailable = new ApiException("GAME_THREAD_UNAVAILABLE", safeMessage(failure), 503, true);
            completeFailure(operationRecord, unavailable);
            future.completeExceptionally(unavailable);
        }
        return future;
    }

    private static void completeFailure(AgentOperationStore.Operation operation, ApiException failure) {
        if (operation == null) return;
        operation.fail(errorValue(failure.code, failure.getMessage(), failure.retryable, failure.details));
    }

    private Map<String, Object> dispatchGameOperation(String operation, Map<String, Object> payload) {
        return switch (operation) {
            case "processors.list" -> listProcessors(payload);
            case "processors.getState" -> processorState(requireProcessor(payload));
            case "processors.getCapabilities" -> processorCapabilities(requireProcessor(payload));
            case "processors.getTopology" -> processorTopology(requireProcessor(payload));
            case "processors.getVars" -> processorVariables(requireProcessor(payload));
            case "processors.setVar" -> setProcessorVariable(payload);
            case "processors.pause" -> controlProcessor(payload, "pause");
            case "processors.resume" -> controlProcessor(payload, "resume");
            case "processors.stop" -> controlProcessor(payload, "stop");
            case "processors.restart" -> controlProcessor(payload, "restart");
            case "commands.listCommands" -> listCommands();
            case "commands.getCommandArgs" -> commandArguments(payload);
            case "commands.validateCommand" -> validateCommand(payload);
            case "memory.readCell" -> readMemory(payload, 64);
            case "memory.writeCell" -> writeMemory(payload, 64);
            case "memory.readBank" -> readMemory(payload, 512);
            case "memory.writeBank" -> writeMemory(payload, 512);
            case "objects.getState" -> objectState(payload);
            case "objects.getSchema" -> objectSchema(payload);
            case "objects.setState" -> setObjectState(payload);
            case "debug.createSession" -> createDebugSession();
            case "debug.getState" -> debugState(payload);
            case "debug.getTrace" -> getTrace(payload);
            case "build.buildBlock" -> buildBlock(payload);
            case "build.patchProgram" -> patchProgram(payload);
            case "schematics.inspectBase64" -> inspectSchematicBase64(payload);
            case "schematics.importBase64" -> importSchematicBase64(payload);
            case "schematics.exportBase64" -> exportSchematicBase64(payload);
            default -> throw new ApiException("UNSUPPORTED_OP", "Unknown operation: " + operation, 404, false);
        };
    }

    private Map<String, Object> capabilities() {
        Map<String, Object> namespaces = new LinkedHashMap<>();
        namespaces.put("core", List.of("core.ping", "core.getCapabilities", "core.getVersion", "core.getOperationStatus"));
        namespaces.put("processors", List.of("processors.list", "processors.getState", "processors.getCapabilities",
            "processors.getTopology", "processors.getVars", "processors.setVar", "processors.pause",
            "processors.resume", "processors.restart", "processors.stop"));
        namespaces.put("commands", List.of("commands.listCommands", "commands.getCommandArgs", "commands.validateCommand"));
        namespaces.put("memory", List.of("memory.readCell", "memory.writeCell", "memory.readBank", "memory.writeBank"));
        namespaces.put("objects", List.of("objects.getState", "objects.getSchema", "objects.setState"));
        namespaces.put("debug", List.of("debug.createSession", "debug.getState", "debug.getTrace",
            "debug.subscribeTrace", "debug.subscribeState", "debug.unsubscribeTrace", "debug.unsubscribeState"));
        namespaces.put("build", List.of("build.buildBlock", "build.patchProgram"));
        namespaces.put("schematics", List.of("schematics.inspectBase64", "schematics.importBase64", "schematics.exportBase64"));

        refreshCommandSchemaHash();
        return AgentJson.object(
            "supportedVersions", List.of(API_VERSION),
            "namespaces", namespaces,
            "objectSchemaRevisions", ObjectPropertyCatalog.revisions(),
            "modCommandSchemaApiVersion", CommandSchemaRegistry.API_VERSION,
            "effectSchemaVersion", CommandSchemaRegistry.EFFECT_SCHEMA_VERSION,
            "transports", webSocketUrl == null ? List.of("http-json") : List.of("http-json", "websocket"),
            "limits", AgentJson.object(
                "maxRequestBytes", 1_048_576,
                "maxCodeChars", MAX_CODE_CHARS,
                "maxProgramPatchEdits", ProgramPatchEngine.MAX_EDITS,
                "maxProgramLines", ProgramPatchEngine.MAX_LINES,
                "maxSchematicBase64Chars", SchematicBase64Support.MAX_BASE64_CHARS,
                "maxSchematicDecompressedBytes", SchematicBase64Support.MAX_DECOMPRESSED_BYTES,
                "maxSchematicTiles", SchematicBase64Support.MAX_TILES,
                "maxSchematicImportDimension", SchematicBase64Support.MAX_DIMENSION,
                "maxSchematicExportDimension", MAX_SCHEMATIC_EXPORT_DIMENSION,
                "maxProcessorPageSize", MAX_PAGE_SIZE,
                "maxTraceEvents", MAX_TRACE_PAGE_SIZE,
                "maxWebSocketConnections", 16,
                "maxSubscriptionsPerConnection", 16,
                "maxTimeoutMs", MAX_TIMEOUT_MS,
                "idempotencyTtlMs", 300_000
            ),
            "processorKinds", List.of("micro-processor", "logic-processor", "hyper-processor", "world-processor"),
            "memoryCapacities", AgentJson.object("cell", 64, "bank", 512),
            "debugSessions", sessions.status(),
            "operationJournal", operations.status(),
            "traceHistory", trace.status(),
            "runtimeClock", AgentJson.object(
                "symbol", "@second",
                "kind", "simulation",
                "granularity", "game-tick",
                "pausesWithSimulation", true
            ),
            "gameVersion", game.displayVersion(),
            "modVersion", AgentHttpServer.PROVIDER_VERSION,
            "providerId", AgentHttpServer.PROVIDER_ID,
            "schemaRevision", commandSchemaRevision(),
            "events", AgentJson.object(
                "supported", webSocketUrl != null,
                "transport", webSocketUrl == null ? "http-polling" : "websocket",
                "websocketEndpoint", webSocketUrl,
                "eventTypes", List.of("debug.trace", "debug.state", "debug.trace.gap", "debug.sessionExpired"),
                "webSocketOperations", List.of("debug.subscribeTrace", "debug.subscribeState",
                    "debug.unsubscribeTrace", "debug.unsubscribeState"),
                "traceMode", "sampled-application-update",
                "detail", "Mindustry v160.5 does not expose a per-instruction observer through the public processor API"
            )
        );
    }

    private Map<String, Object> version() {
        return AgentJson.object(
            "providerId", AgentHttpServer.PROVIDER_ID,
            "providerVersion", AgentHttpServer.PROVIDER_VERSION,
            "apiVersion", API_VERSION,
            "game", AgentJson.object(
                "name", "Mindustry",
                "version", game.displayVersion(),
                "versionNumber", game.versionNumber(),
                "build", game.build(),
                "revision", game.revision(),
                "buildType", game.buildType(),
                "buildModifier", game.buildModifier(),
                "commitHash", game.commitHash()
            ),
            "schemaRevision", commandSchemaRevision(),
            "objectSchemaRevisions", ObjectPropertyCatalog.revisions(),
            "operationJournal", operations.status(),
            "traceHistory", trace.status()
        );
    }

    private Response operationStatus(String requestId, Map<String, Object> payload) {
        String id = optionalText(payload.get("operationId"));
        if (id.isBlank()) id = optionalText(payload.get("idempotencyKey"));
        if (id.isBlank()) throw new ApiException("INVALID_ARGUMENT", "operationId or idempotencyKey is required", 400, false);
        AgentOperationStore.Operation operation = operations.find(id);
        if (operation == null) throw new ApiException("OPERATION_NOT_FOUND", "No retained operation matches that identity", 404, false);
        return ok(requestId, AgentJson.object("operation", operation.status()));
    }

    private Response replay(String requestId, AgentOperationStore.Operation operation) {
        String state = operation.state();
        if ("RUNNING".equals(state)) {
            return partial(requestId, AgentJson.object(
                "operationId", operation.operationId(),
                "idempotencyKey", operation.idempotencyKey(),
                "state", state
            ), errorValue("OPERATION_IN_PROGRESS", "The original mutation is still running", true,
                AgentJson.object("operationId", operation.operationId())));
        }
        if ("FAILED".equals(state) || "ABORTED".equals(state)) {
            Map<String, Object> previousError = operation.error();
            if ("ABORTED".equals(state)) {
                previousError = previousError == null ? AgentJson.object(
                    "code", "PROVIDER_RESTARTED",
                    "message", "The operation outcome is unknown after provider restart; it will not be re-executed.",
                    "retryable", false) : previousError;
            }
            return new Response(409, envelope(requestId, "error", null, previousError,
                AgentJson.object("idempotencyReplay", true)));
        }
        return new Response(200, envelope(requestId, "ok", operation.payload(), null,
            AgentJson.object("idempotencyReplay", true)));
    }

    private Map<String, Object> listProcessors(Map<String, Object> payload) {
        int offset = boundedInt(payload.get("offset"), 0, 0, 1_000_000, "offset");
        int limit = boundedInt(payload.get("limit"), 100, 1, MAX_PAGE_SIZE, "limit");
        List<LogicBlock.LogicBuild> all = processors();
        List<Map<String, Object>> selected = new ArrayList<>();
        for (int i = offset; i < Math.min(all.size(), offset + limit); i++) {
            selected.add(processorSummary(all.get(i)));
        }
        return AgentJson.object(
            "processors", selected,
            "total", all.size(),
            "offset", offset,
            "limit", limit,
            "hasMore", offset + selected.size() < all.size()
        );
    }

    private List<LogicBlock.LogicBuild> processors() {
        List<LogicBlock.LogicBuild> result = new ArrayList<>();
        if (Groups.build != null) {
            Groups.build.each(building -> {
                if (building instanceof LogicBlock.LogicBuild processor && processor.isValid()) {
                    result.add(processor);
                }
            });
        }
        result.sort(Comparator.comparingInt(processor -> processor.id));
        Set<Integer> activeIds = new HashSet<>();
        for (LogicBlock.LogicBuild processor : result) activeIds.add(processor.id);
        stoppedProcessors.retainAll(activeIds);
        return result;
    }

    private LogicBlock.LogicBuild requireProcessor(Map<String, Object> payload) {
        int id = requiredInt(payload.get("processorId"), "processorId");
        for (LogicBlock.LogicBuild processor : processors()) {
            if (processor.id == id) return processor;
        }
        throw new ApiException("PROCESSOR_NOT_FOUND", "No valid logic processor has that ID", 404, false);
    }

    private Map<String, Object> processorSummary(LogicBlock.LogicBuild processor) {
        return AgentJson.object(
            "processorId", processor.id,
            "blockName", processor.block.name,
            "x", processor.tileX(),
            "y", processor.tileY(),
            "teamId", processor.team.id,
            "privileged", processor.block.privileged,
            "enabled", processor.enabled,
            "instructionsPerTick", processor.ipt,
            "instructionCount", instructionCount(processor),
            "programRevision", sha256(processor.code),
            "linkCount", processor.links.size
        );
    }

    private Map<String, Object> processorState(LogicBlock.LogicBuild processor) {
        int programCounter = processor.executor == null || processor.executor.counter == null
            ? -1 : (int) Math.floor(processor.executor.counter.numval);
        return AgentJson.object(
            "processorId", processor.id,
            "blockName", processor.block.name,
            "x", processor.tileX(),
            "y", processor.tileY(),
            "teamId", processor.team.id,
            "privileged", processor.block.privileged,
            "enabled", processor.enabled,
            "status", stoppedProcessors.contains(processor.id) ? "stopped" :
                !processor.enabled ? "paused" : processor.executor.initialized() ? "running" : "empty",
            "programCounter", programCounter,
            "instructionCount", instructionCount(processor),
            "instructionsPerTick", processor.ipt,
            "maxInstructions", LExecutor.maxInstructions,
            "accumulator", processor.accumulator,
            "initialized", processor.executor.initialized(),
            "variableCount", processor.executor.vars.length,
            "linkCount", processor.links.size,
            "programRevision", sha256(processor.code)
        );
    }

    private Map<String, Object> processorCapabilities(LogicBlock.LogicBuild processor) {
        LogicBlock logicBlock = (LogicBlock) processor.block;
        return AgentJson.object(
            "processorId", processor.id,
            "blockName", logicBlock.name,
            "processorKind", processorKind(logicBlock),
            "privileged", logicBlock.privileged,
            "accessible", logicBlock.accessible(),
            "instructionsPerTick", processor.ipt,
            "maxInstructionsPerTick", logicBlock.maxInstructionsPerTick,
            "maxInstructionScale", logicBlock.maxInstructionScale,
            "maxInstructions", LExecutor.maxInstructions,
            "linkRange", logicBlock.range,
            "supportsMemoryCell", true,
            "supportsMemoryBank", true,
            "supportsProgramUpload", true,
            "programRevision", sha256(processor.code)
        );
    }

    private Map<String, Object> processorTopology(LogicBlock.LogicBuild processor) {
        List<Map<String, Object>> links = new ArrayList<>();
        for (LogicBlock.LogicLink link : processor.links) {
            Building target = link.lastBuild;
            boolean valid = link.valid && target != null && processor.validLink(target);
            Map<String, Object> descriptor = AgentJson.object(
                "name", link.name,
                "valid", valid,
                "tileX", link.x,
                "tileY", link.y
            );
            if (valid) {
                descriptor.put("buildingId", target.id);
                descriptor.put("blockName", target.block.name);
                descriptor.put("teamId", target.team.id);
            }
            links.add(descriptor);
        }
        return AgentJson.object(
            "processorId", processor.id,
            "links", links,
            "linkCount", links.size(),
            "programRevision", sha256(processor.code)
        );
    }

    private static String processorKind(LogicBlock block) {
        String name = block.name == null ? "" : block.name;
        if (name.contains("micro")) return "micro-processor";
        if (name.contains("hyper")) return "hyper-processor";
        if (name.contains("world")) return "world-processor";
        return "logic-processor";
    }

    private static int instructionCount(LogicBlock.LogicBuild processor) {
        return processor.executor == null || processor.executor.instructions == null
            ? 0 : processor.executor.instructions.length;
    }

    private Map<String, Object> processorVariables(LogicBlock.LogicBuild processor) {
        List<Map<String, Object>> variables = new ArrayList<>();
        for (LVar variable : processor.executor.vars) {
            if (variable == null) continue;
            variables.add(AgentJson.object(
                "name", variable.name,
                "constant", variable.constant,
                "writable", !variable.constant && !variable.name.startsWith("@"),
                "type", variable.isobj ? "object" : "number",
                "value", variable.isobj ? objectDescriptor(variable.objval) : variable.numval
            ));
        }
        return AgentJson.object("processorId", processor.id, "variables", variables);
    }

    private Map<String, Object> setProcessorVariable(Map<String, Object> payload) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        String name = requiredText(payload.get("name"), "name");
        if (name.startsWith("@")) throw new ApiException("READ_ONLY_SYMBOL", "Built-in processor symbols are read-only through setVar", 403, false);
        LVar variable = processor.executor.optionalVar(name);
        if (variable == null) throw new ApiException("VARIABLE_NOT_FOUND", "The processor has no variable with that name", 404, false);
        if (variable.constant) throw new ApiException("READ_ONLY_SYMBOL", "The selected variable is constant", 403, false);

        Object oldValue = variable.isobj ? objectDescriptor(variable.objval) : variable.numval;
        Object newValue = payload.get("value");
        if (newValue instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) throw new ApiException("INVALID_ARGUMENT", "value must be finite", 400, false);
            variable.setnum(number.doubleValue());
        } else if (newValue instanceof Boolean bool) {
            variable.setbool(bool);
        } else if (newValue instanceof String || newValue == null) {
            variable.setobj(newValue);
        } else {
            throw new ApiException("UNSUPPORTED_VALUE_TYPE", "setVar accepts only number, string, boolean or null", 400, false);
        }
        return AgentJson.object(
            "processorId", processor.id,
            "name", name,
            "oldValue", oldValue,
            "newValue", variable.isobj ? objectDescriptor(variable.objval) : variable.numval,
            "programRevision", sha256(processor.code)
        );
    }

    private Map<String, Object> controlProcessor(Map<String, Object> payload, String action) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        boolean previous = processor.enabled;
        switch (action) {
            case "pause" -> {
                stoppedProcessors.remove(processor.id);
                processor.enabled = false;
            }
            case "stop" -> {
                stoppedProcessors.add(processor.id);
                processor.enabled = false;
                if (processor.executor.counter != null) processor.executor.counter.setnum(0);
            }
            case "resume" -> {
                stoppedProcessors.remove(processor.id);
                processor.enabled = true;
            }
            case "restart" -> {
                stoppedProcessors.remove(processor.id);
                if (processor.executor.counter != null) processor.executor.counter.setnum(0);
                processor.executor.stop = false;
                processor.enabled = true;
            }
            default -> throw new IllegalStateException("Unknown processor action " + action);
        }
        return AgentJson.object(
            "processorId", processor.id,
            "action", action,
            "previousEnabled", previous,
            "enabled", processor.enabled,
            "programCounter", processor.executor.counter == null ? -1 : (int) Math.floor(processor.executor.counter.numval)
        );
    }

    private Map<String, Object> listCommands() {
        List<Map<String, Object>> commands = discoverCommands();
        commandSchemaHash = sha256(AgentJson.stringify(commands));
        return AgentJson.object("commands", commands, "total", commands.size(), "schemaHash", commandSchemaHash,
            "schemaRevision", commandSchemaRevision());
    }

    private Map<String, Object> commandArguments(Map<String, Object> payload) {
        String commandId = requiredText(payload.get("commandId"), "commandId").toLowerCase(Locale.ROOT);
        for (Map<String, Object> descriptor : discoverCommands()) {
            if (commandId.equals(descriptor.get("commandId"))) {
                return AgentJson.object("command", descriptor);
            }
        }
        throw new ApiException("COMMAND_NOT_FOUND", "The active game/mod command registry has no such command", 404, false);
    }

    private List<Map<String, Object>> discoverCommands() {
        Map<String, Map<String, Object>> discovered = new LinkedHashMap<>();
        for (Class<?> type : LStatements.class.getDeclaredClasses()) {
            if (!LStatement.class.isAssignableFrom(type) || Modifier.isAbstract(type.getModifiers())) continue;
            try {
                Constructor<?> constructor = type.getDeclaredConstructor();
                constructor.setAccessible(true);
                LStatement statement = (LStatement) constructor.newInstance();
                StringBuilder serialized = new StringBuilder();
                statement.write(serialized);
                String syntax = serialized.toString().trim();
                String commandId = firstToken(syntax);
                if (commandId.isBlank()) commandId = statement.statementKey().toLowerCase(Locale.ROOT);
                discovered.putIfAbsent(commandId, statementDescriptor(commandId, type, statement));
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // A UI-only statement may not have a serializable default state.
            }
        }

        for (String commandId : LAssembler.customParsers.keys()) {
            Map<String, Object> registeredSchema = CommandSchemaRegistry.describe(commandId);
            if (registeredSchema != null) {
                discovered.putIfAbsent(commandId, registeredSchema);
            } else {
                discovered.putIfAbsent(commandId, AgentJson.object(
                    "commandId", commandId,
                    "source", "active-mod-parser",
                    "schemaAvailable", false,
                    "schemaComplete", false,
                    "arguments", List.of(),
                    "schemaNote", "The parser owner has not registered a typed schema with CommandSchemaRegistry"
                ));
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(discovered.values());
        result.sort(Comparator.comparing(value -> String.valueOf(value.get("commandId"))));
        return result;
    }

    private Map<String, Object> statementDescriptor(String commandId, Class<?> type, LStatement statement) {
        List<Map<String, Object>> arguments = new ArrayList<>();
        for (Field field : type.getFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers) || field.isSynthetic()) continue;
            try {
                Object value = field.get(statement);
                arguments.add(argumentDescriptor(field, value));
            } catch (IllegalAccessException ignored) {
                // Public fields normally remain accessible; omit fields that are not.
            }
        }

        LCategory category = statement.category();
        return AgentJson.object(
            "commandId", commandId,
            "source", "mindustry-v160.5",
            "sourceClass", type.getName(),
            "displayName", statement.name(),
            "category", category == null ? "unknown" : category.name,
            "privileged", statement.privileged(),
            "nonPrivileged", statement.nonPrivileged(),
            "schemaAvailable", true,
            "arguments", arguments
        );
    }

    private Map<String, Object> argumentDescriptor(Field field, Object defaultValue) {
        Class<?> type = field.getType();
        if (type.isEnum()) {
            List<String> values = new ArrayList<>();
            for (Object value : type.getEnumConstants()) values.add(((Enum<?>) value).name());
            return AgentJson.object(
                "name", field.getName(),
                "type", "enum",
                "enumValues", values,
                "defaultValue", defaultValue == null ? null : ((Enum<?>) defaultValue).name()
            );
        }
        String argumentType = type == String.class ? "expression-or-symbol" :
            type == boolean.class || type == Boolean.class ? "boolean" :
            type == int.class || type == Integer.class ? "integer" :
            type == float.class || type == Float.class || type == double.class || type == Double.class ? "number" :
            "native";
        Object jsonDefault = defaultValue == null || defaultValue instanceof String
            || defaultValue instanceof Number || defaultValue instanceof Boolean
            ? defaultValue : String.valueOf(defaultValue);
        return AgentJson.object(
            "name", field.getName(),
            "type", argumentType,
            "defaultValue", jsonDefault
        );
    }

    private Map<String, Object> validateCommand(Map<String, Object> payload) {
        String code = optionalText(payload.get("code"));
        if (code.isBlank()) code = requiredText(payload.get("command"), "command");
        if (code.length() > MAX_CODE_CHARS) throw new ApiException("CODE_TOO_LARGE", "MLOG source exceeds maxCodeChars", 413, false);

        boolean privileged = false;
        LogicBlock.LogicBuild processorContext = null;
        if (payload.get("processorId") != null) {
            processorContext = requireProcessor(payload);
            privileged = processorContext.block.privileged;
        }

        Map<String, Object> validation = validateCode(code, privileged);
        String commandId = firstToken(code);
        Map<String, Object> command = null;
        for (Map<String, Object> candidate : discoverCommands()) {
            if (commandId.equals(candidate.get("commandId"))) {
                command = candidate;
                break;
            }
        }
        validation.put("commandId", commandId);
        validation.put("command", command);
        validation.put("effectClass", "unclassified");
        validation.put("effectClasses", List.of("unclassified"));
        validation.put("effectSchemaVersion", CommandSchemaRegistry.EFFECT_SCHEMA_VERSION);
        validation.put("effectMetadataAvailable", false);
        validation.put("safePointAfter", "unknown");
        validation.put("replayPolicy", "unknown");
        validation.put("costModel", AgentJson.object(
            "available", false, "scope", "whole-program", "instructionCount", validation.get("instructionCount")));
        validation.put("estimatedCost", validation.get("instructionCount"));
        validation.put("estimatedCostScope", "whole-program");
        List<String> requiredCapabilities = privileged ? List.of("privileged-processor") : List.of("logic-processor");
        validation.put("requiredCapabilities", requiredCapabilities);
        if (command != null && "active-mod-parser".equals(command.get("source"))) {
            boolean schemaAvailable = Boolean.TRUE.equals(command.get("schemaAvailable"));
            validation.put("schemaAvailable", schemaAvailable);
            validation.put("schemaComplete", Boolean.TRUE.equals(command.get("schemaComplete")));
            if (schemaAvailable) {
                @SuppressWarnings("unchecked")
                List<String> declared = (List<String>) command.getOrDefault("requiredCapabilities", List.of());
                requiredCapabilities = declared;
                CommandSchemaRegistry.Validation semantic = CommandSchemaRegistry.validate(
                    commandId, code,
                    processorContext == null ? null : new CommandSchemaRegistry.ValidationContext(
                        processorContext.id, processorKind((LogicBlock) processorContext.block),
                        processorContext.block.privileged));
                validation.put("semanticValidatorAvailable", semantic.validatorAvailable());
                validation.put("semanticValidationComplete", semantic.validatorAvailable());
                validation.put("semanticDiagnostics", semantic.diagnostics());
                CommandSchemaRegistry.ArgumentValidation typedArguments;
                if (((Number) validation.getOrDefault("statementCount", 0)).intValue() == 1) {
                    arc.struct.Seq<LStatement> parsed = LAssembler.read(code, privileged);
                    typedArguments = parsed.size == 1
                        ? CommandSchemaRegistry.validateArguments(commandId, parsed.first())
                        : new CommandSchemaRegistry.ArgumentValidation(false, List.of());
                } else {
                    typedArguments = new CommandSchemaRegistry.ArgumentValidation(false, List.of(
                        AgentJson.object("code", "SINGLE_COMMAND_REQUIRED",
                            "message", "Typed command validation accepts exactly one statement")));
                }
                validation.put("typedArgumentValidationComplete", typedArguments.complete());
                validation.put("argumentValidationComplete",
                    typedArguments.complete() || (semantic.validatorAvailable() && typedArguments.diagnostics().isEmpty()));
                validation.put("argumentDiagnostics", typedArguments.diagnostics());
                if (!typedArguments.diagnostics().isEmpty()) validation.put("valid", false);
                validation.put("requiredCapabilitiesKnown", true);
                validation.put("requiredCapabilities", requiredCapabilities);
                boolean effectMetadataAvailable = Boolean.TRUE.equals(command.get("effectMetadataAvailable"));
                validation.put("effectMetadataAvailable", effectMetadataAvailable);
                if (effectMetadataAvailable) {
                    @SuppressWarnings("unchecked")
                    List<String> effects = (List<String>) command.getOrDefault("effectClasses", List.of());
                    validation.put("effectClasses", effects);
                    validation.put("effectClass", effects.size() == 1 ? effects.get(0) : "composite");
                    validation.put("safePointAfter", command.get("safePointAfter"));
                    validation.put("replayPolicy", command.get("replayPolicy"));
                    validation.put("costModel", command.get("costModel"));
                    validation.put("effectSchemaVersion", command.get("effectSchemaVersion"));
                }
                validation.put("outputType", command.getOrDefault("outputType", "unknown"));
                if (!semantic.diagnostics().isEmpty()) validation.put("valid", false);
            } else {
                validation.put("semanticValidatorAvailable", false);
                validation.put("semanticValidationComplete", false);
                validation.put("semanticDiagnostics", List.of());
                validation.put("requiredCapabilitiesKnown", false);
            }
        }
        validation.put("schemaRevision", commandSchemaRevision());
        return validation;
    }

    private Map<String, Object> validateCode(String code, boolean privileged) {
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        try {
            arc.struct.Seq<LStatement> statements = LAssembler.read(code, privileged);
            int invalid = 0;
            for (int i = 0; i < statements.size; i++) {
                LStatement statement = statements.get(i);
                if (statement instanceof LStatements.InvalidStatement) {
                    invalid++;
                    diagnostics.add(AgentJson.object(
                        "code", "INVALID_STATEMENT",
                        "statementIndex", i,
                        "message", "Mindustry parser rejected this statement or its privilege level"
                    ));
                }
            }

            LAssembler assembler = LAssembler.assemble(code, privileged);
            int sourceLines = code.isEmpty() ? 0 : code.split("\\r\\n|\\r|\\n", -1).length;
            if (sourceLines > LExecutor.maxInstructions + 1) {
                diagnostics.add(AgentJson.object(
                    "code", "SOURCE_LIMIT_EXCEEDED",
                    "message", "Source contains more lines than the Mindustry parser instruction limit",
                    "limit", LExecutor.maxInstructions
                ));
            }
            return AgentJson.object(
                "valid", diagnostics.isEmpty(),
                "statementCount", statements.size,
                "instructionCount", assembler.instructions == null ? 0 : assembler.instructions.length,
                "invalidStatementCount", invalid,
                "diagnostics", diagnostics
            );
        } catch (Throwable failure) {
            diagnostics.add(AgentJson.object(
                "code", "ASSEMBLY_FAILED",
                "message", safeMessage(failure)
            ));
            return AgentJson.object("valid", false, "statementCount", 0, "instructionCount", 0, "diagnostics", diagnostics);
        }
    }

    private Map<String, Object> readMemory(Map<String, Object> payload, int expectedCapacity) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        MemoryBlock.MemoryBuild memory = requireLinkedMemory(processor, payload, expectedCapacity, false);
        int address = requiredInt(payload.get("address"), "address");
        int capacity = ((MemoryBlock) memory.block).memoryCapacity;
        if (address < 0 || address >= capacity) throw new ApiException("OUT_OF_BOUNDS", "Memory address is outside the block capacity", 400, false,
            AgentJson.object("address", address, "capacity", capacity));

        LVar position = new LVar("mlogly-address");
        position.setnum(address);
        LVar output = new LVar("mlogly-output");
        memory.read(position, output);
        return AgentJson.object(
            "processorId", processor.id,
            "memoryId", memory.id,
            "address", address,
            "capacity", capacity,
            "value", output.isobj ? objectDescriptor(output.objval) : output.numval,
            "valueType", output.isobj ? "object" : "number"
        );
    }

    private Map<String, Object> writeMemory(Map<String, Object> payload, int expectedCapacity) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        MemoryBlock.MemoryBuild memory = requireLinkedMemory(processor, payload, expectedCapacity, true);
        int address = requiredInt(payload.get("address"), "address");
        int capacity = ((MemoryBlock) memory.block).memoryCapacity;
        if (address < 0 || address >= capacity) throw new ApiException("OUT_OF_BOUNDS", "Memory address is outside the block capacity", 400, false,
            AgentJson.object("address", address, "capacity", capacity));

        LVar position = new LVar("mlogly-address");
        position.setnum(address);
        LVar previous = new LVar("mlogly-previous");
        memory.read(position, previous);
        Object oldValue = previous.isobj ? objectDescriptor(previous.objval) : previous.numval;

        LVar value = new LVar("mlogly-value");
        Object newValue = payload.get("value");
        if (newValue instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) throw new ApiException("INVALID_ARGUMENT", "value must be finite", 400, false);
            value.setnum(number.doubleValue());
        } else if (newValue instanceof Boolean bool) {
            value.setbool(bool);
        } else if (newValue instanceof String || newValue == null) {
            value.setobj(newValue);
        } else {
            throw new ApiException("UNSUPPORTED_VALUE_TYPE", "Memory writes accept only number, string, boolean or null", 400, false);
        }

        memory.write(position, value);
        return AgentJson.object(
            "processorId", processor.id,
            "memoryId", memory.id,
            "address", address,
            "capacity", capacity,
            "written", true,
            "oldValue", oldValue,
            "newValue", value.isobj ? objectDescriptor(value.objval) : value.numval,
            "valueType", value.isobj ? "object" : "number"
        );
    }

    private MemoryBlock.MemoryBuild requireLinkedMemory(LogicBlock.LogicBuild processor, Map<String, Object> payload,
                                                        int expectedCapacity, boolean write) {
        Building target;
        if (payload.get("memoryId") != null) {
            int id = requiredInt(payload.get("memoryId"), "memoryId");
            target = findBuilding(id);
        } else {
            String linkName = requiredText(payload.get("linkName"), "linkName");
            target = processor.optionalLink(linkName);
        }
        if (!(target instanceof MemoryBlock.MemoryBuild memory)) {
            throw new ApiException("MEMORY_NOT_FOUND", "The selected link/ID is not a valid memory block", 404, false);
        }
        if (!processor.validLink(memory) || !hasConfiguredMemoryLink(processor, memory)) {
            throw new ApiException("LINK_NOT_AVAILABLE",
                "The memory block is not linked to this processor", 403, false);
        }

        int capacity = ((MemoryBlock) memory.block).memoryCapacity;
        if (capacity != expectedCapacity) {
            throw new ApiException("MEMORY_KIND_MISMATCH", "The memory block capacity does not match the requested operation",
                400, false, AgentJson.object("expectedCapacity", expectedCapacity, "actualCapacity", capacity));
        }
        if (write ? !memory.writable(processor.executor) : !memory.readable(processor.executor)) {
            throw new ApiException("PERMISSION_DENIED", "The processor cannot access this memory block", 403, false);
        }
        return memory;
    }

    private static boolean hasConfiguredMemoryLink(LogicBlock.LogicBuild processor, MemoryBlock.MemoryBuild memory) {
        for (LogicBlock.LogicLink link : processor.links) {
            if (!link.valid || link.x != memory.tileX() || link.y != memory.tileY()) continue;
            if (link.lastBuild == null || link.lastBuild == memory) return true;
        }
        return false;
    }

    private Map<String, Object> objectState(Map<String, Object> payload) {
        Object object = findObject(requiredText(payload.get("objectId"), "objectId"));
        if (object instanceof Building building) return buildingState(building);
        if (object instanceof Unit unit) return unitState(unit);
        throw new ApiException("OBJECT_NOT_FOUND", "The requested exposed object is not available", 404, false);
    }

    private Map<String, Object> objectSchema(Map<String, Object> payload) {
        String objectType = optionalText(payload.get("objectType")).strip().toLowerCase(Locale.ROOT);
        if (objectType.isEmpty() && payload.get("objectId") != null) {
            Object object = findObject(requiredText(payload.get("objectId"), "objectId"));
            if (object instanceof Building) objectType = "building";
            else if (object instanceof Unit) objectType = "unit";
            else throw new ApiException("OBJECT_NOT_FOUND",
                "A live supported objectId or objectType is required", 404, false);
        }
        if (!objectType.equals("building") && !objectType.equals("unit")) {
            throw new ApiException("INVALID_OBJECT_TYPE", "objectType must be building or unit", 400, false);
        }
        return new LinkedHashMap<>(ObjectPropertyCatalog.schema(objectType));
    }

    private Map<String, Object> setObjectState(Map<String, Object> payload) {
        Object object = findObject(requiredText(payload.get("objectId"), "objectId"));
        if (!(object instanceof Building building) || !building.isValid()) {
            throw new ApiException("OBJECT_NOT_FOUND", "Only a live Building object can be changed", 404, false);
        }
        String property = requiredText(payload.get("property"), "property");
        if (!ObjectPropertyCatalog.isWritable("building", property)) {
            throw new ApiException("READ_ONLY_FIELD", "The selected property is not writable in the active object schema", 403, false);
        }
        String expectedRevision = requiredText(payload.get("expectedRevision"), "expectedRevision");
        String actualRevision = String.valueOf(buildingState(building).get("revision"));
        if (!expectedRevision.equals(actualRevision)) {
            throw new ApiException("STALE_OBJECT_REVISION", "The object changed since it was read", 409, false,
                AgentJson.object("expectedRevision", expectedRevision, "actualRevision", actualRevision));
        }
        Object value = payload.get("value");
        if (!(value instanceof Boolean enabled)) throw new ApiException("INVALID_ARGUMENT", "value must be boolean", 400, false);
        boolean previous = building.enabled;
        building.enabled = enabled;
        Map<String, Object> state = buildingState(building);
        return AgentJson.object(
            "objectId", "building:" + building.id,
            "property", property,
            "previousValue", previous,
            "value", building.enabled,
            "revision", state.get("revision")
        );
    }

    private Map<String, Object> buildingState(Building building) {
        Map<String, Object> base = AgentJson.object(
            "objectId", "building:" + building.id,
            "objectType", "building",
            "blockName", building.block.name,
            "x", building.tileX(),
            "y", building.tileY(),
            "teamId", building.team.id,
            "health", building.health,
            "maxHealth", building.maxHealth,
            "enabled", building.enabled
        );
        base.put("properties", ObjectPropertyCatalog.values(building));
        base.put("schemaRevision", ObjectPropertyCatalog.schemaRevision("building"));
        base.put("revision", sha256(AgentJson.stringify(base)).substring(0, 16));
        return base;
    }

    private Map<String, Object> unitState(Unit unit) {
        Map<String, Object> base = AgentJson.object(
            "objectId", "unit:" + unit.id,
            "objectType", "unit",
            "unitType", unit.type == null ? "unknown" : unit.type.name,
            "x", unit.x,
            "y", unit.y,
            "teamId", unit.team.id,
            "health", unit.health,
            "rotation", unit.rotation
        );
        base.put("properties", ObjectPropertyCatalog.values(unit));
        base.put("schemaRevision", ObjectPropertyCatalog.schemaRevision("unit"));
        base.put("revision", sha256(AgentJson.stringify(base)).substring(0, 16));
        return base;
    }

    private Object findObject(String objectId) {
        if (objectId.startsWith("building:")) {
            int id = parseId(objectId.substring("building:".length()), "objectId");
            Building building = findBuilding(id);
            if (building != null && building.isValid()) return building;
        } else if (objectId.startsWith("unit:")) {
            int id = parseId(objectId.substring("unit:".length()), "objectId");
            Unit[] result = {null};
            if (Groups.unit != null) {
                Groups.unit.each(unit -> {
                    if (unit.id == id && unit.isValid()) result[0] = unit;
                });
            }
            return result[0];
        }
        return null;
    }

    private Object objectDescriptor(Object value) {
        if (value == null) return null;
        if (value instanceof String text) return AgentJson.object("kind", "string", "value", text);
        if (value instanceof Building building && building.isValid()) {
            return AgentJson.object(
                "kind", "building",
                "objectId", "building:" + building.id,
                "blockName", building.block.name,
                "x", building.tileX(),
                "y", building.tileY(),
                "teamId", building.team.id
            );
        }
        if (value instanceof Unit unit && unit.isValid()) {
            return AgentJson.object(
                "kind", "unit",
                "objectId", "unit:" + unit.id,
                "unitType", unit.type == null ? "unknown" : unit.type.name,
                "x", unit.x,
                "y", unit.y,
                "teamId", unit.team.id
            );
        }
        return AgentJson.object("kind", "unsupported-object", "className", value.getClass().getName());
    }

    private Building findBuilding(int id) {
        Building[] result = {null};
        if (Groups.build != null) {
            Groups.build.each(building -> {
                if (building.id == id && building.isValid()) result[0] = building;
            });
        }
        if (result[0] != null) return result[0];

        // Non-updating blocks (notably memory cells/banks) may not be members of Groups.build.
        // Resolve them from the authoritative tile grid instead of treating them as absent.
        if (Vars.world != null && Vars.world.tiles != null) {
            for (mindustry.world.Tile tile : Vars.world.tiles) {
                Building building = tile == null ? null : tile.build;
                if (building != null && building.id == id && building.isValid()) return building;
            }
        }
        return null;
    }

    private Map<String, Object> createDebugSession() {
        return sessions.create(game.displayVersion(), AgentHttpServer.PROVIDER_VERSION).toJson();
    }

    private Map<String, Object> debugState(Map<String, Object> payload) {
        if (payload.get("processorId") == null) {
            return AgentJson.object("processors", listProcessors(AgentJson.object("limit", MAX_PAGE_SIZE, "offset", 0)).get("processors"));
        }
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        return processorState(processor);
    }

    private Map<String, Object> getTrace(Map<String, Object> payload) {
        long after = payload.get("afterSequence") == null ? 0L : requiredLong(payload.get("afterSequence"), "afterSequence");
        int limit = boundedInt(payload.get("limit"), 200, 1, MAX_TRACE_PAGE_SIZE, "limit");
        return trace.after(after, limit);
    }

    private Map<String, Object> buildBlock(Map<String, Object> payload) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        String code = requiredText(payload.get("code"), "code");
        if (code.length() > MAX_CODE_CHARS) throw new ApiException("CODE_TOO_LARGE", "MLOG source exceeds maxCodeChars", 413, false);

        boolean commit = payload.get("commit") instanceof Boolean enabled && enabled;
        Map<String, Object> validation = validateCode(code, processor.block.privileged);
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            return AgentJson.object(
                "accepted", false,
                "committed", false,
                "processorId", processor.id,
                "diagnostics", validation.get("diagnostics"),
                "instructionCount", validation.get("instructionCount")
            );
        }

        String currentRevision = sha256(processor.code);
        if (commit) {
            String expectedRevision = requiredText(payload.get("expectedProgramRevision"), "expectedProgramRevision");
            if (!currentRevision.equals(expectedRevision)) {
                throw new ApiException("STALE_PROGRAM_REVISION", "Processor program changed since it was read", 409, false,
                    AgentJson.object("expectedProgramRevision", expectedRevision, "actualProgramRevision", currentRevision));
            }
            // updateCode rebuilds the native executor and keeps the block's existing link set.
            processor.updateCode(code);
        }

        return AgentJson.object(
            "accepted", true,
            "committed", commit,
            "processorId", processor.id,
            "instructionCount", validation.get("instructionCount"),
            "programRevision", sha256(commit ? processor.code : code),
            "previousProgramRevision", currentRevision,
            "diagnostics", validation.get("diagnostics")
        );
    }

    private Map<String, Object> patchProgram(Map<String, Object> payload) {
        LogicBlock.LogicBuild processor = requireProcessor(payload);
        String currentCode = processor.code == null ? "" : processor.code;
        String currentRevision = sha256(currentCode);
        String expectedRevision = requiredText(payload.get("expectedProgramRevision"), "expectedProgramRevision");
        if (!currentRevision.equals(expectedRevision)) {
            throw new ApiException("STALE_PROGRAM_REVISION",
                "Processor program changed since it was read", 409, false,
                AgentJson.object("expectedProgramRevision", expectedRevision,
                    "actualProgramRevision", currentRevision));
        }
        if (payload.containsKey("commit") && !(payload.get("commit") instanceof Boolean)) {
            throw new ApiException("INVALID_REQUEST", "commit must be a boolean", 400, false);
        }
        boolean commit = payload.get("commit") instanceof Boolean enabled && enabled;
        Object editsValue = payload.get("edits");
        if (!(editsValue instanceof List<?> rawEdits)) {
            throw new ApiException("INVALID_PATCH", "edits must be an array", 400, false);
        }

        List<ProgramPatchEngine.Edit> edits = new ArrayList<>(rawEdits.size());
        try {
            for (int i = 0; i < rawEdits.size(); i++) {
                Object raw = rawEdits.get(i);
                if (!(raw instanceof Map<?, ?> edit)) {
                    throw new IllegalArgumentException("edits[" + i + "] must be an object");
                }
                Object insert = edit.get("insertText");
                if (!(insert instanceof String insertText)) {
                    throw new IllegalArgumentException("edits[" + i + "].insertText must be a string");
                }
                int startLine = requiredInt(edit.get("startLine"), "edits[" + i + "].startLine");
                int deleteLineCount = requiredInt(edit.get("deleteLineCount"), "edits[" + i + "].deleteLineCount");
                edits.add(new ProgramPatchEngine.Edit(startLine, deleteLineCount, insertText));
            }
        } catch (IllegalArgumentException invalid) {
            throw new ApiException("INVALID_PATCH", invalid.getMessage(), 400, false);
        }

        ProgramPatchEngine.Result patch;
        try {
            patch = ProgramPatchEngine.apply(currentCode, edits);
        } catch (IllegalArgumentException invalid) {
            throw new ApiException("INVALID_PATCH", invalid.getMessage(), 400, false);
        }
        if (patch.source().length() > MAX_CODE_CHARS) {
            throw new ApiException("CODE_TOO_LARGE", "Patched MLOG source exceeds maxCodeChars", 413, false);
        }

        Map<String, Object> validation = validateCode(patch.source(), processor.block.privileged);
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            return AgentJson.object(
                "accepted", false,
                "committed", false,
                "processorId", processor.id,
                "previousProgramRevision", currentRevision,
                "programRevision", sha256(patch.source()),
                "previewSource", commit ? null : patch.source(),
                "originalLineCount", patch.originalLineCount(),
                "resultingLineCount", patch.resultingLineCount(),
                "insertedLineCount", patch.insertedLineCount(),
                "deletedLineCount", patch.deletedLineCount(),
                "instructionCount", validation.get("instructionCount"),
                "diagnostics", validation.get("diagnostics")
            );
        }

        if (commit && patch.changed()) {
            processor.updateCode(patch.source());
        }
        String finalCode = commit ? processor.code : patch.source();
        return AgentJson.object(
            "accepted", true,
            "committed", commit && patch.changed(),
            "changed", patch.changed(),
            "processorId", processor.id,
            "previousProgramRevision", currentRevision,
            "programRevision", sha256(finalCode),
            "previewSource", commit ? null : patch.source(),
            "originalLineCount", patch.originalLineCount(),
            "resultingLineCount", patch.resultingLineCount(),
            "insertedLineCount", patch.insertedLineCount(),
            "deletedLineCount", patch.deletedLineCount(),
            "instructionCount", validation.get("instructionCount"),
            "diagnostics", validation.get("diagnostics")
        );
    }

    private Map<String, Object> inspectSchematicBase64(Map<String, Object> payload) {
        Schematic schematic = decodeSchematic(payload);
        Map<String, Object> result = new LinkedHashMap<>(SchematicBase64Support.metadata(schematic));
        result.put("valid", true);
        result.put("committed", false);
        result.put("base64Sha256", SchematicBase64Support.sha256(
            SchematicBase64Support.validateEncoded(requiredText(payload.get("base64"), "base64"))));
        return result;
    }

    private Map<String, Object> importSchematicBase64(Map<String, Object> payload) {
        Schematic schematic = decodeSchematic(payload);
        if (payload.containsKey("name") && !(payload.get("name") instanceof String)) {
            throw new ApiException("INVALID_SCHEMATIC_NAME", "name must be a string", 400, false);
        }
        if (payload.containsKey("commit") && !(payload.get("commit") instanceof Boolean)) {
            throw new ApiException("INVALID_REQUEST", "commit must be a boolean", 400, false);
        }
        String requestedName = optionalText(payload.get("name")).strip();
        if (!requestedName.isEmpty()) {
            if (requestedName.length() > 100 || requestedName.chars().anyMatch(Character::isISOControl)) {
                throw new ApiException("INVALID_SCHEMATIC_NAME",
                    "Schematic name must be at most 100 characters and contain no control characters", 400, false);
            }
            schematic.tags.put("name", requestedName);
        }

        boolean commit = payload.get("commit") instanceof Boolean enabled && enabled;
        Map<String, Object> result = new LinkedHashMap<>(SchematicBase64Support.metadata(schematic));
        result.put("accepted", true);
        result.put("committed", false);
        result.put("base64Sha256", SchematicBase64Support.sha256(
            SchematicBase64Support.validateEncoded(requiredText(payload.get("base64"), "base64"))));

        if (commit) {
            String libraryFile;
            if (!Vars.headless && Vars.schematics != null) {
                Vars.schematics.add(schematic);
                if (schematic.file == null || !schematic.file.exists()) {
                    throw new ApiException("SCHEMATIC_IMPORT_FAILED",
                        "Mindustry did not persist the imported schematic to its library", 500, true);
                }
                libraryFile = schematic.file.name();
            } else {
                libraryFile = persistHeadlessSchematic(
                    SchematicBase64Support.validateEncoded(requiredText(payload.get("base64"), "base64")),
                    schematic.name());
            }
            result.put("committed", true);
            result.put("libraryFile", libraryFile);
            result.put("storage", "mindustry-schematic-directory");
        }
        return result;
    }

    private Map<String, Object> exportSchematicBase64(Map<String, Object> payload) {
        if (payload.containsKey("libraryFile") && !(payload.get("libraryFile") instanceof String)) {
            throw new ApiException("INVALID_SCHEMATIC_LIBRARY_FILE", "libraryFile must be a string", 400, false);
        }
        String libraryFile = optionalText(payload.get("libraryFile")).strip();
        if (!libraryFile.isEmpty() && (payload.containsKey("x") || payload.containsKey("y")
            || payload.containsKey("x2") || payload.containsKey("y2"))) {
            throw new ApiException("INVALID_SCHEMATIC_SELECTION",
                "Use either libraryFile or world-selection coordinates, not both", 400, false);
        }
        Schematic schematic;
        String source;
        if (!libraryFile.isEmpty()) {
            schematic = readSchematicFromLibrary(libraryFile);
            source = "library";
        } else {
            schematic = createSchematicFromWorldSelection(payload);
            source = "world-selection";
        }

        Schematics codec = schematicCodec();
        String base64 = codec.writeBase64(schematic);
        Map<String, Object> result = new LinkedHashMap<>(SchematicBase64Support.metadata(schematic));
        result.put("base64", base64);
        result.put("base64Length", base64.length());
        result.put("base64Sha256", SchematicBase64Support.sha256(base64));
        result.put("format", "mindustry-msch-base64");
        result.put("source", source);
        if (!libraryFile.isEmpty()) result.put("libraryFile", libraryFile);
        return result;
    }

    private Schematic createSchematicFromWorldSelection(Map<String, Object> payload) {
        if (Vars.world == null) {
            throw new ApiException("WORLD_UNAVAILABLE", "Mindustry world is not initialized", 503, true);
        }
        if (!Vars.headless && Vars.player == null) {
            throw new ApiException("WORLD_NOT_READY", "A playable world is required for schematic export", 409, false);
        }

        int x = requiredInt(payload.get("x"), "x");
        int y = requiredInt(payload.get("y"), "y");
        int x2 = requiredInt(payload.get("x2"), "x2");
        int y2 = requiredInt(payload.get("y2"), "y2");
        if (x < 0 || y < 0 || x2 < x || y2 < y || x2 > Short.MAX_VALUE || y2 > Short.MAX_VALUE) {
            throw new ApiException("INVALID_SCHEMATIC_SELECTION",
                "Selection coordinates must be non-negative, ordered and fit Mindustry's signed 16-bit coordinate space", 400, false);
        }
        long width = (long) x2 - x + 1L;
        long height = (long) y2 - y + 1L;
        if (width > MAX_SCHEMATIC_EXPORT_DIMENSION || height > MAX_SCHEMATIC_EXPORT_DIMENSION) {
            throw new ApiException("SCHEMATIC_SELECTION_TOO_LARGE",
                "Selection exceeds Mindustry's current maxSchematicSize", 413, false,
                AgentJson.object("maxDimension", MAX_SCHEMATIC_EXPORT_DIMENSION,
                    "requestedWidth", width, "requestedHeight", height));
        }
        if (Vars.world.width() > 0 && Vars.world.height() > 0
            && (x2 >= Vars.world.width() || y2 >= Vars.world.height())) {
            throw new ApiException("SCHEMATIC_SELECTION_OUT_OF_BOUNDS",
                "Selection extends beyond the active world", 400, false,
                AgentJson.object("worldWidth", Vars.world.width(), "worldHeight", Vars.world.height()));
        }
        return schematicCodec().create(x, y, x2, y2);
    }

    private Schematic readSchematicFromLibrary(String fileName) {
        if (Vars.schematicDirectory == null) {
            throw new ApiException("SCHEMATIC_LIBRARY_UNAVAILABLE",
                "Mindustry schematic directory is not initialized", 503, false);
        }
        if (fileName.length() > 180 || fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0
            || !fileName.endsWith(".msch") || fileName.chars().anyMatch(Character::isISOControl)) {
            throw new ApiException("INVALID_SCHEMATIC_LIBRARY_FILE",
                "libraryFile must be a plain .msch filename, not a path", 400, false);
        }
        try {
            Path directory = Path.of(Vars.schematicDirectory.absolutePath()).toAbsolutePath().normalize();
            Path candidate = directory.resolve(fileName).normalize();
            if (!directory.equals(candidate.getParent()) || Files.isSymbolicLink(candidate)
                || !Files.isRegularFile(candidate)) {
                throw new ApiException("SCHEMATIC_NOT_FOUND",
                    "The requested schematic file does not exist in Mindustry's schematic directory", 404, false);
            }
            return Schematics.read(new Fi(candidate.toFile()));
        } catch (ApiException known) {
            throw known;
        } catch (Exception failure) {
            throw new ApiException("SCHEMATIC_READ_FAILED",
                "Mindustry could not read the requested .msch file: " + safeMessage(failure), 400, false);
        }
    }

    private String persistHeadlessSchematic(String encoded, String schematicName) {
        if (Vars.schematicDirectory == null) {
            throw new ApiException("SCHEMATIC_LIBRARY_UNAVAILABLE",
                "Mindustry schematic directory is not initialized", 503, false);
        }
        try {
            Path directory = Path.of(Vars.schematicDirectory.absolutePath());
            Files.createDirectories(directory);
            String slug = schematicName == null ? "" : schematicName.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
            if (slug.isBlank()) slug = "schematic";
            if (slug.length() > 48) slug = slug.substring(0, 48);
            String digest = SchematicBase64Support.sha256(encoded);
            String fileName = "mlogly-" + slug + "-" + digest + ".msch";
            Path destination = directory.resolve(fileName);
            byte[] bytes = java.util.Base64.getDecoder().decode(encoded);

            if (Files.exists(destination)) {
                if (!Arrays.equals(Files.readAllBytes(destination), bytes)) {
                    throw new ApiException("SCHEMATIC_IMPORT_CONFLICT",
                        "A different schematic already uses the generated library filename", 409, false);
                }
                return fileName;
            }

            Path temporary = Files.createTempFile(directory, ".mlogly-schematic-", ".tmp");
            try {
                Files.write(temporary, bytes);
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, destination);
                } catch (java.nio.file.FileAlreadyExistsException raced) {
                    if (!Arrays.equals(Files.readAllBytes(destination), bytes)) throw raced;
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            if (!Files.isRegularFile(destination) || Files.size(destination) != bytes.length) {
                throw new IOException("Atomic schematic save did not produce the expected file");
            }
            return fileName;
        } catch (ApiException known) {
            throw known;
        } catch (Exception failure) {
            throw new ApiException("SCHEMATIC_IMPORT_FAILED",
                "Could not atomically save schematic to the Mindustry library: " + safeMessage(failure), 500, true);
        }
    }

    private Schematic decodeSchematic(Map<String, Object> payload) {
        String encoded = SchematicBase64Support.validateEncoded(
            requiredText(payload.get("base64"), "base64"));
        try {
            Schematic schematic = Schematics.readBase64(encoded);
            SchematicBase64Support.metadata(schematic);
            return schematic;
        } catch (Exception invalid) {
            throw new ApiException("INVALID_SCHEMATIC_BASE64",
                "Mindustry rejected the schematic payload: " + safeMessage(invalid), 400, false);
        }
    }

    private Schematics schematicCodec() {
        if (Vars.schematics != null) return Vars.schematics;
        if (schematicCodec == null) schematicCodec = new Schematics();
        return schematicCodec;
    }

    private static void validateSchematicBase64(Map<String, Object> payload) {
        try {
            SchematicBase64Support.validateEncoded(requiredText(payload.get("base64"), "base64"));
        } catch (IllegalArgumentException invalid) {
            throw new ApiException("INVALID_SCHEMATIC_BASE64", invalid.getMessage(), 400, false);
        }
    }

    private static boolean supportedOperation(String operation) {
        return Set.of(
            "core.ping", "core.getCapabilities", "core.getVersion", "core.getOperationStatus",
            "processors.list", "processors.getState", "processors.getCapabilities", "processors.getTopology",
            "processors.getVars", "processors.setVar",
            "processors.pause", "processors.resume", "processors.restart", "processors.stop",
            "commands.listCommands", "commands.getCommandArgs", "commands.validateCommand",
            "memory.readCell", "memory.writeCell", "memory.readBank", "memory.writeBank",
            "objects.getState", "objects.getSchema", "objects.setState",
            "debug.createSession", "debug.getState", "debug.getTrace",
            "build.buildBlock", "build.patchProgram",
            "schematics.inspectBase64", "schematics.importBase64", "schematics.exportBase64"
        ).contains(operation);
    }

    private static boolean isMutation(String operation, Map<String, Object> payload) {
        return switch (operation) {
            case "processors.setVar", "processors.pause", "processors.resume", "processors.restart", "processors.stop",
                 "memory.writeCell", "memory.writeBank", "objects.setState" -> true;
            case "build.buildBlock", "build.patchProgram", "schematics.importBase64" ->
                payload.get("commit") instanceof Boolean commit && commit;
            default -> false;
        };
    }

    private void refreshCommandSchemaHash() {
        commandSchemaHash = sha256(AgentJson.stringify(discoverCommands()));
    }

    private String commandSchemaRevision() {
        return commandSchemaHash.equals("unavailable") ? commandSchemaHash : commandSchemaHash.substring(0, 16);
    }

    private static String firstToken(String code) {
        if (code == null) return "";
        String trimmed = code.stripLeading();
        if (trimmed.isEmpty()) return "";
        int end = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        return trimmed.substring(0, end).toLowerCase(Locale.ROOT);
    }

    private Response ok(String requestId, Map<String, Object> payload) {
        return new Response(200, envelope(requestId, "ok", payload, null, AgentJson.object()));
    }

    private Response partial(String requestId, Map<String, Object> payload, Map<String, Object> error) {
        return new Response(200, envelope(requestId, "partial", payload, error, AgentJson.object()));
    }

    private Response error(String requestId, ApiException exception) {
        return new Response(exception.httpStatus, envelope(requestId, "error", null,
            errorValue(exception.code, exception.getMessage(), exception.retryable, exception.details), AgentJson.object()));
    }

    private Map<String, Object> envelope(String requestId, String status, Map<String, Object> payload,
                                         Map<String, Object> error, Map<String, Object> extraMeta) {
        Map<String, Object> responseMeta = AgentJson.object(
            "providerId", AgentHttpServer.PROVIDER_ID,
            "gameVersion", game.displayVersion(),
            "modVersion", AgentHttpServer.PROVIDER_VERSION,
            "schemaRevision", commandSchemaRevision()
        );
        responseMeta.putAll(extraMeta);
        return AgentJson.object(
            "apiVersion", API_VERSION,
            "requestId", requestId,
            "status", status,
            "payload", payload,
            "error", error,
            "meta", responseMeta
        );
    }

    private static Map<String, Object> errorValue(String code, String message, boolean retryable, Map<String, Object> details) {
        Map<String, Object> value = AgentJson.object("code", code, "message", message, "retryable", retryable);
        if (details != null && !details.isEmpty()) value.put("details", details);
        return value;
    }

    private static Map<String, Object> mapOrEmpty(Object value) {
        if (value == null) return new LinkedHashMap<>();
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("Expected a JSON object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("Object key must be a string");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String text(Object value, String field) {
        if (!(value instanceof String string)) throw new IllegalArgumentException(field + " must be a string");
        if (string.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return string;
    }

    private static String requiredText(Object value, String field) {
        return text(value, field);
    }

    private static String optionalText(Object value) {
        return value instanceof String string ? string : "";
    }

    private static int requiredInt(Object value, String field) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException(field + " must be an integer");
        double asDouble = number.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.rint(asDouble) ||
            asDouble < Integer.MIN_VALUE || asDouble > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " must be a 32-bit integer");
        }
        return (int) asDouble;
    }

    private static int parseId(String text, String field) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(field + " must contain a numeric object ID");
        }
    }

    private static long requiredLong(Object value, String field) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException(field + " must be an integer");
        double asDouble = number.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.rint(asDouble) ||
            asDouble < Long.MIN_VALUE || asDouble > Long.MAX_VALUE) {
            throw new IllegalArgumentException(field + " must be a 64-bit integer");
        }
        return number.longValue();
    }

    private static int boundedInt(Object value, int fallback, int minimum, int maximum, String field) {
        if (value == null) return fallback;
        int parsed = requiredInt(value, field);
        if (parsed < minimum || parsed > maximum) {
            throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum);
        }
        return parsed;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item));
            return result.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null || failure.getMessage() == null || failure.getMessage().isBlank()) {
            return failure == null ? "Unknown failure" : failure.getClass().getSimpleName();
        }
        String message = failure.getMessage();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    public record Response(int httpStatus, Map<String, Object> body) {
        public String json() {
            return AgentJson.stringify(body);
        }
    }

    private static final class ApiException extends RuntimeException {
        private final String code;
        private final int httpStatus;
        private final boolean retryable;
        private final Map<String, Object> details;

        private ApiException(String code, String message, int httpStatus, boolean retryable) {
            this(code, message, httpStatus, retryable, null);
        }

        private ApiException(String code, String message, int httpStatus, boolean retryable, Map<String, Object> details) {
            super(message == null || message.isBlank() ? code : message);
            this.code = code;
            this.httpStatus = httpStatus;
            this.retryable = retryable;
            this.details = details;
        }
    }
}
