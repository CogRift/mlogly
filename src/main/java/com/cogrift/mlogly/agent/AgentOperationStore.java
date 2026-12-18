package com.cogrift.mlogly.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * Bounded idempotency journal. A configured journal is committed before dispatch;
 * terminal outcomes survive restarts. Persisted RUNNING entries recover as ABORTED,
 * never as executable mutations.
 */
public final class AgentOperationStore {
    private static final int FORMAT_VERSION = 1, MAX_ENTRIES = 1024, MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final long RETENTION_MILLIS = 5 * 60 * 1000L;
    private final LinkedHashMap<String, Operation> byKey = new LinkedHashMap<>();
    private final LinkedHashMap<String, Operation> byId = new LinkedHashMap<>();
    private final Path journalFile;
    private String lastPersistenceError = "";

    /** Ephemeral store, used by isolated tests. */
    public AgentOperationStore() { this(null); }

    /** Corrupt journals fail closed rather than silently discarding mutation identities. */
    public AgentOperationStore(Path journalFile) {
        this.journalFile = journalFile == null ? null : journalFile.toAbsolutePath().normalize();
        if (this.journalFile != null) load();
    }

    public synchronized Begin begin(String key, String operationId, String operationName, String fingerprint) {
        boolean purged = purgeExpired();
        Operation existing = byKey.get(key);
        if (existing != null) {
            if (!existing.operationName.equals(operationName) || !existing.fingerprint.equals(fingerprint)) {
                if (purged) persistQuietly();
                return new Begin(false, null, true);
            }
            if (purged) persistQuietly();
            return new Begin(false, existing, false);
        }
        if (byId.containsKey(operationId)) {
            if (purged) persistQuietly();
            return new Begin(false, null, true);
        }

        if (byKey.size() >= MAX_ENTRIES) {
            if (purged) persistQuietly();
            throw new IllegalStateException("Idempotency journal capacity reached; refusing an untracked mutation");
        }
        Operation created = new Operation(key, operationId, operationName, fingerprint,
            System.currentTimeMillis() + RETENTION_MILLIS, this::persistQuietly);
        byKey.put(key, created);
        byId.put(operationId, created);
        try {
            // The reservation is durable before the caller can dispatch a side effect.
            persistStrict();
        } catch (RuntimeException | IOException failure) {
            remove(created);
            throw new IllegalStateException("Could not durably reserve the idempotency key; mutation was not dispatched", failure);
        }
        return new Begin(true, created, false);
    }

    public synchronized Operation find(String operationIdOrKey) {
        if (purgeExpired()) persistQuietly();
        Operation operation = byId.get(operationIdOrKey);
        return operation != null ? operation : byKey.get(operationIdOrKey);
    }

    public synchronized Map<String, Object> status() {
        if (purgeExpired()) persistQuietly();
        long running = byKey.values().stream().filter(op -> "RUNNING".equals(op.state())).count();
        return AgentJson.object(
            "activeOperations", byKey.size(), "runningOperations", running,
            "maxOperations", MAX_ENTRIES, "retentionMs", RETENTION_MILLIS,
            "durable", journalFile != null, "healthy", lastPersistenceError.isEmpty(),
            "lastPersistenceError", lastPersistenceError.isEmpty() ? null : lastPersistenceError
        );
    }

    private boolean purgeExpired() {
        long now = System.currentTimeMillis();
        List<Operation> expired = byKey.values().stream().filter(op -> op.expiresAt < now && !"RUNNING".equals(op.state())).toList();
        expired.forEach(this::remove);
        return !expired.isEmpty();
    }

    private void remove(Operation operation) {
        byKey.remove(operation.idempotencyKey, operation);
        byId.remove(operation.operationId, operation);
    }

    private void load() {
        if (!Files.exists(journalFile)) return;
        try {
            long length = Files.size(journalFile);
            if (length < 2 || length > MAX_FILE_BYTES) throw new IOException("Journal size is outside the permitted range");
            Map<String, Object> root = AgentJson.parseObject(Files.readString(journalFile, StandardCharsets.UTF_8));
            if (number(root.get("version")) != FORMAT_VERSION) throw new IOException("Unsupported journal format");
            if (!(root.get("operations") instanceof List<?> entries)) throw new IOException("Journal operations are missing");
            if (entries.size() > MAX_ENTRIES) throw new IOException("Journal entry count exceeds capacity");
            for (Object value : entries) {
                if (!(value instanceof Map<?, ?> entry)) throw new IOException("Invalid operation journal entry");
                String key = string(entry.get("idempotencyKey")), id = string(entry.get("operationId"));
                String op = string(entry.get("operationName")), fingerprint = string(entry.get("fingerprint"));
                long expiresAt = number(entry.get("expiresAt")), updatedAt = number(entry.get("updatedAt"));
                String state = string(entry.get("state"));
                if (key.isBlank() || id.isBlank() || op.isBlank() || fingerprint.isBlank()
                    || expiresAt <= System.currentTimeMillis()) continue;
                if (byKey.containsKey(key) || byId.containsKey(id)) throw new IOException("Duplicate journal identity");
                Map<String, Object> payload = mapOrNull(entry.get("payload"));
                Map<String, Object> error = mapOrNull(entry.get("error"));
                Operation restored = new Operation(key, id, op, fingerprint, expiresAt, this::persistQuietly, updatedAt);
                switch (state) {
                    case "COMPLETED" -> restored.restore(state, payload, null);
                    case "FAILED", "ABORTED" -> restored.restore(state, null, error);
                    case "RUNNING" -> restored.restore("ABORTED", null, AgentJson.object(
                        "code", "PROVIDER_RESTARTED",
                        "message", "The provider restarted before the mutation outcome was durably recorded. The operation will not be re-executed.",
                        "retryable", false));
                    default -> throw new IOException("Unknown journal operation state: " + state);
                }
                byKey.put(key, restored);
                byId.put(id, restored);
            }
            persistStrict();
        } catch (Exception failure) {
            throw new IllegalStateException("Could not load the Mlogly operation journal; refusing unsafe startup", failure);
        }
    }

    private synchronized void persistQuietly() {
        if (journalFile == null) return;
        try {
            persistStrict();
            lastPersistenceError = "";
        } catch (Exception failure) {
            lastPersistenceError = failure.getClass().getSimpleName() + ": " + safeMessage(failure);
            if (lastPersistenceError.length() > 240) lastPersistenceError = lastPersistenceError.substring(0, 240);
        }
    }

    private void persistStrict() throws IOException {
        if (journalFile == null) return;
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Operation operation : byKey.values()) entries.add(operation.toJson());
        byte[] bytes = encode(entries);

        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("Journal size limit reached; existing idempotency entries were retained");
        }

        Path parent = journalFile.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".mlogly-operation-journal-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.setPosixFilePermissions(temporary, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // On non-POSIX filesystems, the containing config directory provides the ACL.
            }
            try {
                Files.move(temporary, journalFile, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, journalFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static byte[] encode(List<Map<String, Object>> entries) {
        return AgentJson.stringify(AgentJson.object("version", FORMAT_VERSION, "operations", entries))
            .getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, Object> immutableCopy(Map<String, Object> source) {
        if (source == null) return null;
        return Collections.unmodifiableMap(AgentJson.parseObject(AgentJson.stringify(source)));
    }

    private static Map<String, Object> mapOrNull(Object value) throws IOException {
        if (value == null) return null;
        if (!(value instanceof Map<?, ?> map)) throw new IOException("Journal payload/error is not an object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IOException("Invalid journal object key");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String string(Object value) { return value instanceof String text ? text : ""; }
    private static long number(Object value) { return value instanceof Number number ? number.longValue() : 0L; }
    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    public record Begin(boolean created, Operation operation, boolean conflict) {}

    public static final class Operation {
        private final String idempotencyKey, operationId, operationName, fingerprint;
        private final long expiresAt;
        private final Runnable onChange;
        private String state = "RUNNING";
        private Map<String, Object> payload, error;
        private long updatedAt;

        private Operation(String key, String id, String op, String fingerprint, long expiresAt, Runnable onChange) {
            this(key, id, op, fingerprint, expiresAt, onChange, System.currentTimeMillis());
        }

        private Operation(String key, String id, String op, String fingerprint, long expiresAt,
                          Runnable onChange, long updatedAt) {
            this.idempotencyKey = key;
            this.operationId = id;
            this.operationName = op;
            this.fingerprint = fingerprint;
            this.expiresAt = expiresAt;
            this.onChange = onChange;
            this.updatedAt = updatedAt;
        }

        public void complete(Map<String, Object> result) {
            synchronized (this) {
                if (!"RUNNING".equals(state)) return;
                payload = immutableCopy(result == null ? Map.of() : result);
                state = "COMPLETED";
                updatedAt = System.currentTimeMillis();
            }
            onChange.run();
        }

        public void fail(Map<String, Object> errorValue) {
            synchronized (this) {
                if (!"RUNNING".equals(state)) return;
                error = immutableCopy(errorValue == null ? Map.of() : errorValue);
                state = "FAILED";
                updatedAt = System.currentTimeMillis();
            }
            onChange.run();
        }

        private synchronized void restore(String restoredState, Map<String, Object> restoredPayload,
                                           Map<String, Object> restoredError) {
            state = restoredState;
            payload = immutableCopy(restoredPayload);
            error = immutableCopy(restoredError);
        }

        public synchronized String state() { return state; }
        public synchronized Map<String, Object> payload() { return immutableCopy(payload); }
        public synchronized Map<String, Object> error() { return immutableCopy(error); }
        public String operationId() { return operationId; }
        public String operationName() { return operationName; }
        public String idempotencyKey() { return idempotencyKey; }
        public long expiresAt() { return expiresAt; }

        private synchronized Map<String, Object> toJson() {
            return AgentJson.object(
                "idempotencyKey", idempotencyKey, "operationId", operationId,
                "operationName", operationName, "fingerprint", fingerprint,
                "expiresAt", expiresAt, "updatedAt", updatedAt, "state", state,
                "payload", payload, "error", error);
        }

        public synchronized Map<String, Object> status() {
            Map<String, Object> result = AgentJson.object(
                "operationId", operationId, "idempotencyKey", idempotencyKey,
                "op", operationName, "state", state, "updatedAt", updatedAt, "expiresAt", expiresAt);
            if (payload != null) result.put("payload", immutableCopy(payload));
            if (error != null) result.put("error", immutableCopy(error));
            return result;
        }
    }
}
