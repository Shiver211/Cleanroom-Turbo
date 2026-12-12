package com.shiver.cleanroomturbo.runtime.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class StartupEnvironmentRegressionTest {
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
    private static String launch(Path dir, String phase) throws Exception {
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(java.io.File.pathSeparator, agent.toString(),
                Path.of(StartupEnvironmentProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        Path output = dir.resolve(phase + ".log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                "-Xmx128m", "-javaagent:" + agent, "-cp", cp, StartupEnvironmentProbe.class.getName())
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); fail("环境指纹探针超时"); }
        String log = Files.readString(output); assertEquals(0, process.exitValue(), log);
        return log.lines().filter(line -> line.startsWith("ENV ")).findFirst().orElseThrow();
    }
}
