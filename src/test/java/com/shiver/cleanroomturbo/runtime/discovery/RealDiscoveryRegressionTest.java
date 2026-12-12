package com.shiver.cleanroomturbo.runtime.discovery;

import com.shiver.cleanroomturbo.runtime.cache.ArchiveFingerprints;
import com.shiver.cleanroomturbo.runtime.cache.CacheFixtures;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import com.shiver.cleanroomturbo.runtime.integration.RealJarPatchVerificationTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.jar.*;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class RealDiscoveryRegressionTest {
    private static final String MOD = "Lnet/minecraftforge/fml/common/Mod;", OTHER = "Lexample/OtherMod;";
    private static final String UNICODE = "Lexample/\uD835\uDC9C;";
    private static final FileTime STAMP = FileTime.fromMillis(1600000000000L);

    @Test void cachedCandidateHeadersPreserveForgeParserResults(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries(); var hashes = new ArchiveFingerprints()) {
            var reader = ForgeDiscoveryReader.bind(loader);
            assertTrue(DiscoveryClassCache.supports(reader));
            Path file = dir.resolve("ordered.jar"), cacheFile = dir.resolve("discovery-classes.bin");
            var type = new ClassWriter(0);
            type.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "example/Annotated", null, "example/Parent", new String[]{"example/Api"});
            var container = type.visitAnnotation(OTHER, false);
            annotate(container.visitAnnotation("sub", MOD), "nested");
            container.visitEnum("key", "Lexample/Test;", "ONE");
            container.visit("ints", new int[]{1, 2});
            container.visitEnd();
            annotate(type.visitField(1, "value", "I", null, null).visitAnnotation(MOD, true), "field");
            var method = type.visitMethod(1, "call", "(I)V", null, null);
            annotate(method.visitAnnotation(MOD, false), "method");
            annotate(method.visitAnnotation(OTHER, true), "visible");
            method.visitCode(); method.visitInsn(Opcodes.RETURN); method.visitMaxs(0, 2); method.visitEnd();
            var entries = new LinkedHashMap<String, byte[]>();
            entries.put("z/Ordered.class", type.toByteArray());
            entries.put("a/Plain.class", fixture("Plain").toByteArray());
            writeJar(file, entries);
            CacheFixtures.hash(hashes, file).join();
            var reference = ModDiscoveryRuntimeHelper.scanSingleJar(file.toFile(), reader);
            for (int pass = 0; pass < 2; pass++) {
                try (var cache = CacheFixtures.open(cacheFile, 1<<20, 2<<20)) {
                    cache.awaitReady();
                    var store = new DiscoveryClassCache.Store(cache, hashes);
                    var actual = ModDiscoveryRuntimeHelper.scanSingleJar(file.toFile(), reader, store);
                    assertEquals(pass, cache.stats().memoryHits());
                    assertEquals(2, actual.entries.size());
                    for (int i = 0; i < 2; i++) {
                        var expected = reference.entries.get(i);
                        var result = actual.entries.get(i);
                        assertEquals(expected.entryName, result.entryName);
                        assertNotSame(expected.parser, result.parser);
                        for (String getter : List.of("getASMType", "getClassVersion", "getASMSuperType")) {
                            var read = result.parser.getClass().getMethod(getter);
                            assertEquals(read.invoke(expected.parser), read.invoke(result.parser));
                        }
                        var interfaces = result.parser.getClass().getDeclaredField("interfaces");
                        interfaces.setAccessible(true);
                        assertEquals(interfaces.get(expected.parser), interfaces.get(result.parser));
                        var before = (List<?>) reader.annotations().invoke(expected.parser);
                        var after = (List<?>) reader.annotations().invoke(result.parser);
                        assertEquals(before.size(), after.size());
                        for (int j = 0; j < before.size(); j++) {
                            var a = before.get(j);
                            var b = after.get(j);
                            for (String getter : List.of("getType", "getMember", "getASMType")) {
                                var read = a.getClass().getMethod(getter);
                                assertEquals(read.invoke(a), read.invoke(b));
                            }
                            var left = (Map<?,?>) reader.values().invoke(a);
                            var right = (Map<?,?>) reader.values().invoke(b);
                            assertEquals(left.keySet(), right.keySet());
                            assertEquals(left.get("modid"), right.get("modid"));
                            assertArrayEquals((int[]) left.get("ints"), (int[]) right.get("ints"));
                        }
                    }
                    if (pass == 1) {
                        cache.clearResidentBytes();
                        assertEquals(0, cache.stats().memoryBytes());
                        assertEquals(2, ModDiscoveryRuntimeHelper.scanSingleJar(file.toFile(), reader, store).entries.size());
                        assertEquals(1, cache.stats().diskHits());
                        CacheFixtures.put(cache, store.key(file), new byte[]{1,2,3});
                        assertEquals(2, ModDiscoveryRuntimeHelper.scanSingleJar(file.toFile(), reader, store).entries.size());
                    }
                }
            }
        }
    }

    @Test void candidateCacheInvalidatesSameSizeSameTimestampAcrossLaunches(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries();
             var cache = CacheFixtures.open(dir.resolve("discovery-classes.bin"), 1<<20, 2<<20)) {
            var reader = ForgeDiscoveryReader.bind(loader);
            Path file = dir.resolve("same.jar");
            for (String id : List.of("foo", "bar")) {
                var type = fixture("Example");
                annotate(type.visitAnnotation(MOD, true), id);
                writeJar(file, Map.of("Example.class", type.toByteArray()));
                try (var hashes = new ArchiveFingerprints()) {
                    try (var input = Files.newInputStream(file)) {
                        assertEquals(Sha256.of(file), CacheFixtures.forDiscovery(hashes, file, input));
                    }
                    assertEquals(Sha256.of(file), hashes.ready(file));
                    var store = new DiscoveryClassCache.Store(cache, hashes);
                    for (int i = 0; i < 2; i++) {
                        var result = ModDiscoveryRuntimeHelper.scanSingleJar(file.toFile(), reader, store);
                        var annotation = ((List<?>) reader.annotations().invoke(result.entries.getFirst().parser)).getFirst();
                        assertEquals(id, ((Map<?,?>)reader.values().invoke(annotation)).get("modid"));
                    }
                }
            }
            assertEquals(2, cache.stats().memoryHits());
        }
    }

    @Test void preservesForgeAnnotationOrderIncludingNestedOnlyAndNonBmpDescriptors(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries()) {
            Path jar = dir.resolve("ordered.jar");
            var main = fixture("Example");
            annotate(main.visitAnnotation(MOD, true), "a");
            annotate(main.visitAnnotation(OTHER, true), "b");
            var container = main.visitAnnotation("Lexample/Container;", true);
            annotate(container.visitAnnotation("value", MOD), "nested");
            container.visitEnd();
            var nestedOnly = fixture("NestedOnly");
            var another = nestedOnly.visitAnnotation("Lexample/Container;", true);
            annotate(another.visitAnnotation("value", UNICODE), "unicode");
            another.visitEnd();
            var entries = new LinkedHashMap<String, byte[]>();
            entries.put("Example.class", main.toByteArray());
            entries.put("NestedOnly.class", nestedOnly.toByteArray());
            entries.put("Plain.class", fixture("Plain").toByteArray());
            writeJar(jar, entries);
            assertEquals(List.of("b", "a", "nested", "unicode"),
                    scan(jar, Set.of(MOD, OTHER, UNICODE), loader, null, false).modIds);
        }
    }

    @Test void sameSizeSameTimeJarAndMetaChangesInvalidateWarmCache(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries()) {
            Path jar = dir.resolve("sample.jar"), meta = dir.resolve("sample.jar.meta"), cache = dir.resolve(DiscoveryDiskCache.FILE_NAME);
            var first = fixture("Example");
            annotate(first.visitAnnotation(MOD, true), "foo");
            writeJar(jar, Map.of("Example.class", first.toByteArray()));
            long jarSize = Files.size(jar);
            writeMeta(meta, "Old");
            long metaSize = Files.size(meta);
            var cold = scan(jar, Set.of(MOD), loader, cache, false);
            assertEquals(List.of("foo"), cold.modIds);
            assertEquals("Old", cold.corePlugin);
            Files.setLastModifiedTime(cache, STAMP);
            assertEquals(List.of("foo"), scan(jar, Set.of(MOD), loader, cache, false).modIds);
            assertEquals(STAMP, Files.getLastModifiedTime(cache), "A warm hit should not republish the cache");

            var second = fixture("Example");
            annotate(second.visitAnnotation(MOD, true), "bar");
            writeJar(jar, Map.of("Example.class", second.toByteArray()));
            assertEquals(jarSize, Files.size(jar));
            assertEquals(STAMP, Files.getLastModifiedTime(jar));
            assertEquals(List.of("bar"), scan(jar, Set.of(MOD), loader, cache, false).modIds);
            writeMeta(meta, "New");
            assertEquals(metaSize, Files.size(meta));
            assertEquals(STAMP, Files.getLastModifiedTime(meta));
            assertEquals("New", scan(jar, Set.of(MOD), loader, cache, false).corePlugin);
            assertNull(scan(jar, Set.of(MOD), loader, cache, true).corePlugin);
            assertEquals("New", scan(jar, Set.of(MOD), loader, cache, false).corePlugin);
        }
    }

    @Test void parallelColdScanPreservesMetadataPrecedenceAndWarmHitsNeedNoForgeClasses(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries()) {
            Path a = dir.resolve("a.jar"), b = dir.resolve("b.jar"), cache = dir.resolve(DiscoveryDiskCache.FILE_NAME);
            var type = fixture("Example");
            annotate(type.visitAnnotation(MOD, true), "fromclass");
            writeJar(a, Map.of("Example.class", type.toByteArray(), "mcmod.info",
                    "[{\"modid\":\"frominfo\"}]".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            writeJar(b, Map.of("Plain.class", fixture("Plain").toByteArray()));
            var files = List.of(a.toFile(), b.toFile());
            for (var activeLoader : List.of(loader, ClassLoader.getPlatformClassLoader())) {
                ModDiscoveryRuntimeHelper.preScanArchives(files, false, Set.of(MOD), activeLoader, cache);
                assertEquals(List.of("frominfo", "fromclass"), ModDiscoveryRuntimeHelper.takeEarlyScanned(a.toFile()).modIds);
                assertEquals(List.of(), ModDiscoveryRuntimeHelper.takeEarlyScanned(b.toFile()).modIds);
            }
        }
    }

    @Test void genuineSignedArchiveAlwaysGoesBackToForge(@TempDir Path dir) throws Exception {
        try (var loader = RealJarPatchVerificationTest.gameLibraries()) {
            Path jar = dir.resolve("signed.jar"), cache = dir.resolve(DiscoveryDiskCache.FILE_NAME);
            var type = fixture("Example");
            annotate(type.visitAnnotation(MOD, true), "signed");
            writeJar(jar, Map.of("Example.class", type.toByteArray()));
            var unsigned = scan(jar, Set.of(MOD), loader, cache, false);
            assertEquals(List.of("signed"), unsigned.modIds);
            jdkTool(dir, "keytool", "-genkeypair", "-keyalg", "EC", "-alias", "fixture", "-dname", "CN=Test",
                    "-keystore", "test.p12", "-storepass", "changeit", "-validity", "2");
            jdkTool(dir, "jarsigner", "-keystore", "test.p12", "-storepass", "changeit", "signed.jar", "fixture");
            try (var verified = new JarFile(jar.toFile())) {
                var entry = verified.getJarEntry("Example.class");
                try (var in = verified.getInputStream(entry)) { in.readAllBytes(); }
                assertNotNull(entry.getCodeSigners());
            }
            // Even a matching pre-existing record must not substitute for live verification.
            DiscoveryDiskCache.save(cache, MOD, Map.of(jar.toString(), new DiscoveryDiskCache.Entry(Sha256.of(jar), "", unsigned)));
            assertNull(scan(jar, Set.of(MOD), loader, cache, false));
            assertTrue(DiscoveryDiskCache.load(cache, MOD).isEmpty());
            assertNull(scan(jar, Set.of(MOD), loader, null, false));
            assertNull(ModDiscoveryRuntimeHelper.scanSingleJar(jar.toFile(), ForgeDiscoveryReader.bind(loader)));
        }
    }

    private static void jdkTool(Path dir, String tool, String... args) throws Exception {
        String exe = tool + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : "");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", exe).toString()));
        Collections.addAll(command, args);
        var process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String diagnostic;
        try (var out = process.getInputStream()) { diagnostic = new String(out.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        assertEquals(0, process.waitFor(), diagnostic);
    }

    private static ModDiscoveryRuntimeHelper.EarlyScannedJar scan(Path jar, Set<String> types, ClassLoader loader,
                                                                 Path cache, boolean disableMeta) {
        ModDiscoveryRuntimeHelper.preScanArchives(List.of(jar.toFile()), disableMeta, types, loader, cache);
        return ModDiscoveryRuntimeHelper.takeEarlyScanned(jar.toFile());
    }

    private static ClassWriter fixture(String name) {
        var out = new ClassWriter(0);
        out.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        return out;
    }

    private static void annotate(AnnotationVisitor visitor, String id) { visitor.visit("modid", id); visitor.visitEnd(); }

    private static void writeMeta(Path file, String plugin) throws Exception {
        Files.writeString(file, "Manifest-Version: 1.0\r\nFMLCorePlugin: " + plugin + "\r\n\r\n");
        Files.setLastModifiedTime(file, STAMP);
    }

    private static void writeJar(Path file, Map<String, byte[]> entries) throws Exception {
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            for (var kv : entries.entrySet()) {
                var entry = new JarEntry(kv.getKey());
                var crc = new CRC32(); crc.update(kv.getValue());
                entry.setMethod(JarEntry.STORED); entry.setSize(kv.getValue().length); entry.setCrc(crc.getValue());
                entry.setTime(STAMP.toMillis());
                out.putNextEntry(entry); out.write(kv.getValue()); out.closeEntry();
            }
        }
        Files.setLastModifiedTime(file, STAMP);
    }
}
