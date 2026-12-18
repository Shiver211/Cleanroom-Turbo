package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** 验证延迟清理只释放预加载的数组，保留外部数组。 */
public final class StartupLifecycleProbe {
    private enum Stage {
        AVAILABLE
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Path archive = dir.resolve("raw.jar");
        byte[] raw = PersistentCacheProbe.type("example/Raw", "value", false);
        try (var out = new JarOutputStream(Files.newOutputStream(archive))) {
            out.putNextEntry(new JarEntry("example/Raw.class"));
            out.write(raw);
            out.closeEntry();
        }
        var resourceCache = new ConcurrentHashMap<String, byte[]>();
        byte[] external = {1};
        resourceCache.put("example.External", external);
        var cache = RuntimeDiskCaches.chains();
        cache.awaitReady();
        cache.put("sample", raw);
        cache.flush();
        var rawCache = RuntimeDiskCaches.rawBytes();
        rawCache.awaitReady();
        rawCache.put(RuntimeDiskCaches.archiveHash(archive) + "/example/Raw.class", raw);
        rawCache.flush();
        try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs(), resourceCache);
            RuntimeDiskCaches.awaitPreload(ArchiveResourceIndex.forLoader(loader));
            if (!resourceCache.containsKey("example.Raw")) {
                throw new AssertionError("Raw preload missing");
            }
            long start = System.nanoTime();
            RuntimeDiskCaches.onLoaderState(Stage.AVAILABLE);
            while (RuntimeDiskCaches.chains() != null
                    && TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 10) {
                Thread.sleep(50);
            }
            if (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
                throw new AssertionError("Released too early");
            }
            // state 先置空，等待最后的后台 flush 和内存清理完成。
            while (cache.stats().memoryBytes() != 0 && TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 13) {
                Thread.sleep(50);
            }
            if (RuntimeDiskCaches.chains() != null
                    || cache.stats().memoryBytes() != 0
                    || rawCache.stats().memoryBytes() != 0) {
                throw new AssertionError("Startup storage was not released");
            }
            if (resourceCache.containsKey("example.Raw") || resourceCache.get("example.External") != external) {
                throw new AssertionError("Preloaded array ownership was not released correctly");
            }
            System.out.println("LIFECYCLE released");
        }
    }
}
