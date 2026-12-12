package com.shiver.cleanroomturbo.runtime.cache;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/** Shared cache setup for tests and standalone benchmarks in other packages. */
public final class CacheFixtures {
    private CacheFixtures() {}

    public static PersistentByteCache open(Path file, long memory, long disk) {
        return new PersistentByteCache(file, memory, disk);
    }

    public static PersistentByteCache openIndexed(Path file, long memory, long disk) {
        return new PersistentByteCache(file, memory, disk, false, true);
    }

    public static CompletableFuture<String> hash(ArchiveFingerprints hashes, Path file) {
        return hashes.hash(file);
    }

    public static String forDiscovery(ArchiveFingerprints hashes, Path file, InputStream input) throws IOException {
        return hashes.forDiscovery(file, input);
    }

    public static void put(PersistentByteCache cache, String key, byte[] bytes) {
        cache.put(key, bytes);
    }

    public static void flush(PersistentByteCache cache) throws Exception {
        cache.flush();
    }
}
