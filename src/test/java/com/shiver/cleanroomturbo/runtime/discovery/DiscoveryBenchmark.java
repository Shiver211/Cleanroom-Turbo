package com.shiver.cleanroomturbo.runtime.discovery;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.ArchiveFingerprints;
import com.shiver.cleanroomturbo.runtime.cache.CacheFixtures;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Runs against read-only mod JARs with an isolated cache, without launching the game. */
public final class DiscoveryBenchmark {
    public static void main(String[] args) throws Exception {
        Path libraries = Path.of(args[0]);
        Path mods = Path.of(args[1]);
        Path cacheFile = Path.of(args[2]);
        var urls = new ArrayList<URL>();
        urls.add(libraries
                .resolve("com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar")
                .toUri()
                .toURL());
        try (var files = Files.walk(libraries)) {
            for (var file : files.filter(f -> f.toString().endsWith(".jar")).toList()) {
                urls.add(file.toUri().toURL());
            }
        }
        List<File> jars;
        try (var files = Files.list(mods)) {
            jars = files.filter(p -> p.toString().endsWith(".jar"))
                    .sorted()
                    .map(Path::toFile)
                    .toList();
        }
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
                var hashes = new ArchiveFingerprints()) {
            var reader = ForgeDiscoveryReader.bind(loader);
            if (!DiscoveryClassCache.supports(reader)) {
                throw new AssertionError("Unexpected parser");
            }
            CompletableFuture.allOf(jars.stream()
                            .map(f -> CacheFixtures.hash(hashes, f.toPath()))
                            .toArray(CompletableFuture[]::new))
                    .join();
            var reference = run(jars, reader, null);
            for (int pass = 0; pass < 4; pass++) {
                try (var cache = CacheFixtures.open(cacheFile, 64L << 20, 128L << 20)) {
                    cache.awaitReady();
                    if (!reference.equals(run(jars, reader, new DiscoveryClassCache.Store(cache, hashes)))) {
                        throw new AssertionError("Warm results differ");
                    }
                    System.out.println(cache.stats());
                }
                if (!reference.equals(run(jars, reader, null))) {
                    throw new AssertionError("Baseline drift");
                }
            }
        }
    }

    private static List<Integer> run(List<File> files, ForgeDiscoveryReader reader, DiscoveryClassCache.Store store)
            throws Exception {
        long start = System.nanoTime();
        var scans = new ArrayList<Future<ModDiscoveryRuntimeHelper.PreScannedJar>>();
        var results = new ArrayList<Integer>();
        try (var pool = Executors.newFixedThreadPool(TurboConfig.getDiscovererThreads())) {
            for (var file : files) {
                scans.add(pool.submit(() -> ModDiscoveryRuntimeHelper.scanSingleJar(file, reader, store)));
            }
            for (var scan : scans) {
                var result = scan.get();
                results.add(result == null ? -1 : result.entries.size());
            }
        }
        System.out.printf(
                Locale.ROOT,
                "scan cache=%b ms=%.1f jars=%d fallback=%d classes=%d%n",
                store != null,
                (System.nanoTime() - start) / 1e6,
                results.size(),
                Collections.frequency(results, -1),
                results.stream().mapToInt(Integer::intValue).filter(n -> n > 0).sum());
        return results;
    }
}
