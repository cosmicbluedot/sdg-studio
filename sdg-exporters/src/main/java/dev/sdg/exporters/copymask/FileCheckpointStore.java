package dev.sdg.exporters.copymask;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/**
 * Atomic filesystem-backed {@link CopyMaskCheckpointStore} persisting per-run ledgers at
 * {@code <checkpointDir>/.sdg-checkpoint-<runId>.json} via temp-file write + {@code ATOMIC_MOVE}.
 */
public final class FileCheckpointStore implements CopyMaskCheckpointStore {

    private static final String PREFIX = ".sdg-checkpoint-";
    private static final String SUFFIX = ".json";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    public record RunLedger(
            String runId,
            Map<String, TableCheckpoint> tables,
            Instant updatedAt
    ) {}

    private final Path checkpointDir;
    private final Object lock = new Object();

    public FileCheckpointStore(Path checkpointDir) {
        this.checkpointDir = Objects.requireNonNull(checkpointDir, "checkpointDir must not be null");
        try {
            Files.createDirectories(checkpointDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed creating checkpoint directory: " + checkpointDir, e);
        }
    }

    public Path ledgerPath(String runId) {
        String safeRun = sanitizeRunId(runId);
        return checkpointDir.resolve(PREFIX + safeRun + SUFFIX);
    }

    @Override
    public void save(TableCheckpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
        synchronized (lock) {
            Path target = ledgerPath(checkpoint.runId());
            RunLedger existing = readLedger(target);
            Map<String, TableCheckpoint> map = new LinkedHashMap<>();
            if (existing != null && existing.tables() != null) {
                map.putAll(existing.tables());
            }
            Instant now = checkpoint.updatedAt() != null ? checkpoint.updatedAt() : Instant.now();
            TableCheckpoint normalized = new TableCheckpoint(
                    checkpoint.runId(),
                    checkpoint.tableName(),
                    checkpoint.tableStatus(),
                    checkpoint.lastPkCursor(),
                    checkpoint.lastWatermark(),
                    checkpoint.rowsCopied(),
                    checkpoint.schemaFingerprint(),
                    now
            );
            map.put(checkpoint.tableName(), normalized);
            writeLedgerAtomically(target, new RunLedger(checkpoint.runId(), map, now));
        }
    }

    @Override
    public Optional<TableCheckpoint> load(String runId, String tableName) {
        if (runId == null || runId.isBlank() || tableName == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            RunLedger ledger = readLedger(ledgerPath(runId));
            if (ledger == null || ledger.tables() == null) {
                return Optional.empty();
            }
            TableCheckpoint direct = ledger.tables().get(tableName);
            if (direct != null) {
                return Optional.of(direct);
            }
            for (TableCheckpoint cp : ledger.tables().values()) {
                if (tableName.equalsIgnoreCase(cp.tableName())) {
                    return Optional.of(cp);
                }
            }
            return Optional.empty();
        }
    }

    @Override
    public List<TableCheckpoint> loadAll(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        synchronized (lock) {
            RunLedger ledger = readLedger(ledgerPath(runId));
            if (ledger == null || ledger.tables() == null) {
                return List.of();
            }
            return List.copyOf(ledger.tables().values());
        }
    }

    @Override
    public Optional<TableCheckpoint> findLatestCompleted(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            if (!Files.isDirectory(checkpointDir)) {
                return Optional.empty();
            }
            TableCheckpoint best = null;
            try (Stream<Path> files = Files.list(checkpointDir)) {
                List<Path> ledgers = files
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            Path fileName = p.getFileName();
                            if (fileName == null) return false;
                            String name = fileName.toString();
                            return name.startsWith(PREFIX) && name.endsWith(SUFFIX);
                        })
                        .toList();
                for (Path p : ledgers) {
                    RunLedger ledger = readLedger(p);
                    if (ledger == null || ledger.tables() == null) continue;
                    for (TableCheckpoint cp : ledger.tables().values()) {
                        if (cp.tableStatus() == TableStatus.COMPLETED
                                && tableName.equalsIgnoreCase(cp.tableName())
                                && cp.updatedAt() != null) {
                            if (best == null || cp.updatedAt().isAfter(best.updatedAt())) {
                                best = cp;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed scanning checkpoint directory: " + checkpointDir, e);
            }
            return Optional.ofNullable(best);
        }
    }

    private static RunLedger readLedger(Path path) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            return MAPPER.readValue(path.toFile(), RunLedger.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed reading checkpoint ledger " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolves the most recently updated checkpoint {@code runId} in {@code checkpointDir}
     * (used when {@code --resume} is specified without an explicit {@code --resume-run-id}).
     */
    public static String resolveLatestRunId(Path checkpointDir) {
        if (checkpointDir == null || !Files.isDirectory(checkpointDir)) {
            throw new IllegalStateException("Cannot --resume: checkpoint directory does not exist: " + checkpointDir);
        }
        List<Path> ledgers;
        try (Stream<Path> files = Files.list(checkpointDir)) {
            ledgers = files.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path fn = p.getFileName();
                        if (fn == null) return false;
                        String name = fn.toString();
                        return name.startsWith(PREFIX) && name.endsWith(SUFFIX);
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed scanning checkpoint directory: " + checkpointDir, e);
        }
        String bestRunId = null;
        Instant bestTime = null;
        Instant bestMtime = null;
        for (Path p : ledgers) {
            RunLedger ledger = readLedger(p);
            if (ledger == null || ledger.runId() == null || ledger.runId().isBlank()) continue;
            Instant mtime;
            try {
                mtime = Files.getLastModifiedTime(p).toInstant();
            } catch (IOException e) {
                mtime = Instant.EPOCH;
            }
            Instant updated = ledger.updatedAt() != null ? ledger.updatedAt() : mtime;
            int cmp = bestTime == null ? 1 : updated.compareTo(bestTime);
            if (cmp == 0) cmp = mtime.compareTo(bestMtime);
            if (cmp >= 0) {
                bestTime = updated;
                bestMtime = mtime;
                bestRunId = ledger.runId();
            }
        }
        if (bestRunId == null) {
            throw new IllegalStateException(
                    "Cannot --resume without --resume-run-id: no checkpoint ledger found in " + checkpointDir);
        }
        return bestRunId;
    }

    private void writeLedgerAtomically(Path target, RunLedger ledger) {
        Path tmp = null;
        try {
            Files.createDirectories(checkpointDir);
            tmp = Files.createTempFile(checkpointDir, ".sdg-cp-", ".tmp");
            byte[] json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(ledger);
            Files.write(tmp, json, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed writing checkpoint ledger: " + target, e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // ignore cleanup failure
                }
            }
        }
    }

    private static String sanitizeRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        return runId.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
