package com.shiver.cleanroomturbo.runtime.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.shiver.cleanroomturbo.runtime.integration.RealJarPatchVerificationTest;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

class PersistentLaunchRegressionTest {
    @Test
    void builtAgentHitsAcrossFreshJvmsAndInvalidatesChangedRulesAndJarContents(@TempDir Path dir) throws Exception {
        verifyLaunches(dir, "url");
    }

    @Test
    void foundationLoaderHitsAcrossFreshJvmsAndInvalidatesChangedRulesAndJarContents(@TempDir Path dir)
            throws Exception {
        verifyLaunches(dir, "foundation");
    }

    private static void verifyLaunches(Path dir, String loader) throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            assertNotNull(game);
        }
        Path archive = dir.resolve("sample.jar");
        writeJar(archive, "old");
        var stamp = Files.getLastModifiedTime(archive);
        long size = Files.size(archive);
        String cold = launch("cold", dir, loader);
        assertTrue(cold.contains("PROBE cold transformHits=0 rawReads=1"), cold);
        String warm = launch("warm", dir, loader);
        assertTrue(warm.contains("PROBE warm transformHits=9 rawReads=0"), warm);
        String disabled = launch("disabled", dir, loader);
        assertTrue(disabled.contains("PROBE disabled transformHits=0 rawReads=1"), disabled);
        writeJar(archive, "new");
        assertEquals(size, Files.size(archive));
        Files.setLastModifiedTime(archive, stamp);
        String changed = launch("changed", dir, loader);
        assertTrue(changed.contains("PROBE changed transformHits=7 rawReads=1"), changed);
    }

    private static String launch(String phase, Path dir, String loader) throws Exception {
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(javaExecutable)) {
            javaExecutable = javaExecutable.resolveSibling("java");
        }
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(PersistentCacheProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        String libraries = System.getenv()
                .getOrDefault(
                        "CLEANROOM_TURBO_TEST_LIBS",
                        Path.of(System.getProperty("user.home"), "AppData", "Roaming", "PrismLauncher", "libraries")
                                .toString());
        Path output = dir.resolve(phase + ".log");
        var process = new ProcessBuilder(
                        javaExecutable.toString(),
                        "-Xmx256m",
                        "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                        "-Dcleanroomturbo.debug=true",
                        "-Dcleanroomturbo.deobf=false",
                        "-Dcleanroomturbo.discoverer=false",
                        "-Dcleanroomturbo.diskCache=" + !phase.equals("disabled"),
                        "-Dcleanroomturbo.eventbus=false",
                        "-Dcleanroomturbo.registry=false",
                        "-Dcleanroomturbo.resources=false",
                        "-cp",
                        cp,
                        PersistentCacheProbe.class.getName(),
                        phase,
                        dir.toString(),
                        libraries,
                        loader)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Probe timed out: " + Files.readString(output));
        }
        String log = Files.readString(output);
        assertEquals(0, process.exitValue(), log);
        if (!phase.equals("disabled")) {
            assertTrue(Files.notExists(dir.resolve("cache/runtime-stats-" + process.pid() + ".txt")));
            assertTrue(log.contains("Transform disk cache:"), log);
            assertFalse(log.contains("Persistent transform cache disabled for "), log);
        }
        return log;
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
    }

    private static void writeJar(Path archive, String field) throws Exception {
        byte[] bytes = PersistentCacheProbe.type("example/Raw", field, false);
        var crc = new CRC32();
        crc.update(bytes);
        try (var out = new JarOutputStream(Files.newOutputStream(archive))) {
            var entry = new JarEntry("example/Raw.class");
            entry.setTime(0);
            entry.setMethod(JarEntry.STORED);
            entry.setSize(bytes.length);
            entry.setCrc(crc.getValue());
            out.putNextEntry(entry);
            out.write(bytes);
            out.closeEntry();
        }
    }
}
