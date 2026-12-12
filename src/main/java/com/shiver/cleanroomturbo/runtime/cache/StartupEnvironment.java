package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.agent.TurboConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** 与原模块 A 相同的模组目录和八份配置；JAR 使用实际内容指纹。 */
final class StartupEnvironment {
    private static final String[] CONFIGS = {
            "config/foamfix.cfg", "config/stellar_core.cfg", "config/loliasm.cfg", "config/fugue.cfg",
            "config/zenutils.cfg", "config/GCTCore/GCTMixin.cfg",
            "config/Universal Tweaks - Tweaks.cfg", "config/Universal Tweaks - Mod Integration.cfg"
    };
    private StartupEnvironment() {}

    static CompletableFuture<String> collect(ArchiveFingerprints fingerprints) {
        var values = new TreeMap<String, CompletableFuture<String>>();
        try {
            for (String directory : new String[]{"mods", "mods/1.12.2", "mods/submods"}) {
                Path path = Path.of(directory);
                if (!Files.isDirectory(path)) continue;
                try (var files = Files.list(path)) {
                    for (Path file : files.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".jar")).toList())
                        values.put(file.toString(), fingerprints.hash(file));
                }
            }
            for (String config : CONFIGS) {
                Path file = Path.of(config);
                values.put(config, Files.isRegularFile(file) ? fingerprints.hash(file) : CompletableFuture.completedFuture("missing"));
            }
        } catch (Exception e) {
            TurboConfig.warn("Startup environment fingerprint unavailable; keeping live transformation", e);
            return CompletableFuture.completedFuture("");
        }
        return CompletableFuture.allOf(values.values().toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            StringBuilder context = new StringBuilder("startup-environment-v1\n");
            for (var entry : values.entrySet()) {
                String hash = entry.getValue().join();
                if (hash == null) return "";
                context.append(entry.getKey()).append('=').append(hash).append('\n');
            }
            String hash = Sha256.of(context.toString().getBytes(StandardCharsets.UTF_8));
            if (TurboConfig.isDebug()) reportChanges(values, hash);
            return hash;
        });
    }

    // 只用于诊断：历史清单不参与当前环境的哈希计算和缓存判定。
    private static void reportChanges(Map<String, CompletableFuture<String>> values, String hash) {
        TurboConfig.debugLog("Startup environment: " + hash);
        try {
            Path file = Path.of(TurboConfig.getCacheDir(), "startup-environment.properties");
            var current = new Properties();
            values.forEach((name, value) -> current.setProperty(name, value.join()));
            if (Files.isRegularFile(file)) {
                var previous = new Properties();
                try (var reader = Files.newBufferedReader(file)) { previous.load(reader); }
                if (previous.equals(current)) return;
                var names = new TreeSet<>(previous.stringPropertyNames());
                names.addAll(current.stringPropertyNames());
                for (String name : names) {
                    String before = previous.getProperty(name, "missing"), after = current.getProperty(name, "missing");
                    if (before.equals(after)) continue;
                    String change = before.equals("missing") ? "added" : after.equals("missing") ? "removed" : "changed";
                    TurboConfig.debugLog("Startup environment " + change + ": " + name);
                }
            }
            Files.createDirectories(file.getParent());
            try (var writer = Files.newBufferedWriter(file)) { current.store(writer, "Cleanroom-Turbo debug fingerprints"); }
        } catch (IOException | RuntimeException e) {
            TurboConfig.debugLog("Environment comparison unavailable: " + e);
        }
    }
}
