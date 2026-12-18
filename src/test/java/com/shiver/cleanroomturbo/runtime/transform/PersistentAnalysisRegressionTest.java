package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

class PersistentAnalysisRegressionTest {
    @Test
    void realActiniumFullRedirectIsCachedAcrossJvms(@TempDir Path dir) throws Exception {
        verify(dir, true);
    }

    @Test
    void realActiniumHelperLoadingReentersFoundationAndStillCachesAcrossJvms(@TempDir Path dir) throws Exception {
        verify(dir, true, true);
    }

    @Test
    void realActiniumAnalysisHitsAcrossJvmsAndRejectsChangedInput(@TempDir Path dir) throws Exception {
        verify(dir, false);
    }

    private static void verify(Path dir, boolean chain) throws Exception {
        verify(dir, chain, false);
    }

    private static void verify(Path dir, boolean chain, boolean reentrant) throws Exception {
        Path mod = Path.of(
                "D:/PrismLauncher/instances/GreedyCraft2-2.8.6-test5/minecraft/mods/Actinium-beta-0.1.1-9d3e046a.jar");
        Assumptions.assumeTrue(Files.isRegularFile(mod));
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(PersistentAnalysisProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        String libraries = System.getenv()
                .getOrDefault(
                        "CLEANROOM_TURBO_TEST_LIBS",
                        Path.of(System.getProperty("user.home"), "AppData/Roaming/PrismLauncher/libraries")
                                .toString());
        for (String phase : chain ? new String[] {"cold", "warm"} : new String[] {"cold", "warm", "changed"}) {
            Path output = dir.resolve(phase + ".log");
            var process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java.exe")
                                    .toString(),
                            "-Xmx512m",
                            "-Dfile.encoding=UTF-8",
                            "-Dstdout.encoding=UTF-8",
                            "-Dstderr.encoding=UTF-8",
                            "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                            "-Dcleanroomturbo.deobf=false",
                            "-Dcleanroomturbo.discoverer=false",
                            "-Dcleanroomturbo.classAnalysisCache=true",
                            "-Dcleanroomturbo.eventbus=false",
                            "-Dcleanroomturbo.registry=false",
                            "-Dcleanroomturbo.resources=false",
                            "-cp",
                            cp,
                            PersistentAnalysisProbe.class.getName(),
                            phase,
                            libraries,
                            mod.toString(),
                            reentrant ? "reentrant" : chain ? "chain" : "analysis")
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("扫描探针超时");
            }
            String log = new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains((chain ? "REDIRECT " : "ANALYSIS ") + phase), log);
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
    }
}
