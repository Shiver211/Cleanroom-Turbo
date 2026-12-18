package com.shiver.cleanroomturbo.runtime.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersistentByteCacheTest {
    private static final CompletableFuture<String> ENV = CompletableFuture.completedFuture(Sha256.of(new byte[] {7}));

    @Test
    void chainCacheOnlyReusesRecordsFromTheSameAgent(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("transform-segments.bin");
        var first = CompletableFuture.completedFuture(Sha256.of(new byte[] {1}));
        var second = CompletableFuture.completedFuture(Sha256.of(new byte[] {2}));
        try (var legacy = new PersistentByteCache(file, 0, 1024, true)) {
            legacy.put("old", new byte[] {1});
        }
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, first, ENV)) {
            cache.awaitReady();
            assertEquals(0, cache.stats().entries());
            assertNull(cache.getShared("old"));
            cache.put("key", new byte[] {2});
        }
        byte[] saved = Files.readAllBytes(file);
        try (var cache =
                PersistentByteCache.forTransformChain(file, 1024, CompletableFuture.completedFuture(null), ENV)) {
            cache.awaitReady();
            assertEquals(0, cache.stats().entries());
            cache.put("ignored", new byte[] {3});
        }
        assertArrayEquals(saved, Files.readAllBytes(file));
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, first, ENV)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {2}, cache.getShared("key"));
            assertEquals(0, cache.stats().failures());
        }
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, second, ENV)) {
            cache.awaitReady();
            assertEquals(0, cache.stats().entries());
            assertNull(cache.getShared("key"));
            cache.put("key", new byte[] {4});
        }
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, second, ENV)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {4}, cache.getShared("key"));
        }
    }

    @Test
    void chainCacheWaitsForBothFingerprintsAndReplacesLegacyHeader(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("transform-segments.bin");
        var agent = CompletableFuture.completedFuture(Sha256.of(new byte[] {1}));
        var env = new CompletableFuture<String>();
        byte[] legacy = ByteBuffer.allocate(256)
                .putInt(0x43544243)
                .putInt(2)
                .put(HexFormat.of().parseHex(agent.join()))
                .array();
        Files.write(file, legacy);
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, agent, env)) {
            assertFalse(cache.isReady());
            env.complete("");
            cache.awaitReady();
            assertFalse(cache.isReady());
            cache.put("ignored", new byte[] {1});
        }
        assertArrayEquals(legacy, Files.readAllBytes(file));
        try (var cache = PersistentByteCache.forTransformChain(file, 1024, agent, ENV)) {
            cache.awaitReady();
            assertTrue(cache.isReady());
            assertEquals(0, cache.stats().failures());
            assertEquals(0, cache.stats().entries());
        }
        assertEquals(72, Files.size(file));
    }

    @Test
    void chainCachePreservesHeaderOnCompactionAndRecoversCorruptTail(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("complete-transforms.bin");
        var agent = CompletableFuture.completedFuture(Sha256.of(new byte[] {3}));
        try (var cache = PersistentByteCache.forTransformChain(file, 160, agent, ENV)) {
            cache.put("old", new byte[48]);
            cache.flush();
            cache.put("new", new byte[48]);
        }
        assertTrue(Files.size(file) <= 160);
        try (var cache = PersistentByteCache.forTransformChain(file, 160, agent, ENV)) {
            cache.awaitReady();
            assertNull(cache.getShared("old"));
            assertArrayEquals(new byte[48], cache.getShared("new"));
            cache.put("tail", new byte[] {9});
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        try (var cache = PersistentByteCache.forTransformChain(file, 160, agent, ENV)) {
            cache.awaitReady();
            assertEquals(1, cache.stats().failures());
            assertArrayEquals(new byte[48], cache.getShared("new"));
            assertNull(cache.getShared("tail"));
        }
    }

    @Test
    void secondLoaderReadsEvictedEntriesInOffsetOrder(@TempDir Path dir) throws Exception {
        String archive = "a".repeat(64);
        try (var cache = new PersistentByteCache(dir.resolve("indexed.bin"), 1024, 65536, false, true)) {
            for (int i = 0; i < 100; i++) {
                cache.put(archive + "/" + i, new byte[] {(byte) i});
            }
            cache.flush();
            var archives = Set.of(archive);
            cache.visitArchives(archives, key -> true, (key, data) -> cache.evictPublished(key));
            assertEquals(0, cache.stats().memoryBytes());
            var copies = new HashMap<String, byte[]>();
            cache.visitArchives(archives, key -> !key.endsWith("0"), copies::put);
            assertEquals(90, copies.size());
            for (int i = 0; i < 100; i++) {
                if (i % 10 != 0) {
                    assertArrayEquals(new byte[] {(byte) i}, copies.get(archive + "/" + i));
                }
            }
            assertEquals(1, cache.stats().sequentialReads());
        }
    }

    @Test
    void discoveryOnlyReusesReadyUnchangedArchiveHashes(@TempDir Path dir) throws Exception {
        Path archive = Files.writeString(dir.resolve("mod.jar"), "first");
        try (var hashes = new ArchiveFingerprints()) {
            assertNull(hashes.ready(archive));
            String digest = hashes.hash(archive, true).get(5, TimeUnit.SECONDS);
            assertEquals(Sha256.of(archive), digest);
            assertEquals(digest, hashes.ready(archive));
            Files.writeString(archive, "replacement");
            assertNull(hashes.ready(archive));
        }
    }

    @Test
    void indexedPreloadUsesMemoryAndPreservesCachedArrays(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("raw.bin");
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        try (var cache = new PersistentByteCache(file, 1024, 8192)) {
            cache.put(a + "/A.class", new byte[] {1, 2});
            cache.put(b + "/B.class", new byte[] {3, 4});
        }
        try (var cache = new PersistentByteCache(file, 1024, 8192, false, true)) {
            cache.awaitReady();
            var found = new HashMap<String, byte[]>();
            cache.visitArchives(Set.of(a), key -> true, found::put);
            assertEquals(Set.of(a + "/A.class"), found.keySet());
            found.get(a + "/A.class")[0] = 99;
            cache.evictPublished(a + "/A.class");
            assertEquals(2, cache.stats().memoryBytes());
            cache.visitArchives(Set.of(a), key -> true, found::put);
            assertArrayEquals(new byte[] {1, 2}, found.get(a + "/A.class"));
            cache.visitArchives(Set.of(b), key -> true, found::put);
            assertArrayEquals(new byte[] {1, 2}, cache.get(a + "/A.class"));
            assertArrayEquals(new byte[] {3, 4}, found.get(b + "/B.class"));
            assertEquals(1, cache.stats().sequentialReads());
            assertEquals(3, cache.stats().indexedPasses());
        }
    }

    @Test
    void startupModeKeepsSequentiallyLoadedEntriesInMemory(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("segments.bin");
        try (var cache = new PersistentByteCache(file, 1, 1024)) {
            cache.put("unchanged", new byte[] {0});
            cache.put("changed", new byte[] {1, 2, 3});
        }
        try (var cache = new PersistentByteCache(file, 0, 1024, true)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {0}, cache.get("unchanged"));
            assertArrayEquals(new byte[] {1, 2, 3}, cache.get("changed"));
            assertEquals(2, cache.stats().memoryHits());
            assertEquals(0, cache.stats().diskHits());
        }
    }

    @Test
    void singlePassScanKeepsPreloadedEntriesUntilUsed(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("scan.bin");
        try (var cache = new PersistentByteCache(file, 2, 1024)) {
            for (int i = 0; i < 4; i++) {
                cache.put("key" + i, new byte[] {(byte) i});
            }
        }
        try (var cache = new PersistentByteCache(file, 2, 1024)) {
            cache.awaitReady();
            for (int i = 0; i < 4; i++) {
                assertArrayEquals(new byte[] {(byte) i}, cache.getForScan("key" + i));
            }
            assertEquals(2, cache.stats().diskHits());
            assertEquals(2, cache.stats().memoryHits());
            assertEquals(2, cache.stats().memoryBytes());
        }
    }

    @Test
    void reopenReadsEvictedValuesAndDoesNotExposeOwnedArrays(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bytes.bin");
        try (var cache = new PersistentByteCache(file, 4, 1024)) {
            byte[] first = {1, 2, 3};
            cache.put("first", first);
            first[0] = 99;
            cache.put("second", new byte[] {4, 5, 6});
            cache.flush();
            assertArrayEquals(new byte[] {1, 2, 3}, cache.get("first"));
            assertTrue(cache.stats().diskHits() > 0);
            assertTrue(cache.stats().memoryBytes() <= 4);
            Arrays.fill(cache.get("first"), (byte) 0);
            assertArrayEquals(new byte[] {1, 2, 3}, cache.get("first"));
            assertEquals(2, cache.stats().memoryHits());
        }
        try (var cache = new PersistentByteCache(file, 4, 1024)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {1, 2, 3}, cache.get("first"));
            assertArrayEquals(new byte[] {4, 5, 6}, cache.get("second"));
        }
    }

    @Test
    void truncatedTailPreservesEarlierRecordsAndAcceptsNewWrites(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bytes.bin");
        try (var cache = new PersistentByteCache(file, 4, 1024)) {
            cache.put("first", new byte[] {1, 2, 3});
            cache.flush();
            cache.put("last", new byte[] {4, 5, 6});
        }
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(file) - 1);
        }
        try (var cache = new PersistentByteCache(file, 4, 1024)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {1, 2, 3}, cache.get("first"));
            assertNull(cache.get("last"));
            cache.put("new", new byte[] {7});
        }
        try (var cache = new PersistentByteCache(file, 4, 1024)) {
            cache.awaitReady();
            assertArrayEquals(new byte[] {7}, cache.get("new"));
        }
    }

    @Test
    void corruptionIsRejectedAndConcurrentWritesRemainReadable(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bytes.bin");
        try (var cache = new PersistentByteCache(file, 128, 16384);
                var threads = Executors.newFixedThreadPool(8)) {
            var jobs = new ArrayList<Future<?>>();
            for (int i = 0; i < 64; i++) {
                int value = i;
                jobs.add(threads.submit(() -> cache.put("key" + value, new byte[] {(byte) value})));
            }
            for (var job : jobs) {
                job.get();
            }
            cache.flush();
            for (int i = 0; i < 64; i++) {
                assertArrayEquals(new byte[] {(byte) i}, cache.get("key" + i));
            }
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        try (var cache = new PersistentByteCache(file, 128, 16384)) {
            cache.awaitReady();
            assertEquals(63, cache.stats().entries());
            assertTrue(cache.stats().failures() > 0);
        }
    }

    @Test
    void compactionBoundsDiskAndRetainsNewestRecords(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bytes.bin");
        try (var cache = new PersistentByteCache(file, 64, 128)) {
            cache.put("old", new byte[40]);
            cache.flush();
            cache.put("old", new byte[40]);
            cache.put("new", new byte[40]);
        }
        assertTrue(Files.size(file) <= 128);
        try (var cache = new PersistentByteCache(file, 64, 128)) {
            cache.awaitReady();
            assertArrayEquals(new byte[40], cache.get("new"));
        }
    }

    @Test
    void rawInputIsContentAddressedAcrossSameMetadataReplacement(@TempDir Path dir) throws Exception {
        Path archive = Files.write(dir.resolve("mod.jar"), new byte[] {1, 2, 3});
        var stamp = Files.getLastModifiedTime(archive);
        Path file = dir.resolve("raw.bin");
        try (var cache = new PersistentByteCache(file, 64, 4096);
                var hashes = new ArchiveFingerprints()) {
            var raw = new RawClassDiskCache(cache, hashes).forArchive(archive);
            hashes.hash(archive).join();
            byte[] input = {10, 20};
            raw.record("example/Raw.class", input);
            input[0] = 99;
            cache.flush();
            assertArrayEquals(new byte[] {10, 20}, raw.get("example/Raw.class"));
        }
        Files.write(archive, new byte[] {3, 2, 1});
        Files.setLastModifiedTime(archive, stamp);
        try (var cache = new PersistentByteCache(file, 64, 4096);
                var hashes = new ArchiveFingerprints()) {
            cache.awaitReady();
            var raw = new RawClassDiskCache(cache, hashes).forArchive(archive);
            hashes.hash(archive).join();
            assertNull(raw.get("example/Raw.class"));
        }
    }
}
