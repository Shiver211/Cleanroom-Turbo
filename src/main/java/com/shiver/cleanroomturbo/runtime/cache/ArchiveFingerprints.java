package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Content hashes are shared only within one running JVM, never trusted across launches. */
public final class ArchiveFingerprints implements AutoCloseable {
    private record Fingerprint(BasicFileAttributes attributes, String hash) {}

    private static final int WORKER_THREADS =
            Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));

    private final ConcurrentHashMap<Path, CompletableFuture<Fingerprint>> hashes = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newFixedThreadPool(
            WORKER_THREADS,
            Thread.ofPlatform().daemon().name("CleanroomTurbo-archive-hash-", 0).factory());
    // Agent and library hashes must not queue behind a whole mod directory.
    private final ExecutorService priority = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "CleanroomTurbo-library-hash");
        t.setDaemon(true);
        return t;
    });

    CompletableFuture<String> hash(Path file) {
        return hash(file, false);
    }

    CompletableFuture<String> hash(Path file, boolean critical) {
        Path path = file.toAbsolutePath().normalize();
        try {
            return hashes.computeIfAbsent(
                            path, p -> CompletableFuture.supplyAsync(() -> compute(p), critical ? priority : worker))
                    .thenApply(result -> result == null ? null : result.hash);
        } catch (RejectedExecutionException closed) {
            return CompletableFuture.completedFuture(null);
        }
    }

    private static Fingerprint compute(Path path) {
        try {
            var before = Files.readAttributes(path, BasicFileAttributes.class);
            String hash = Sha256.of(path);
            var after = Files.readAttributes(path, BasicFileAttributes.class);
            return sameFile(before, after) ? new Fingerprint(after, hash) : null;
        } catch (Exception e) {
            TurboConfig.debugLog("Could not fingerprint archive " + path + ": " + e);
            return null;
        }
    }

    private static boolean sameFile(BasicFileAttributes a, BasicFileAttributes b) {
        return a.size() == b.size()
                && a.lastModifiedTime().equals(b.lastModifiedTime())
                && Objects.equals(a.fileKey(), b.fileKey());
    }

    public String ready(Path path) throws IOException {
        var future = hashes.get(path.toAbsolutePath().normalize());
        Fingerprint result = future == null ? null : future.getNow(null);
        return result != null && sameFile(result.attributes, Files.readAttributes(path, BasicFileAttributes.class))
                ? result.hash
                : null;
    }

    // A discovery worker has to read this archive anyway. Share the result without
    // blocking it on unrelated JARs queued on the background hashing executor.
    String forDiscovery(Path file, InputStream input) throws IOException {
        Path path = file.toAbsolutePath().normalize();
        String cached = ready(path);
        if (cached != null) {
            return cached;
        }
        var before = Files.readAttributes(path, BasicFileAttributes.class);
        String hash = Sha256.of(input);
        var after = Files.readAttributes(path, BasicFileAttributes.class);
        if (!sameFile(before, after)) {
            throw new IOException("Archive changed during discovery");
        }
        hashes.putIfAbsent(path, CompletableFuture.completedFuture(new Fingerprint(after, hash)));
        return hash;
    }

    @Override
    public void close() {
        priority.shutdown();
        worker.shutdown();
        try {
            priority.awaitTermination(15, TimeUnit.SECONDS);
            worker.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
