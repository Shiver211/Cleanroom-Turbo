package com.shiver.cleanroomturbo.runtime.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class StartupEnvironmentRegressionTest {
    @Test void bothChainCachesKeepOnlyTheCurrentModVersion(@TempDir Path dir) throws Exception {
        Path mod = Files.createDirectories(dir.resolve("mods")).resolve("sample.jar");
        Path cache = dir.resolve("cache/cleanroom-turbo");
        String[] versions = {"a", "a", "b", "c", "a", "a"};
        for (int i = 0; i < versions.length; i++) {
            Files.writeString(mod, versions[i]);
            boolean reuse = i > 0 && versions[i].equals(versions[i - 1]);
            String env = launch(dir, "version-" + i, reuse ? "hit" : "miss").substring(4);
            for (String name : java.util.List.of("transform-segments.bin", "complete-transforms.bin")) {
                try (var in = new java.io.DataInputStream(Files.newInputStream(cache.resolve(name)))) {
                    assertEquals(0x43544243, in.readInt());
                    assertEquals(3, in.readInt());
                    in.skipNBytes(32);
                    assertEquals(env, java.util.HexFormat.of().formatHex(in.readNBytes(32)));
                    assertEquals("fixture", in.readUTF());
                    assertEquals(128, in.readInt());
                    in.skipNBytes(4 + 128);
                    assertEquals(-1, in.read(), name + " retained records from a previous launch");
                }
            }
        }
    }

    @Test void configurationAndModContentsInvalidateDespiteIdenticalMetadata(@TempDir Path dir) throws Exception {
        Path config = Files.createDirectories(dir.resolve("config")).resolve("fugue.cfg");
        Files.writeString(config, "old"); var stamp = Files.getLastModifiedTime(config);
        Path mod = Files.createDirectories(dir.resolve("mods/submods")).resolve("sample.jar");
        Files.writeString(mod, "old"); var modStamp = Files.getLastModifiedTime(mod);
        String first = launch(dir, "first");
        Files.writeString(config, "new"); Files.setLastModifiedTime(config, stamp);
        String changed = launch(dir, "config"); assertNotEquals(first, changed);
        Files.setLastModifiedTime(config, java.nio.file.attribute.FileTime.fromMillis(stamp.toMillis() + 5000));
        assertEquals(changed, launch(dir, "timestamp"));
        Files.writeString(mod, "new"); Files.setLastModifiedTime(mod, modStamp);
        assertNotEquals(changed, launch(dir, "mod"));
    }
    @Test void debugComparesFilesWithoutChangingCacheIdentity(@TempDir Path dir) throws Exception {
        Path config = Files.createDirectories(dir.resolve("config")).resolve("fugue.cfg");
        Path mod = Files.createDirectories(dir.resolve("mods")).resolve("first.jar");
        Files.writeString(config, "old");
        Files.writeString(mod, "fixture");
        String env = launch(dir, "normal");
        assertFalse(Files.exists(dir.resolve("cache/cleanroom-turbo/startup-environment.properties")));
        assertEquals(env, launch(dir, "debug-first"));
        Files.writeString(config, "new");
        Files.move(mod, mod.resolveSibling("second.jar"));
        assertNotEquals(env, launch(dir, "debug-second"));
        String log = Files.readString(dir.resolve("debug-second.log")).replace('\\', '/');
        assertTrue(log.contains("Startup environment changed: config/fugue.cfg"), log);
        assertTrue(log.contains("Startup environment removed: mods/first.jar"), log);
        assertTrue(log.contains("Startup environment added: mods/second.jar"), log);
    }
    private static String launch(Path dir, String phase, String... args) throws Exception {
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(java.io.File.pathSeparator, agent.toString(),
                Path.of(StartupEnvironmentProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        Path output = dir.resolve(phase + ".log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                "-Xmx128m", "-Dcleanroomturbo.debug=" + phase.startsWith("debug-"), "-javaagent:" + agent, "-cp", cp, StartupEnvironmentProbe.class.getName());
        builder.command().addAll(java.util.List.of(args));
        var process = builder.directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); fail("环境指纹探针超时"); }
        String log = Files.readString(output); assertEquals(0, process.exitValue(), log);
        return log.lines().filter(line -> line.startsWith("ENV ")).findFirst().orElseThrow();
    }
}
