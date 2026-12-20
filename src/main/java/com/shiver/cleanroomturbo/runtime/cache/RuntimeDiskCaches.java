package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import com.shiver.cleanroomturbo.runtime.classloader.RawClassPreloader;
import com.shiver.cleanroomturbo.runtime.discovery.DiscoveryClassCache;
import com.shiver.cleanroomturbo.runtime.mixin.MixinMetadataCleaner;
import com.shiver.cleanroomturbo.runtime.transform.CompleteTransformCache;
import com.shiver.cleanroomturbo.runtime.transform.PersistentTransformCache;
import com.shiver.cleanroomturbo.runtime.transform.TransformChainCache;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Agent-owned lifecycle; ordinary unit tests do not create caches in the workspace. */
public final class RuntimeDiskCaches {
    private static volatile State state;
    private static final long MIB = 1024L * 1024;
    private static final AtomicBoolean startupFinished = new AtomicBoolean();

    private record State(
            ArchiveFingerprints fingerprints,
            PersistentByteCache rawBytes,
            RawClassDiskCache raw,
            PersistentByteCache transforms,
            PersistentByteCache chains,
            PersistentByteCache complete,
            PersistentByteCache discovery,
            CompletableFuture<String> agentHash,
            CompletableFuture<String> environment,
            RawClassPreloader preloader,
            ScheduledExecutorService cleanup) {}

    private RuntimeDiskCaches() {}

    public static synchronized void start() {
        if (state != null || !TurboConfig.isDiskCacheEnabled()) {
            return;
        }
        if (!TurboConfig.isClassBytesDiskCacheEnabled()
                && !TurboConfig.isTransformDiskCacheEnabled()
                && !TurboConfig.isDiscoveryCacheEnabled()) {
            return;
        }
        Path directory;
        try {
            directory = Path.of(TurboConfig.getCacheDir());
        } catch (RuntimeException e) {
            TurboConfig.warn("Ignoring invalid disk cache directory", e);
            return;
        }
        var hashes = new ArchiveFingerprints();
        PersistentByteCache raw = TurboConfig.isClassBytesDiskCacheEnabled()
                ? new PersistentByteCache(
                        directory.resolve("raw-classes.bin"),
                        Math.max(
                                        TurboConfig.getRawCacheMemoryMiB(),
                                        TurboConfig.isClassBytesPreloadEnabled() ? TurboConfig.getRawPreloadMiB() : 0)
                                * MIB,
                        TurboConfig.getRawCacheDiskMiB() * MIB,
                        false,
                        TurboConfig.isClassBytesPreloadEnabled())
                : null;
        PersistentByteCache transforms = TurboConfig.isTransformDiskCacheEnabled()
                ? new PersistentByteCache(
                        directory.resolve("pure-transforms.bin"),
                        TurboConfig.getTransformCacheMemoryMiB() * MIB,
                        TurboConfig.getTransformCacheDiskMiB() * MIB)
                : null;
        CompletableFuture<String> agentHash = CompletableFuture.completedFuture(null);
        CompletableFuture<String> environment = CompletableFuture.completedFuture("");
        PersistentByteCache chains = null;
        PersistentByteCache complete = null;
        if (transforms != null) {
            try {
                agentHash = hashes.hash(PersistentTransformCache.classSourcePath(TransformChainCache.class), true);
                environment = StartupEnvironment.collect(hashes);
                long budget = TurboConfig.getTransformCacheDiskMiB() * MIB;
                chains = PersistentByteCache.forTransformChain(
                        directory.resolve("transform-segments.bin"), budget, agentHash, environment);
                complete = PersistentByteCache.forTransformChain(
                        directory.resolve("complete-transforms.bin"), budget, agentHash, environment);
            } catch (Exception e) {
                TurboConfig.warn("Agent fingerprint unavailable; keeping live transformation", e);
            }
        }
        PersistentByteCache discovery =
                TurboConfig.isDiscoveryCacheEnabled() && !Boolean.getBoolean("fml.enableJsonAnnotations")
                        ? new PersistentByteCache(directory.resolve("discovery-classes.bin"), 64 * MIB, 128 * MIB)
                        : null;
        var cleanup = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .daemon()
                .name("CleanroomTurbo-cache-cleanup")
                .factory());
        startupFinished.set(false);
        state = new State(
                hashes,
                raw,
                raw == null ? null : new RawClassDiskCache(raw, hashes),
                transforms,
                chains,
                complete,
                discovery,
                agentHash,
                environment,
                TurboConfig.isClassBytesPreloadEnabled() ? new RawClassPreloader() : null,
                cleanup);
    }

    public static RawClassDiskCache.Archive rawArchive(Path archive, boolean signed) {
        State current = state;
        return signed || current == null || current.raw == null ? null : current.raw.forArchive(archive);
    }

    public static PersistentByteCache transforms() {
        State current = state;
        return current == null ? null : current.transforms;
    }

    public static PersistentByteCache chains() {
        State current = state;
        return current == null ? null : current.chains;
    }

    public static PersistentByteCache complete() {
        State current = state;
        return current == null ? null : current.complete;
    }

    public static DiscoveryClassCache.Store discovery() {
        State current = state;
        return current == null || current.discovery == null
                ? null
                : new DiscoveryClassCache.Store(current.discovery, current.fingerprints);
    }

    public static CompletableFuture<String> agentHash() {
        State current = state;
        return current == null ? CompletableFuture.completedFuture(null) : current.agentHash;
    }

    public static String chainEnvironment() {
        State current = state;
        return current == null ? "" : current.environment.getNow("");
    }

    public static void onLoaderState(Object loaderState) {
        if (!(loaderState instanceof Enum<?> value) || !value.name().equals("AVAILABLE")) {
            return;
        }
        MixinMetadataCleaner.scheduleAfterStartup(loaderState.getClass().getClassLoader());
        State current = state;
        if (startupFinished.compareAndSet(false, true)) {
            if (current != null) {
                current.cleanup.schedule(RuntimeDiskCaches::close, 5, TimeUnit.SECONDS);
            } else {
                ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                        .daemon()
                        .name("CleanroomTurbo-post-startup-cleanup")
                        .factory());
                cleanup.schedule(
                        () -> {
                            try {
                                ArchiveResourceIndex.releaseStartupCaches();
                            } finally {
                                cleanup.shutdown();
                            }
                        },
                        5,
                        TimeUnit.SECONDS);
            }
        }
    }

    public static PersistentByteCache rawBytes() {
        State current = state;
        return current == null ? null : current.rawBytes;
    }

    public static void requestPreload(ArchiveResourceIndex index) {
        State current = state;
        if (current != null && current.preloader != null) {
            current.preloader.request(index);
        }
    }

    static void awaitPreload(ArchiveResourceIndex index) throws Exception {
        State current = state;
        if (current != null && current.preloader != null) {
            current.preloader.await(index);
        }
    }

    public static CompletableFuture<String> libraryHash(Path archive) {
        State current = state;
        return current == null ? CompletableFuture.completedFuture(null) : current.fingerprints.hash(archive, true);
    }

    public static String discoveryHash(Path archive, InputStream input) throws IOException {
        State current = state;
        return current == null ? Sha256.of(input) : current.fingerprints.forDiscovery(archive, input);
    }

    // Only the background preloader and test probes wait for archive contents.
    public static String archiveHash(Path archive) {
        State current = state;
        return current == null ? null : current.fingerprints.hash(archive).join();
    }

    public static void primeArchiveHash(Path archive) {
        State current = state;
        if (current != null) {
            current.fingerprints.hash(archive);
        }
    }

    public static synchronized void close() {
        State current = state;
        if (current == null) {
            return;
        }
        if (current.preloader != null) {
            current.preloader.close();
        }
        state = null;
        current.cleanup.shutdown();
        current.fingerprints.close();
        if (current.rawBytes != null) {
            current.rawBytes.close();
            TurboConfig.info("Raw disk cache: " + current.rawBytes.stats());
        }
        if (current.transforms != null) {
            current.transforms.close();
            TurboConfig.info("Transform disk cache: " + current.transforms.stats() + ", usable="
                    + PersistentTransformCache.stats());
        }
        if (current.chains != null) {
            current.chains.close();
            TurboConfig.info("Chain cache: " + TransformChainCache.stats());
        }
        if (current.complete != null) {
            current.complete.close();
            TurboConfig.info("Complete cache: " + CompleteTransformCache.stats() + ", fastDeobfReplays="
                    + CompleteTransformCache.fastDeobfReplays());
        }
        if (current.discovery != null) {
            current.discovery.close();
        }
        ArchiveResourceIndex.releaseStartupCaches();
        TransformChainCache.release();
        CompleteTransformCache.release();
        if (current.rawBytes != null) {
            current.rawBytes.releaseMemory();
        }
        if (current.transforms != null) {
            current.transforms.releaseMemory();
        }
        if (current.chains != null) {
            current.chains.releaseMemory();
        }
        if (current.complete != null) {
            current.complete.releaseMemory();
        }
        if (current.discovery != null) {
            current.discovery.releaseMemory();
        }
    }
}
