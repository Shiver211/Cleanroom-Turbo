package com.shiver.cleanroomturbo.runtime.classloader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.runtime.cache.CacheFixtures;
import com.shiver.cleanroomturbo.runtime.cache.PersistentCacheProbe;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RawClassPreloaderTest {
    @Test
    void preloadsOnlyTheCurrentSourceAndPreservesExistingArrays(@TempDir Path dir) throws Exception {
        byte[] first = PersistentCacheProbe.type("example/Raw", "first", false);
        byte[] later = PersistentCacheProbe.type("example/Raw", "later", false);
        Path a = jar(dir.resolve("a.jar"), Map.of("example/Raw.class", first, "example/Other.class", first));
        Path b = jar(dir.resolve("b.jar"), Map.of("example/Raw.class", later));
        try (var cache = CacheFixtures.open(dir.resolve("raw.bin"), 1, 1024 * 1024);
                var loader = new URLClassLoader(
                        new URL[] {a.toUri().toURL(), b.toUri().toURL()}, null)) {
            cache.awaitReady();
            CacheFixtures.put(cache, Sha256.of(a) + "/example/Raw.class", first);
            CacheFixtures.put(cache, Sha256.of(a) + "/example/Other.class", first);
            CacheFixtures.put(cache, Sha256.of(b) + "/example/Raw.class", later);
            CacheFixtures.flush(cache);
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                byte[] existing = {1};
                publicCache.put("example.Other", existing);
                index.preloadFrom(cache, RawClassPreloaderTest::hash, publicCache, 1024 * 1024);
                assertArrayEquals(first, publicCache.get("example.Raw"));
                assertSame(existing, publicCache.get("example.Other"));
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "example/Raw.class", "example.Raw", true, publicCache);
                assertSame(publicCache.get("example.Raw"), resolved.bytes);
                assertEquals(0, index.classCacheStats().reads());
                publicCache.get("example.Raw")[0] = 0;
                var fresh = new ConcurrentHashMap<String, byte[]>();
                index.preloadFrom(cache, RawClassPreloaderTest::hash, fresh, 1024 * 1024);
                assertArrayEquals(first, fresh.get("example.Raw"));
            } finally {
                index.close();
            }
        }
    }

    @Test
    void changedArchivesAndEarlierLiveDirectoriesAreNotPreloaded(@TempDir Path dir) throws Exception {
        byte[] bytes = PersistentCacheProbe.type("example/Raw", "first", false);
        Path archive = jar(dir.resolve("source.jar"), Map.of("example/Raw.class", bytes));
        try (var cache = CacheFixtures.open(dir.resolve("raw.bin"), 1, 1024 * 1024)) {
            cache.awaitReady();
            CacheFixtures.put(cache, Sha256.of(archive) + "/example/Raw.class", bytes);
            CacheFixtures.flush(cache);
            jar(archive, Map.of("example/Raw.class", PersistentCacheProbe.type("example/Raw", "later", false)));
            try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
                ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
                var index = ArchiveResourceIndex.forLoader(loader);
                try {
                    var publicCache = new ConcurrentHashMap<String, byte[]>();
                    index.preloadFrom(cache, RawClassPreloaderTest::hash, publicCache, 1024 * 1024);
                    assertTrue(publicCache.isEmpty());
                } finally {
                    index.close();
                }
            }
            Path live = Files.createDirectory(dir.resolve("classes"));
            CacheFixtures.put(cache, Sha256.of(archive) + "/example/Raw.class", bytes);
            CacheFixtures.flush(cache);
            try (var loader = new URLClassLoader(
                    new URL[] {live.toUri().toURL(), archive.toUri().toURL()}, null)) {
                ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
                var index = ArchiveResourceIndex.forLoader(loader);
                try {
                    var publicCache = new ConcurrentHashMap<String, byte[]>();
                    index.preloadFrom(cache, RawClassPreloaderTest::hash, publicCache, 1024 * 1024);
                    assertTrue(publicCache.isEmpty());
                } finally {
                    index.close();
                }
            }
        }
    }

    @Test
    void respectsMultiReleaseSelectionSignaturesAndMemoryBudget(@TempDir Path dir) throws Exception {
        byte[] base = PersistentCacheProbe.type("example/Raw", "base", false);
        byte[] versioned = PersistentCacheProbe.type("example/Raw", "versioned", false);
        Path archive = dir.resolve("multi.jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        try (var out = new JarOutputStream(Files.newOutputStream(archive), manifest)) {
            for (var entry : Map.of("example/Raw.class", base, "META-INF/versions/21/example/Raw.class", versioned)
                    .entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        Path signed = jar(
                dir.resolve("signed.jar"), Map.of("example/Signed.class", base, "META-INF/TEST.SF", new byte[] {1}));
        try (var cache = CacheFixtures.open(dir.resolve("raw.bin"), 1, 1024 * 1024);
                var loader = new URLClassLoader(
                        new URL[] {archive.toUri().toURL(), signed.toUri().toURL()}, null)) {
            cache.awaitReady();
            CacheFixtures.put(cache, Sha256.of(archive) + "/example/Raw.class", base);
            CacheFixtures.put(cache, Sha256.of(archive) + "/META-INF/versions/21/example/Raw.class", versioned);
            CacheFixtures.put(cache, Sha256.of(signed) + "/example/Signed.class", base);
            CacheFixtures.flush(cache);
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                index.preloadFrom(cache, RawClassPreloaderTest::hash, publicCache, versioned.length - 1);
                assertTrue(publicCache.isEmpty());
                index.preloadFrom(cache, RawClassPreloaderTest::hash, publicCache, versioned.length);
                assertArrayEquals(versioned, publicCache.get("example.Raw"));
                assertFalse(publicCache.containsKey("example.Signed"));
            } finally {
                index.close();
            }
        }
    }

    private static String hash(Path path) {
        try {
            return Sha256.of(path);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Path jar(Path path, Map<String, byte[]> entries) throws Exception {
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return path;
    }
}
