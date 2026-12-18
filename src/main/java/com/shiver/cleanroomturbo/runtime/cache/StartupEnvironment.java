package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * Fingerprints mod JARs and tracked settings under {@code config/} for both transform caches.
 */
final class StartupEnvironment {
    private static final int MAX_CONFIG_DEPTH = 6;
    private static final long MAX_JSON_CONFIG_BYTES = 256L * 1024;
    private static final long MAX_OTHER_CONFIG_BYTES = 1024L * 1024;
    private static final Set<String> CONFIG_EXTENSIONS =
            Set.of(".cfg", ".toml", ".json", ".properties", ".ini", ".conf", ".yml", ".yaml");
    private static final Set<String> IGNORED_DIRECTORIES =
            Set.of("cache", "caches", "logs", "backup", "backups", "screenshots", ".git");

    private StartupEnvironment() {}

    static CompletableFuture<String> collect(ArchiveFingerprints fingerprints) {
        var modValues = new TreeMap<String, CompletableFuture<String>>();
        try {
            for (String directory : new String[] {"mods", "mods/1.12.2", "mods/submods"}) {
                Path path = Path.of(directory);
                if (!Files.isDirectory(path)) {
                    continue;
                }
                try (var files = Files.list(path)) {
                    for (Path file : files.filter(
                                    p -> Files.isRegularFile(p) && p.toString().endsWith(".jar"))
                            .toList()) {
                        modValues.put(normalizeKey(file), fingerprints.hash(file));
                    }
                }
            }
        } catch (Exception e) {
            TurboConfig.warn("Startup environment fingerprint unavailable; keeping live transformation", e);
            return CompletableFuture.completedFuture("");
        }

        CompletableFuture<Map<String, String>> configValues =
                CompletableFuture.supplyAsync(() -> scanConfigs(Path.of("config")), runnable -> {
                    Thread t = new Thread(runnable, "CleanroomTurbo-config-hash");
                    t.setDaemon(true);
                    t.start();
                });

        CompletableFuture<Void> allMods =
                CompletableFuture.allOf(modValues.values().toArray(CompletableFuture[]::new));
        return allMods.thenCombine(configValues, (ignored, configs) -> {
            if (configs == null) {
                return "";
            }
            var resolved = new TreeMap<String, String>(configs);
            for (var entry : modValues.entrySet()) {
                String hash = entry.getValue().join();
                if (hash == null) {
                    return "";
                }
                resolved.put(entry.getKey(), hash);
            }
            StringBuilder context = new StringBuilder("startup-environment-v3\n");
            context.append("turbo.speculativeTransforms=")
                    .append(TurboConfig.isSpeculativeTransformsEnabled())
                    .append('\n');
            if (!TurboConfig.getLiveTransformerRules().isEmpty()) {
                context.append("turbo.liveTransformers=")
                        .append(String.join(",", TurboConfig.getLiveTransformerRules()))
                        .append('\n');
            }
            for (var entry : resolved.entrySet()) {
                context.append(entry.getKey())
                        .append('=')
                        .append(entry.getValue())
                        .append('\n');
            }
            String hash = Sha256.of(context.toString().getBytes(StandardCharsets.UTF_8));
            if (TurboConfig.isDebug()) {
                reportChanges(resolved, hash);
            }
            return hash;
        });
    }

    static Map<String, String> scanConfigs(Path configRoot) {
        if (!Files.isDirectory(configRoot)) {
            return Collections.emptyMap();
        }
        var result = new TreeMap<String, String>();
        boolean[] failed = {false};
        try {
            Files.walkFileTree(
                    configRoot, EnumSet.noneOf(FileVisitOption.class), MAX_CONFIG_DEPTH, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(configRoot)) {
                                Path name = dir.getFileName();
                                if (name != null
                                        && IGNORED_DIRECTORIES.contains(
                                                name.toString().toLowerCase(Locale.ROOT))) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (!attrs.isRegularFile()) {
                                return FileVisitResult.CONTINUE;
                            }
                            String rel = "config/" + normalizeKey(configRoot.relativize(file));
                            if (!isTrackedConfig(rel, attrs.size())) {
                                return FileVisitResult.CONTINUE;
                            }
                            String hash = hashStable(file, rel, attrs);
                            if (hash == null) {
                                failed[0] = true;
                                return FileVisitResult.TERMINATE;
                            }
                            result.put(rel, hash);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            String rel = "config/" + normalizeKey(configRoot.relativize(file));
                            if (isTrackedConfigName(rel)) {
                                TurboConfig.debugLog("Could not read tracked config " + rel + ": " + exc);
                                failed[0] = true;
                                return FileVisitResult.TERMINATE;
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (Exception e) {
            TurboConfig.warn("Config directory fingerprint unavailable; keeping live transformation", e);
            return null;
        }
        return failed[0] ? null : result;
    }

    static boolean isTrackedConfig(String relativePath, long sizeBytes) {
        if (sizeBytes < 0 || !isTrackedConfigName(relativePath)) {
            return false;
        }
        String lower = relativePath.toLowerCase(Locale.ROOT);
        long limit = lower.endsWith(".json") ? MAX_JSON_CONFIG_BYTES : MAX_OTHER_CONFIG_BYTES;
        return sizeBytes <= limit;
    }

    private static boolean isTrackedConfigName(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        if (lower.equals("config/neofontrender-ui-enhancements.toml")) {
            return false;
        }
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot < lower.lastIndexOf('/')) {
            return false;
        }
        String ext = lower.substring(dot);
        if (!CONFIG_EXTENSIONS.contains(ext)) {
            return false;
        }

        int slash = lower.lastIndexOf('/');
        String fileName = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (fileName.equals("bookmarks.ini")
                || fileName.equals("bookmarks.json")
                || fileName.equals("worldsettings.cfg")
                || fileName.contains("history")
                || fileName.contains("notifications")
                || fileName.contains("timings")) {
            return false;
        }
        String[] parts = lower.split("/");
        for (int i = 1; i < parts.length - 1; i++) {
            if (IGNORED_DIRECTORIES.contains(parts[i])) {
                return false;
            }
        }
        return true;
    }

    private static String hashStable(Path file, String relativePath, BasicFileAttributes before) {
        try {
            String hash = ConfigFingerprint.hash(relativePath, Files.readAllBytes(file));
            BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class);
            if (before.size() == after.size()
                    && before.lastModifiedTime().equals(after.lastModifiedTime())
                    && Objects.equals(before.fileKey(), after.fileKey())) {
                return hash;
            }
            return null;
        } catch (Exception e) {
            TurboConfig.debugLog("Could not fingerprint config " + file + ": " + e);
            return null;
        }
    }

    private static String normalizeKey(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static void reportChanges(Map<String, String> values, String hash) {
        TurboConfig.debugLog("Startup environment: " + hash + " (tracked=" + values.size() + ")");
        try {
            Path file = Path.of(TurboConfig.getCacheDir(), "startup-environment.properties");
            var current = new Properties();
            current.putAll(values);
            if (Files.isRegularFile(file)) {
                var previous = new Properties();
                try (var reader = Files.newBufferedReader(file)) {
                    previous.load(reader);
                }
                if (previous.equals(current)) {
                    return;
                }
                var names = new TreeSet<>(previous.stringPropertyNames());
                names.addAll(current.stringPropertyNames());
                for (String name : names) {
                    String before = previous.getProperty(name, "missing");
                    String after = current.getProperty(name, "missing");
                    if (before.equals(after)) {
                        continue;
                    }
                    String change =
                            before.equals("missing") ? "added" : after.equals("missing") ? "removed" : "changed";
                    TurboConfig.debugLog("Startup environment " + change + ": " + name);
                }
            }
            Files.createDirectories(file.getParent());
            try (var writer = Files.newBufferedWriter(file)) {
                current.store(writer, "Cleanroom-Turbo debug fingerprints");
            }
        } catch (IOException | RuntimeException e) {
            TurboConfig.debugLog("Environment comparison unavailable: " + e);
        }
    }
}
