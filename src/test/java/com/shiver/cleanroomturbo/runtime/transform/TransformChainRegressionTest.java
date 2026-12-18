package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.shiver.cleanroomturbo.runtime.cache.StartupLifecycleProbe;
import com.shiver.cleanroomturbo.runtime.integration.RealJarPatchVerificationTest;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

class TransformChainRegressionTest {
    @Test
    void defaultSkipsWholePipelineAndReplaysStateAcrossJvms(@TempDir Path dir) throws Exception {
        completeProbe(dir, true);
    }

    @Test
    void optOutKeepsUnknownSideEffectsAndChecksMappedRules(@TempDir Path dir) throws Exception {
        completeProbe(dir, false);
    }

    private void completeProbe(Path dir, boolean speculative) throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            assertNotNull(game);
        }
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(CompleteTransformProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        String libraries = System.getenv()
                .getOrDefault(
                        "CLEANROOM_TURBO_TEST_LIBS",
                        Path.of(System.getProperty("user.home"), "AppData/Roaming/PrismLauncher/libraries")
                                .toString());
        for (String phase : new String[] {"cold", "warm"}) {
            Path output = dir.resolve("complete-" + phase + ".log");
            var builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                    "-Xmx256m",
                    "-Dfile.encoding=UTF-8",
                    "-Dstdout.encoding=UTF-8",
                    "-Dstderr.encoding=UTF-8",
                    "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                    "-cp",
                    cp,
                    CompleteTransformProbe.class.getName(),
                    phase,
                    dir.toString(),
                    libraries,
                    Boolean.toString(speculative));
            if (!speculative) {
                builder.command().add(1, "-Dcleanroomturbo.speculativeTransforms=false");
            }
            var process = builder.redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("整链缓存探针超时");
            }
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains("COMPLETE " + phase), log);
            if (phase.equals("warm")) {
                assertTrue(log.contains("DEOBF_REPLAY unmapped=fast mapped=live scope=restored"), log);
            }
            for (String file : new String[] {
                "raw-classes.bin",
                "pure-transforms.bin",
                "transform-segments.bin",
                "complete-transforms.bin",
                "discovery-classes.bin"
            }) {
                assertTrue(Files.isRegularFile(dir.resolve("cache").resolve(file)), file);
            }
        }
    }

    @Test
    void availableReleasesStartupStorageAndOwnedRawArrays(@TempDir Path dir) throws Exception {
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(StartupLifecycleProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        Path output = dir.resolve("lifecycle.log");
        var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                        "-Xmx256m",
                        "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                        "-cp",
                        cp,
                        StartupLifecycleProbe.class.getName(),
                        dir.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        if (!process.waitFor(35, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("启动缓存回收超时");
        }
        String log = Files.readString(output);
        assertEquals(0, process.exitValue(), log);
        assertTrue(log.contains("LIFECYCLE released"), log);
        assertTrue(Files.notExists(dir.resolve("cache/runtime-stats-" + process.pid() + ".txt")));
    }

    @Test
    void realDispatcherCachesSegmentsAcrossJvmsAndKeepsStateAndRules(@TempDir Path dir) throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            assertNotNull(game);
        }
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(TransformChainProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        String libraries = System.getenv()
                .getOrDefault(
                        "CLEANROOM_TURBO_TEST_LIBS",
                        Path.of(System.getProperty("user.home"), "AppData/Roaming/PrismLauncher/libraries")
                                .toString());
        for (String phase : new String[] {"cold", "warm"}) {
            Path output = dir.resolve(phase + ".log");
            var process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java.exe")
                                    .toString(),
                            "-Xmx256m",
                            "-Dfile.encoding=UTF-8",
                            "-Dstdout.encoding=UTF-8",
                            "-Dstderr.encoding=UTF-8",
                            "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                            "-Dcleanroomturbo.deobf=false",
                            "-Dcleanroomturbo.discoverer=false",
                            "-Dcleanroomturbo.classBytesPreload=false",
                            "-Dcleanroomturbo.eventbus=false",
                            "-Dcleanroomturbo.registry=false",
                            "-Dcleanroomturbo.resources=false",
                            "-cp",
                            cp,
                            TransformChainProbe.class.getName(),
                            phase,
                            dir.toString(),
                            libraries)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("转换链探针超时");
            }
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains("CHAIN " + phase + " hits=" + (phase.equals("cold") ? 0 : 4)), log);
        }
    }

    @Test
    void liveTransformersExclusionKeepsMatchingTransformerLiveAcrossJvms(@TempDir Path dir) throws Exception {
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                location(DelegatedLegacyProbe.class),
                location(ClassReader.class),
                location(ClassNode.class));
        for (String phase : new String[] {"cold", "warm"}) {
            Path output = dir.resolve("live-exclusion-" + phase + ".log");
            var process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java.exe")
                                    .toString(),
                            "-Xmx256m",
                            "-Dfile.encoding=UTF-8",
                            "-Dstdout.encoding=UTF-8",
                            "-Dstderr.encoding=UTF-8",
                            "-Dcleanroomturbo.liveTransformers=fixture.Observer*",
                            "-javaagent:" + agent + "=cacheDir=" + dir.resolve("cache"),
                            "-cp",
                            cp,
                            DelegatedLegacyProbe.class.getName(),
                            phase,
                            dir.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("liveTransformers 探针超时");
            }
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains("LIVE_EXCLUSION " + phase + " OK"), log);
            assertTrue(log.contains("Live transformer exclusions: [fixture.Observer*]"), log);
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
    }
}
