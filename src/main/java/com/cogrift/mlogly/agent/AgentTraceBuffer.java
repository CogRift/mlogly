package com.cogrift.mlogly.agent;

import arc.util.Time;
import mindustry.gen.Groups;
import mindustry.logic.LExecutor;
import mindustry.world.blocks.logic.LogicBlock;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import java.util.concurrent.*;

/**
 * Bounded application-update sampled trace. Mindustry's vanilla processor API does not
 * expose a per-instruction observer. A durable ring can be configured to retain samples
 * across provider restarts; each event carries the provider generation that observed it.
 */
public final class AgentTraceBuffer implements AutoCloseable {
    private static final int CAPACITY = 5000;
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_FILE_BYTES = 4 * 1024 * 1024;

    private final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();
    private final Map<Integer, Snapshot> previous = new HashMap<>();
    private final String providerInstanceId = UUID.randomUUID().toString();
    private final Path persistenceFile;
    private final Object persistenceLock = new Object();
    private final ScheduledExecutorService persistenceWorker;
    private long sequence;
    private long persistedThroughSequence;
    private boolean dirty;
    private volatile String lastPersistenceError = "";
    private volatile boolean closed;

    /** In-memory-only trace buffer, used by isolated tests. */
    public AgentTraceBuffer() {
        this(null);
    }

    /** Durable sampled history. Flushes are batched asynchronously to avoid blocking the game thread. */
    public AgentTraceBuffer(Path persistenceFile) {
        this.persistenceFile = persistenceFile == null ? null : persistenceFile.toAbsolutePath().normalize();
        if (this.persistenceFile != null) {
            load();
            persistenceWorker = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "mlogly-agent-trace-persistence");
                thread.setDaemon(true);
                return thread;
            });
            persistenceWorker.scheduleWithFixedDelay(this::flushQuietly, 250, 250, TimeUnit.MILLISECONDS);
        } else {
            persistenceWorker = null;
        }
    }

    private void load() {
        if (!Files.exists(persistenceFile)) return;
        try {
            long length = Files.size(persistenceFile);
            if (length < 2 || length > MAX_FILE_BYTES) throw new IOException("Trace history size is outside the permitted range");
            Map<String, Object> root = AgentJson.parseObject(Files.readString(persistenceFile, StandardCharsets.UTF_8));
            if (number(root.get("version")) != FORMAT_VERSION) throw new IOException("Unsupported trace history format");
            if (!(root.get("events") instanceof List<?> savedEvents) || savedEvents.size() > CAPACITY) {
                throw new IOException("Trace history events are missing or exceed capacity");
            }
            long savedSequence = number(root.get("latestSequence"));
            long lastSequence = 0;
            for (Object value : savedEvents) {
                if (!(value instanceof Map<?, ?> raw)) throw new IOException("Invalid trace event");
                Map<String, Object> event = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : raw.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) throw new IOException("Invalid trace event property");
                    event.put(key, entry.getValue());
                }
                long eventSequence = number(event.get("sequence"));
                if (eventSequence <= lastSequence || !(event.get("providerInstanceId") instanceof String)
                    || !(event.get("eventType") instanceof String)
                    || !(event.get("processorId") instanceof Number)) {
                    throw new IOException("Trace history contains an invalid event sequence or schema");
                }
                events.addLast(Collections.unmodifiableMap(event));
                lastSequence = eventSequence;
            }
            if (savedSequence < lastSequence || savedSequence < 0) throw new IOException("Trace history cursor is invalid");
            sequence = savedSequence;
            persistedThroughSequence = savedSequence;
        } catch (Exception failure) {
            synchronized (this) {
                events.clear();
                previous.clear();
                sequence = 0;
                persistedThroughSequence = 0;
                dirty = true;
            }
            lastPersistenceError = failure.getClass().getSimpleName() + ": " + safeMessage(failure);
            if (lastPersistenceError.length() > 240) lastPersistenceError = lastPersistenceError.substring(0, 240);
        }
    }

    public void sample() {
        Set<Integer> active = new HashSet<>();
        if (Groups.build == null) return;

        Groups.build.each(building -> {
            if (!(building instanceof LogicBlock.LogicBuild processor) || !processor.isValid()) return;

            int id = processor.id;
            active.add(id);
            LExecutor executor = processor.executor;
            int programCounter = executor == null || executor.counter == null
                ? -1 : (int) Math.floor(executor.counter.numval);
            boolean enabled = processor.enabled;
            Snapshot before;
            synchronized (this) {
                before = previous.put(id, new Snapshot(programCounter, enabled));
            }

            if (before == null) {
                append("processor.observed", id, programCounter, enabled);
            } else if (before.programCounter != programCounter || before.enabled != enabled) {
                append("processor.state-sampled", id, programCounter, enabled);
            }
        });

        synchronized (this) {
            previous.keySet().removeIf(id -> !active.contains(id));
        }
    }

    /** Allows trusted provider subsystems and deterministic tests to add a sampled event. */
    public void record(String eventType, int processorId, int programCounter, boolean enabled) {
        if (eventType == null || eventType.isBlank() || eventType.length() > 80) {
            throw new IllegalArgumentException("eventType must contain 1..80 characters");
        }
        append(eventType, processorId, programCounter, enabled);
    }

    private synchronized void append(String eventType, int processorId, int programCounter, boolean enabled) {
        Map<String, Object> event = AgentJson.object(
            "sequence", ++sequence,
            "providerInstanceId", providerInstanceId,
            "eventType", eventType,
            "processorId", processorId,
            "programCounter", programCounter,
            "enabled", enabled,
            "simulationTime", Time.time
        );
        events.addLast(Collections.unmodifiableMap(event));
        while (events.size() > CAPACITY) events.removeFirst();
        if (persistenceFile != null) dirty = true;
    }

    public synchronized Map<String, Object> after(long afterSequence, int limit) {
        long earliest = events.isEmpty() ? sequence + 1 : number(events.peekFirst().get("sequence"));
        boolean gap = afterSequence < earliest - 1;
        List<Map<String, Object>> selected = new ArrayList<>();
        long next = afterSequence;

        for (Map<String, Object> event : events) {
            long eventSequence = number(event.get("sequence"));
            if (eventSequence <= afterSequence) continue;
            if (selected.size() >= limit) break;
            selected.add(event);
            next = eventSequence;
        }

        return AgentJson.object(
            "events", selected,
            "nextSequence", next,
            "latestSequence", sequence,
            "earliestAvailableSequence", earliest,
            "gap", gap,
            "coverage", "sampled",
            "samplingMode", "application-update",
            "providerInstanceId", providerInstanceId,
            "persistence", status()
        );
    }

    public synchronized Map<String, Object> status() {
        return AgentJson.object(
            "durable", persistenceFile != null,
            "healthy", lastPersistenceError.isEmpty(),
            "maxEvents", CAPACITY,
            "eventCount", events.size(),
            "latestSequence", sequence,
            "persistedThroughSequence", persistedThroughSequence,
            "providerInstanceId", providerInstanceId,
            "lastPersistenceError", lastPersistenceError.isEmpty() ? null : lastPersistenceError
        );
    }

    /** Flushes a consistent snapshot; file I/O never runs under the game-thread state lock. */
    public void flushNow() {
        if (persistenceFile == null) return;
        synchronized (persistenceLock) {
            final List<Map<String, Object>> snapshot;
            final long snapshotSequence;
            synchronized (this) {
                if (!dirty) return;
                snapshot = new ArrayList<>(events);
                snapshotSequence = sequence;
            }

            try {
                byte[] bytes = AgentJson.stringify(AgentJson.object(
                    "version", FORMAT_VERSION,
                    "latestSequence", snapshotSequence,
                    "events", snapshot
                )).getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_FILE_BYTES) {
                    throw new IOException("Trace history exceeds " + MAX_FILE_BYTES + " bytes");
                }

                Path parent = persistenceFile.getParent();
                if (parent != null) Files.createDirectories(parent);
                Path temporary = Files.createTempFile(parent, ".mlogly-trace-history-", ".tmp");
                try {
                    Files.write(temporary, bytes);
                    try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                        channel.force(true);
                    }
                    try {
                        Files.setPosixFilePermissions(temporary, Set.of(
                            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                    } catch (UnsupportedOperationException ignored) {
                        // The Mindustry config directory ACL applies on non-POSIX filesystems.
                    }
                    try {
                        Files.move(temporary, persistenceFile, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, persistenceFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }

                synchronized (this) {
                    persistedThroughSequence = Math.max(persistedThroughSequence, snapshotSequence);
                    dirty = sequence > snapshotSequence;
                    lastPersistenceError = "";
                }
            } catch (Exception failure) {
                lastPersistenceError = failure.getClass().getSimpleName() + ": " + safeMessage(failure);
                if (lastPersistenceError.length() > 240) {
                    lastPersistenceError = lastPersistenceError.substring(0, 240);
                }
            }
        }
    }

    private void flushQuietly() {
        if (!closed) flushNow();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (persistenceWorker != null) {
            persistenceWorker.shutdown();
            try {
                if (!persistenceWorker.awaitTermination(1, TimeUnit.SECONDS)) {
                    persistenceWorker.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                persistenceWorker.shutdownNow();
            }
        }
        flushNow();
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private record Snapshot(int programCounter, boolean enabled) {}
}
