package com.shiver.cleanroomturbo.runtime.classloader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.runtime.bytecode.TransformerRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.discovery.ModDiscoveryRuntimeHelper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class RuntimeUnitTests {

    @Test
    void classFileEntryMatchesRegexIdentically() {
        Pattern regex = Pattern.compile("[^\\s$]+(\\$\\S+)?\\.class$");
        String[] samples = {
            "com/example/Test.class",
            "com/example/Test$Inner.class",
            "com/example/Test$1$2.class",
            "A.class",
            "$Inner.class",
            "com/example/Bad$.class",
            "com/example/With Space.class",
            "com/example/Test$With Space.class",
            "com/example/Test.txt",
            ".class",
            "a/b/c",
            "a$b$c.class",
            "META-INF/versions/21/Foo.class"
        };
        for (String s : samples) {
            assertEquals(
                    regex.matcher(s).matches(),
                    ModDiscoveryRuntimeHelper.isClassFileEntry(s),
                    "Mismatch for sample: " + s);
        }
    }

    @Test
    void bytePatternMatcherFindsAsciiPatterns() {
        byte[] buf = new byte[128];
        byte[] sub = "Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sub, 0, buf, 40, sub.length);
        assertTrue(TransformerRuntimeHelper.containsSubscribeEvent(buf));
        assertFalse(TransformerRuntimeHelper.containsSideOnly(buf));

        byte[] clientOnlySide =
                "Lnet/minecraftforge/fml/relauncher/SideOnly; CLIENT".getBytes(StandardCharsets.US_ASCII);
        assertTrue(TransformerRuntimeHelper.containsSideOnly(clientOnlySide));
        assertFalse(TransformerRuntimeHelper.containsOtherSideOnly(clientOnlySide, "CLIENT"));
        assertTrue(TransformerRuntimeHelper.containsOtherSideOnly(clientOnlySide, "SERVER"));

        byte[] serverOnlySide =
                "Lnet/minecraftforge/fml/relauncher/SideOnly; SERVER".getBytes(StandardCharsets.US_ASCII);
        assertTrue(TransformerRuntimeHelper.containsOtherSideOnly(serverOnlySide, "CLIENT"));
        assertFalse(TransformerRuntimeHelper.containsOtherSideOnly(serverOnlySide, "SERVER"));
    }

    @Test
    void archiveResourceIndexPreservesOrderManifestsAndFallbacks(@TempDir Path dir) throws Exception {
        Path jar1 = dir.resolve("first mod#1.jar");
        Path jar2 = dir.resolve("second.jar");
        Path dirFallback = dir.resolve("resdir");
        Files.createDirectories(dirFallback.resolve("assets/test"));
        Files.writeString(dirFallback.resolve("assets/test/dirfile.txt"), "from-dir");

        writeTestJar(
                jar1,
                "first-val",
                Map.of(
                        "com/mod/shared.txt", "one",
                        "com/mod/Alpha.class", "fake-alpha-1",
                        "META-INF/versions/21/com/mod/MrClass.class", "mr-21"));
        writeTestJar(
                jar2,
                "second-val",
                Map.of(
                        "com/mod/shared.txt", "two",
                        "com/mod/Beta.class", "fake-beta-2"));

        try (URLClassLoader cl =
                new URLClassLoader(new URL[] {jar1.toUri().toURL()}, getClass().getClassLoader())) {
            ArchiveResourceIndex.registerInitialUrls(cl, new URL[] {jar1.toUri().toURL()});
            ArchiveResourceIndex.onAddUrl(cl, jar2.toUri().toURL());
            ArchiveResourceIndex.onAddUrl(cl, dirFallback.toUri().toURL());
            try {
                URL shared = ArchiveResourceIndex.findResource(cl, "com/mod/shared.txt");
                assertNotNull(shared);
                var conn = shared.openConnection();
                conn.setUseCaches(false);
                try (var in = conn.getInputStream()) {
                    assertEquals("one", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }

                List<URL> allShared = ArchiveResourceIndex.findResourcesList(cl, "com/mod/shared.txt");
                assertEquals(2, allShared.size());

                Map<String, byte[]> cache = new HashMap<>();
                var resolved =
                        ArchiveResourceIndex.resolveForFindClass(cl, "com/mod/Beta.class", "com.mod.Beta", true, cache);
                assertNotNull(resolved);
                assertEquals("fake-beta-2", new String(resolved.bytes, StandardCharsets.UTF_8));
                assertNotNull(resolved.manifest);
                assertFalse(resolved.jarHasSealed);
                assertNull(resolved.signers);

                var noMetaResolved = ArchiveResourceIndex.resolveForFindClass(
                        cl, "com/mod/Beta.class", "com.mod.Beta", false, cache);
                assertNotNull(noMetaResolved);
                assertEquals("fake-beta-2", new String(noMetaResolved.bytes, StandardCharsets.UTF_8));
                assertNull(noMetaResolved.manifest);
                assertFalse(noMetaResolved.jarHasSealed);
                assertNull(noMetaResolved.signers);

                URL mr = ArchiveResourceIndex.findResource(cl, "com/mod/MrClass.class");
                assertNotNull(mr);

                URL dirRes = ArchiveResourceIndex.findResource(cl, "assets/test/dirfile.txt");
                assertNotNull(dirRes);
                try (var in = dirRes.openStream()) {
                    assertEquals("from-dir", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }

                ArchiveResourceIndex idx = ArchiveResourceIndex.forLoader(cl);
                assertFalse(idx.hasFallbackUrls());
                assertTrue(idx.mayContainClass("com.mod.Beta"));
                assertFalse(ArchiveResourceIndex.shouldBypassParent(cl, "java.lang.String"));
                assertTrue(ArchiveResourceIndex.shouldBypassParent(cl, "com.mod.Beta"));

                Set<String> negCache = new HashSet<>();
                byte[] missing = ArchiveResourceIndex.getClassBytesFromIndex(cl, "non.existent.Foo", cache, negCache);
                assertNull(missing);
                assertTrue(negCache.contains("non.existent.Foo"));

                ArchiveResourceIndex.onAddUrl(cl, new URL("https://example.invalid/mod.jar"));
                assertTrue(idx.hasFallbackUrls());
            } finally {
                ArchiveResourceIndex idx = ArchiveResourceIndex.forLoader(cl);
                if (idx != null) {
                    idx.close();
                }
            }
        }
    }

    @Test
    void readStreamFullyPreservesBytesWhenAvailableIsNonZero() throws IOException {
        byte[] payload = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        try (var in = new ByteArrayInputStream(payload) {
            @Override
            public synchronized int available() {
                return super.available() > 0 ? super.available() : 1; // simulate ZipInflater non-zero available()
            }
        }) {
            byte[] read = ArchiveResourceIndex.readStreamFully(in, payload.length);
            assertArrayEquals(payload, read);
        }
    }

    @Test
    void windowsReservedNameLookupDoesNotStackOverflow(@TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("reserved.jar");
        writeTestJar(jar, "test", Map.of("com/mod/Normal.class", "normal"));

        try (URLClassLoader cl =
                new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader())) {
            ArchiveResourceIndex.registerInitialUrls(cl, new URL[] {jar.toUri().toURL()});
            try {
                Map<String, byte[]> cache = new HashMap<>();
                Set<String> negCache = new HashSet<>();
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(cl, "Config", cache, negCache));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(
                        cl, "contenttweaker\\Avaritia_items", cache, negCache));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(cl, "con", cache, negCache));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(cl, "CON_", cache, negCache));
            } finally {
                ArchiveResourceIndex idx = ArchiveResourceIndex.forLoader(cl);
                if (idx != null) {
                    idx.close();
                }
            }
        }
    }

    @Test
    void checkEventSuperFastResolvesHierarchyWithoutLoadClass(@TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("events.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
            writeClassEntry(jos, "com/test/BaseNonEvent", "java/lang/Object");
            writeClassEntry(jos, "com/test/SubNonEvent", "com/test/BaseNonEvent");
            writeClassEntry(jos, "com/test/MidEvent", "net/minecraftforge/fml/common/eventhandler/Event");
            writeClassEntry(jos, "com/test/LeafEvent", "com/test/MidEvent");
        }

        try (URLClassLoader cl = new URLClassLoader(
                new URL[] {jar.toUri().toURL()}, getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) {
                throw new AssertionError("checkEventSuperFast must not trigger ClassLoader.loadClass for " + name);
            }
        }) {
            ArchiveResourceIndex.registerInitialUrls(cl, new URL[] {jar.toUri().toURL()});
            try {
                assertEquals(0, TransformerRuntimeHelper.checkEventSuperFast(cl, "java/lang/Object"));
                assertEquals(0, TransformerRuntimeHelper.checkEventSuperFast(cl, "com/test/SubNonEvent"));
                assertEquals(1, TransformerRuntimeHelper.checkEventSuperFast(cl, "com/test/LeafEvent"));
                assertEquals(-1, TransformerRuntimeHelper.checkEventSuperFast(cl, "com/test/DoesNotExist"));
                assertNotNull(ArchiveResourceIndex.getRawClassBytesQuiet(cl, "com/test/LeafEvent"));
            } finally {
                ArchiveResourceIndex idx = ArchiveResourceIndex.forLoader(cl);
                if (idx != null) {
                    idx.close();
                }
            }
        }
    }

    @Test
    void fastJarEntryUrlMatchesStandardUrlParsing(@TempDir Path tempDir) throws Exception {
        Path jarFile = tempDir.resolve("sample mod.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            writeClassEntry(jos, "pkg/Demo", "java/lang/Object");
        }
        URL jarUrl = jarFile.toUri().toURL();
        String encoded = ArchiveResourceIndex.encodeJarPath("pkg/Demo.class");
        URL legacy = new URL("jar:" + jarUrl.toExternalForm() + "!/" + encoded);
        URL fast = new URL("jar", "", -1, jarUrl.toExternalForm() + "!/" + encoded);

        assertEquals(legacy.toExternalForm(), fast.toExternalForm());
        assertEquals(legacy.getProtocol(), fast.getProtocol());
        assertEquals(legacy.getHost(), fast.getHost());
        assertEquals(legacy.getPort(), fast.getPort());
        assertEquals(legacy.getFile(), fast.getFile());
        assertEquals(legacy, fast);
        var conn = fast.openConnection();
        conn.setUseCaches(false);
        try (var in = conn.getInputStream()) {
            assertTrue(in.readAllBytes().length > 16);
        }
    }

    private static void writeClassEntry(JarOutputStream jos, String internalName, String superInternalName)
            throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superInternalName, null);
        cw.visitEnd();
        jos.putNextEntry(new JarEntry(internalName + ".class"));
        jos.write(cw.toByteArray());
        jos.closeEntry();
    }

    private static void writeTestJar(Path path, String specVendor, Map<String, String> entries) throws IOException {
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VENDOR, specVendor);
        mf.getMainAttributes().putValue("Multi-Release", "true");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(path), mf)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                jos.putNextEntry(new JarEntry(e.getKey()));
                jos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
    }
}
