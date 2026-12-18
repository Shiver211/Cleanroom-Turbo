package com.shiver.cleanroomturbo.runtime.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StartupEnvironmentRegressionTest {
    @Test
    void generatedConfigChangesReuseBothCachesAcrossLaunches(@TempDir Path dir) throws Exception {
        Path config = Files.createDirectories(dir.resolve("config"));
        Path splash = config.resolve("splash.properties");
        Path entities = config.resolve("xaerominimap_entities.json");
        Path amulet = Files.createDirectories(config.resolve("astralsorcery")).resolve("amulet_enchantments.cfg");
        Path ui = config.resolve("neofontrender-ui-enhancements.toml");
        String cfg =
                "# Configuration file\ndata {\n    # [default: a,b]\n    S:data <\n        a\n        b\n    >\n}\n";
        Files.writeString(splash, "#Sun Dec 13 12:00:00 CST 2026\nenabled=true\nrotate=false\n");
        Files.writeString(entities, "{\"list\":[{\"a\":1,\"b\":2}],\"name\":\"root\"}");
        Files.writeString(amulet, cfg);
        String first = launch(dir, "initial", "miss");

        Files.writeString(splash, "#Sun Dec 13 12:01:00 CST 2026\r\nrotate=false\r\nenabled=true\r\n");
        Files.writeString(entities, "{ \"name\":\"root\", \"list\":[{\"b\":2, \"a\":1}] }");
        Files.writeString(amulet, cfg.replace("default: a,b", "default: b,a"));
        Files.writeString(ui, "[mainMenu.continueGame]\nlastIdentifier = \"World A\"\nenabled = true\n");
        assertEquals(first, launch(dir, "rewritten", "hit"));

        Files.writeString(ui, "[cursor]\nenabled = false\n");
        assertEquals(first, launch(dir, "ui-changed", "hit"));
        Files.delete(ui);
        assertEquals(first, launch(dir, "ui-removed", "hit"));
        Files.writeString(splash, "enabled=false\nrotate=false\n");
        assertNotEquals(first, launch(dir, "setting", "miss"));
    }

    @Test
    void valuesAndOrderSensitiveDataStillInvalidate(@TempDir Path dir) throws Exception {
        String cfg = "# Configuration file\ndata {\n    S:data <\n        #one\n        two\n    >\n}\n";
        assertChange(dir, "list.cfg", cfg, cfg.replace("#one", "#other"));
        assertChange(dir, "custom.cfg", "#one", "#two");
        assertChange(dir, "splash.properties", "enabled=true", "enabled=false");
        assertChange(dir, "test.properties", "k=a\\\n#one", "k=a\\\n#two");
        assertChange(dir, "test.properties", "k=a\\u12xy", "k=a\\u12xz");
        assertChange(dir, "mod.json", "[1,2]", "[2,1]");
        assertChange(dir, "mod.json", "{\"n\":0}", "{\"n\":0.0}");
        assertChange(dir, "mod.json", "{\"k\":\"a:b\"}", "{\"k:a\":\"b\"}");
        assertChange(dir, "mod.json", "{\"a\":1}", "{1:an1;}");
        assertChange(dir, "mod.json", "{\"k\":true}", "{\"k\":false}");
        assertChange(dir, "mod.json", "{\"k\":1}", "{\"k\":\"1\"}");
        assertChange(dir, "mod.json", "{\"k\":1,\"k\":2}", "{\"k\":3,\"k\":2}");
        assertChange(dir, "mod.json", "{} first", "{} second");
        String field = "lastIdentifier = \"A\"";
        Files.createDirectories(dir.resolve("custom_mod"));
        assertChange(dir, "custom_mod/neofontrender-ui-enhancements.toml", "enabled = true", "enabled = false");
        assertChange(
                dir,
                "other.toml",
                "[mainMenu.continueGame]\n" + field,
                "[mainMenu.continueGame]\nlastIdentifier = \"B\"");
    }

    private static void assertChange(Path dir, String name, String before, String after) throws Exception {
        Files.writeString(dir.resolve(name), before);
        var initial = StartupEnvironment.scanConfigs(dir);
        assertNotNull(initial);
        assertTrue(initial.containsKey("config/" + name));
        Files.writeString(dir.resolve(name), after);
        var changed = StartupEnvironment.scanConfigs(dir);
        assertNotNull(changed);
        assertNotEquals(initial, changed, name);
    }

    @Test
    void bothChainCachesKeepOnlyTheCurrentModVersion(@TempDir Path dir) throws Exception {
        Path mod = Files.createDirectories(dir.resolve("mods")).resolve("sample.jar");
        Path cache = dir.resolve("cache/cleanroom-turbo");
        String[] versions = {"a", "a", "b", "c", "a", "a"};
        for (int i = 0; i < versions.length; i++) {
            Files.writeString(mod, versions[i]);
            boolean reuse = i > 0 && versions[i].equals(versions[i - 1]);
            String env = launch(dir, "version-" + i, reuse ? "hit" : "miss").substring(4);
            for (String name : List.of("transform-segments.bin", "complete-transforms.bin")) {
                try (var in = new DataInputStream(Files.newInputStream(cache.resolve(name)))) {
                    assertEquals(0x43544243, in.readInt());
                    assertEquals(3, in.readInt());
                    in.skipNBytes(32);
                    assertEquals(env, HexFormat.of().formatHex(in.readNBytes(32)));
                    assertEquals("fixture", in.readUTF());
                    assertEquals(128, in.readInt());
                    in.skipNBytes(4 + 128);
                    assertEquals(-1, in.read(), name + " retained records from a previous launch");
                }
            }
        }
    }

    @Test
    void configurationAndModContentsInvalidateDespiteIdenticalMetadata(@TempDir Path dir) throws Exception {
        Path config = Files.createDirectories(dir.resolve("config")).resolve("fugue.cfg");
        Files.writeString(config, "old");
        var stamp = Files.getLastModifiedTime(config);
        Path mod = Files.createDirectories(dir.resolve("mods/submods")).resolve("sample.jar");
        Files.writeString(mod, "old");
        var modStamp = Files.getLastModifiedTime(mod);
        String first = launch(dir, "first");
        Files.writeString(config, "new");
        Files.setLastModifiedTime(config, stamp);
        String changed = launch(dir, "config");
        assertNotEquals(first, changed);
        Files.setLastModifiedTime(config, FileTime.fromMillis(stamp.toMillis() + 5000));
        assertEquals(changed, launch(dir, "timestamp"));
        Files.writeString(mod, "new");
        Files.setLastModifiedTime(mod, modStamp);
        assertNotEquals(changed, launch(dir, "mod"));
    }

    @Test
    void debugComparesFilesWithoutChangingCacheIdentity(@TempDir Path dir) throws Exception {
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

    @Test
    void arbitraryThirdPartyConfigsInvalidateAndVolatileFilesAreIgnored(@TempDir Path dir) throws Exception {
        Path toml = Files.createDirectories(dir.resolve("config/custom_mod")).resolve("core.toml");
        Path json = dir.resolve("config/actinium-options.json");
        Path worldSettings = Files.createDirectories(dir.resolve("config/jei")).resolve("worldSettings.cfg");
        Path history = dir.resolve("config/ae2_recent_search_history.json");
        Path timings = dir.resolve("config/cleanroom_load_timings.dat");
        Path quest = Files.createDirectories(dir.resolve("config/quests")).resolve("chapter.snbt");
        Path cacheCfg = Files.createDirectories(dir.resolve("config/cache")).resolve("temp.cfg");
        Path hugeJson = Files.createDirectories(dir.resolve("config/machinery")).resolve("huge.json");

        Files.writeString(toml, "enabled = true\n");
        Files.writeString(json, "{\"fast\":true}");
        Files.writeString(worldSettings, "overlay=true");
        Files.writeString(history, "[\"iron\"]");
        Files.writeString(timings, "123");
        Files.writeString(quest, "{id: 1}");
        Files.writeString(cacheCfg, "cached=1");
        Files.write(hugeJson, new byte[300 * 1024]);

        String base = launch(dir, "base");

        // Mutating volatile / non-config / oversized-json files must NOT invalidate cache.
        Files.writeString(worldSettings, "overlay=false");
        Files.writeString(history, "[\"gold\"]");
        Files.writeString(timings, "456");
        Files.writeString(quest, "{id: 2}");
        Files.writeString(cacheCfg, "cached=2");
        Files.write(hugeJson, new byte[310 * 1024]);
        assertEquals(base, launch(dir, "volatile-unchanged"));

        // Mutating any arbitrary third-party TOML / JSON / properties config MUST invalidate cache.
        Files.writeString(toml, "enabled = false\n");
        String afterToml = launch(dir, "after-toml");
        assertNotEquals(base, afterToml);

        Files.writeString(json, "{\"fast\":false}");
        String afterJson = launch(dir, "after-json");
        assertNotEquals(afterToml, afterJson);

        Path addedProp = dir.resolve("config/new_mod.properties");
        Files.writeString(addedProp, "patch=true\n");
        String afterAdd = launch(dir, "after-add");
        assertNotEquals(afterJson, afterAdd);
    }

    @Test
    void parallelConfigScanMatchesDeterministicHashes(@TempDir Path dir) throws Exception {
        Path configDir = Files.createDirectories(dir.resolve("config"));
        for (int i = 0; i < 32; i++) {
            Files.writeString(configDir.resolve("mod_" + i + ".cfg"), "enabled=" + (i % 2 == 0) + "\nvalue=" + i);
        }
        var first = StartupEnvironment.scanConfigs(configDir);
        var second = StartupEnvironment.scanConfigs(configDir);
        assertNotNull(first);
        assertEquals(32, first.size());
        assertEquals(first, second);
        // Verify sorted TreeMap ordering and content sensitivity.
        Files.writeString(configDir.resolve("mod_17.cfg"), "enabled=false\nvalue=999");
        var mutated = StartupEnvironment.scanConfigs(configDir);
        assertNotNull(mutated);
        assertNotEquals(first.get("config/mod_17.cfg"), mutated.get("config/mod_17.cfg"));
        assertEquals(first.get("config/mod_0.cfg"), mutated.get("config/mod_0.cfg"));
    }

    @Test
    void linkedModsDirectoryInvalidatesEnvironmentAcrossJvms(@TempDir Path dir) throws Exception {
        Path realMods = Files.createDirectories(dir.resolve("real-mods"));
        Path instanceDir = Files.createDirectories(dir.resolve("instance"));
        Path modsLink = instanceDir.resolve("mods");
        createDirectoryLink(modsLink, realMods);

        Path jar = realMods.resolve("sample.jar");
        Files.writeString(jar, "version-one");
        String first = launch(instanceDir, "linked-first", "miss");
        assertFalse(first.isEmpty(), "Linked mods directory should produce a valid environment fingerprint");

        // Unchanged JAR inside the linked mods directory must reuse both transform caches.
        assertEquals(first, launch(instanceDir, "linked-same", "hit"));

        // Replacing the JAR inside the linked mods directory must invalidate both transform caches across JVMs.
        Files.writeString(jar, "version-two");
        String second = launch(instanceDir, "linked-second", "miss");
        assertFalse(second.isEmpty());
        assertNotEquals(
                first,
                second,
                "Updating a JAR inside a symlinked/junctioned mods directory must invalidate StartupEnvironment");
    }

    private static void createDirectoryLink(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                throw e;
            }
            // Fall back to an NTFS directory junction when Windows Developer Mode / admin symlink privilege is absent.
            var process = new ProcessBuilder(
                            "cmd",
                            "/c",
                            "mklink",
                            "/J",
                            link.toAbsolutePath().toString(),
                            target.toAbsolutePath().toString())
                    .redirectErrorStream(true)
                    .start();
            String out = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), "mklink /J failed: " + out);
        }
    }

    private static String launch(Path dir, String phase, String... args) throws Exception {
        Path agent = Path.of("build/libs/cleanroom-turbo.jar").toAbsolutePath();
        String cp = String.join(
                File.pathSeparator,
                agent.toString(),
                Path.of(StartupEnvironmentProbe.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI())
                        .toString());
        Path output = dir.resolve(phase + ".log");
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                "-Xmx128m",
                "-Dcleanroomturbo.debug=" + phase.startsWith("debug-"),
                "-javaagent:" + agent,
                "-cp",
                cp,
                StartupEnvironmentProbe.class.getName());
        builder.command().addAll(List.of(args));
        var process = builder.directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("环境指纹探针超时");
        }
        String log = Files.readString(output);
        assertEquals(0, process.exitValue(), log);
        return log.lines().filter(line -> line.startsWith("ENV ")).findFirst().orElseThrow();
    }
}
