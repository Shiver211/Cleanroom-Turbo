package com.shiver.cleanroomturbo.runtime.classloader;

import com.shiver.cleanroomturbo.runtime.cache.ArchiveFingerprints;
import com.shiver.cleanroomturbo.runtime.cache.CacheFixtures;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/** 对真实整包缓存做独立预加载测量，不启动 Minecraft，不修改实例缓存。 */
public final class RawPreloadBenchmark {
    public static void main(String[] args) throws Exception {
        Path libraries = Path.of(args[0]);
        Path minecraft = Path.of(args[1]);
        Path copy = Path.of(args[2]);
        var urls = new ArrayList<URL>();
        for (String relative : new String[] {
            "top/outlands/foundation/0.19.11/foundation-0.19.11.jar",
            "com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar",
            "com/cleanroommc/cleanmix/0.7.2/cleanmix-0.7.2.jar"
        }) {
            urls.add(libraries.resolve(relative).toUri().toURL());
        }
        try (var files = Files.walk(libraries)) {
            for (Path file :
                    files.filter(p -> p.toString().endsWith(".jar")).sorted().toList()) {
                urls.add(file.toUri().toURL());
            }
        }
        try (var files = Files.walk(minecraft.resolve("mods"))) {
            for (Path file :
                    files.filter(p -> p.toString().endsWith(".jar")).sorted().toList()) {
                Path patched = minecraft.resolve("cache/bansoukou").resolve(file.getFileName());
                urls.add((Files.isRegularFile(patched) ? patched : file).toUri().toURL());
            }
        }
        try (var cache = CacheFixtures.openIndexed(copy, 512L * 1024 * 1024, 512L * 1024 * 1024);
                var hashes = new ArchiveFingerprints();
                var loader = new URLClassLoader(urls.toArray(URL[]::new), null)) {
            long started = System.nanoTime();
            cache.awaitReady();
            long indexed = System.nanoTime();
            for (URL url : urls) {
                CacheFixtures.hash(hashes, Path.of(url.toURI()));
            }
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var resources = new ConcurrentHashMap<String, byte[]>();
                index.preloadFrom(
                        cache, path -> CacheFixtures.hash(hashes, path).join(), resources, 512L * 1024 * 1024);
                long complete = System.nanoTime();
                System.out.println("BENCH loadMs=" + (indexed - started) / 1_000_000 + " validateAndPreloadMs="
                        + (complete - indexed) / 1_000_000 + " " + ArchiveResourceIndex.preloadStats());
                long again = System.nanoTime();
                // 使用已计算的内容指纹，测量顺序预加载本身的耗时。
                var second = new ConcurrentHashMap<String, byte[]>();
                index.preloadFrom(
                        cache, path -> CacheFixtures.hash(hashes, path).join(), second, 1024L * 1024 * 1024);
                System.out.println("BENCH preloadOnlyMs=" + (System.nanoTime() - again) / 1_000_000);
                if (!second.keySet().equals(resources.keySet())) {
                    throw new AssertionError("Second preload lost classes: " + second.size());
                }
                for (var entry : resources.entrySet()) {
                    byte[] other = second.get(entry.getKey());
                    if (other == entry.getValue() || !Arrays.equals(other, entry.getValue())) {
                        throw new AssertionError(entry.getKey());
                    }
                }
                System.out.println("BENCH storage=" + cache.stats());
                if (resources.size() < 50_000) {
                    throw new AssertionError("预加载覆盖过低: " + resources.size());
                }
            } finally {
                index.close();
            }
        }
    }
}
