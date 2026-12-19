package com.shiver.cleanroomturbo.runtime.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import com.shiver.cleanroomturbo.runtime.forge.ConfigurationRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.transform.TransformChainCache;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Verifies the Cleanroom-Turbo startup optimizations:
 * 1) Delegated legacy transformer caching with ReEntranceLock exclusion preservation
 * 2) Forge Configuration.save() change detection (create / skip / recreate / external overwrite)
 * 3) ArchiveResourceIndex definite-miss sentinel with null-returning custom fallback URLs
 */
public class TurboBatch2OptimizationTest {

    @Test
    void configurationSaveHelperSkipsUnchangedAndHandlesDeleteOrExternalEdit(@TempDir Path dir) throws Exception {
        File cfg = dir.resolve("sub").resolve("sample.cfg").toFile();
        byte[] content1 = "# Configuration file\n\ngeneral {\n    B:flag=true\n}\n".getBytes(StandardCharsets.UTF_8);
        byte[] content2 = "# Configuration file\n\ngeneral {\n    B:flag=false\n}\n".getBytes(StandardCharsets.UTF_8);

        // 1. Initial write creates parent dir and file
        var before = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertTrue(cfg.isFile());
        assertArrayEquals(content1, Files.readAllBytes(cfg.toPath()));
        assertEquals(before.written() + 1, ConfigurationRuntimeHelper.stats().written());
        FileTime mtime1 = Files.getLastModifiedTime(cfg.toPath());

        // 2. Identical save skips disk write without modifying mtime
        var s2 = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertEquals(s2.written(), ConfigurationRuntimeHelper.stats().written());
        assertEquals(s2.skipped() + 1, ConfigurationRuntimeHelper.stats().skipped());
        assertEquals(mtime1, Files.getLastModifiedTime(cfg.toPath()));

        // 3. An external edit preserving both size and modification time must still overwrite back
        byte[] edited = content1.clone();
        edited[0] = '!';
        Files.write(cfg.toPath(), edited);
        Files.setLastModifiedTime(cfg.toPath(), mtime1);
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertArrayEquals(content1, Files.readAllBytes(cfg.toPath()));
        assertEquals(s2.written() + 1, ConfigurationRuntimeHelper.stats().written());

        // 4. Subsequent identical save skips disk write again
        var s3 = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertEquals(s3.written(), ConfigurationRuntimeHelper.stats().written());
        assertEquals(s3.skipped() + 1, ConfigurationRuntimeHelper.stats().skipped());

        // 5. External deletion must recreate the file
        assertTrue(cfg.delete());
        var s4 = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertTrue(cfg.isFile());
        assertArrayEquals(content1, Files.readAllBytes(cfg.toPath()));
        assertEquals(s4.written() + 1, ConfigurationRuntimeHelper.stats().written());

        // 6. External modification (same length, different content & mtime) must overwrite back
        Files.write(cfg.toPath(), "# Configuration file\n\ngeneral {\n    B:flag=XXXX\n}\n".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(cfg.toPath(), FileTime.fromMillis(mtime1.toMillis() + 5000L));
        var s5 = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content1);
        }
        assertArrayEquals(content1, Files.readAllBytes(cfg.toPath()));
        assertEquals(s5.written() + 1, ConfigurationRuntimeHelper.stats().written());

        // 7. Content change writes updated bytes
        var s6 = ConfigurationRuntimeHelper.stats();
        try (OutputStream out = ConfigurationRuntimeHelper.openSaveStream(cfg)) {
            out.write(content2);
        }
        assertArrayEquals(content2, Files.readAllBytes(cfg.toPath()));
        assertEquals(s6.written() + 1, ConfigurationRuntimeHelper.stats().written());
    }

    @Test
    void archiveIndexReturnsNotFoundSentinelForMissingClassWithNullFallbackUrl(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("mod.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
            jos.putNextEntry(new JarEntry("demo/Present.class"));
            jos.write("present-bytes".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        Map<String, byte[]> dynamic = new ConcurrentHashMap<>();
        URL asmgenUrl = new URL("asmgen", "", -1, "/", new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) {
                String path = u.getPath();
                if (path != null && path.startsWith("/")) {
                    path = path.substring(1);
                }
                byte[] data = path == null ? null : dynamic.get(path);
                if (data == null) {
                    return null; // Matches FML asmgen:/ behavior that triggers JDK URLClassPath$Loader NPE
                }
                return new URLConnection(u) {
                    @Override
                    public void connect() {}

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(data);
                    }
                };
            }
        });

        URL[] urls = {jar.toUri().toURL(), asmgenUrl};
        try (URLClassLoader loader = new URLClassLoader(urls, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                Set<String> neg = ConcurrentHashMap.newKeySet();
                // Present class resolves from JAR index
                byte[] present = ArchiveResourceIndex.getClassBytesOrNotFound(loader, "demo.Present", null, neg);
                assertArrayEquals("present-bytes".getBytes(StandardCharsets.UTF_8), present);

                // Missing class returns NOT_FOUND_BYTES sentinel without throwing or polluting negative cache
                byte[] miss = ArchiveResourceIndex.getClassBytesOrNotFound(loader, "demo.Absent", null, neg);
                assertSame(ArchiveResourceIndex.NOT_FOUND_BYTES, miss);
                assertFalse(neg.contains("demo.Absent"));

                // resolveForFindClassOrNotFound also returns NOT_FOUND_RESOLVED sentinel on miss
                var resMiss = ArchiveResourceIndex.resolveForFindClassOrNotFound(
                        loader, "demo/Absent.class", "demo.Absent", false, null);
                assertSame(ArchiveResourceIndex.NOT_FOUND_RESOLVED, resMiss);

                // Dynamically registered class later appears in asmgen:/ and is read directly
                dynamic.put("demo/Absent.class", "dynamic-bytes".getBytes(StandardCharsets.UTF_8));
                byte[] dynHit = ArchiveResourceIndex.getClassBytesOrNotFound(loader, "demo.Absent", null, neg);
                assertArrayEquals("dynamic-bytes".getBytes(StandardCharsets.UTF_8), dynHit);
            } finally {
                ArchiveResourceIndex idx = ArchiveResourceIndex.forLoader(loader);
                if (idx != null) {
                    idx.close();
                }
            }
        }
    }

    public static final class FakeLock {
        private boolean set;

        public FakeLock clear() {
            set = false;
            return this;
        }

        public boolean isSet() {
            return set;
        }

        public void markSet() {
            set = true;
        }
    }

    public static final class FakeProvider {
        final List<String> excluded = new ArrayList<>();

        public void addTransformerExclusion(String name) {
            excluded.add(name);
        }
    }

    public static final class TestHooks {
        public static volatile FakeLock activeLock;
        public static final AtomicInteger delegatedCalls = new AtomicInteger();

        public static byte[] onDelegated(String name, String target, byte[] bytes) {
            delegatedCalls.incrementAndGet();
            if (activeLock != null) {
                activeLock.markSet();
            }
            return bytes;
        }
    }

    private static Object newDynamicLegacyTransformer(String clsName, String hookMethod) throws Exception {
        TestClassLoader tcl = new TestClassLoader(TurboBatch2OptimizationTest.class.getClassLoader());
        ClassWriter iface = new ClassWriter(0);
        iface.visit(
                Opcodes.V1_8,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                "org/spongepowered/asm/service/ILegacyClassTransformer",
                null,
                "java/lang/Object",
                null);
        iface.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "getName", "()Ljava/lang/String;", null, null)
                .visitEnd();
        iface.visitMethod(
                        Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                        "transformClassBytes",
                        "(Ljava/lang/String;Ljava/lang/String;[B)[B",
                        null,
                        null)
                .visitEnd();
        iface.visitEnd();
        tcl.define(iface.toByteArray());

        String internal = clsName.replace('.', '/');
        String hooksInternal = TestHooks.class.getName().replace('.', '/');
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", new String[] {
            "org/spongepowered/asm/service/ILegacyClassTransformer"
        });
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor gn = cw.visitMethod(Opcodes.ACC_PUBLIC, "getName", "()Ljava/lang/String;", null, null);
        gn.visitCode();
        gn.visitLdcInsn(clsName);
        gn.visitInsn(Opcodes.ARETURN);
        gn.visitMaxs(1, 1);
        gn.visitEnd();

        MethodVisitor tr = cw.visitMethod(
                Opcodes.ACC_PUBLIC, "transformClassBytes", "(Ljava/lang/String;Ljava/lang/String;[B)[B", null, null);
        tr.visitCode();
        tr.visitVarInsn(Opcodes.ALOAD, 1);
        tr.visitVarInsn(Opcodes.ALOAD, 2);
        tr.visitVarInsn(Opcodes.ALOAD, 3);
        tr.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                hooksInternal,
                hookMethod,
                "(Ljava/lang/String;Ljava/lang/String;[B)[B",
                false);
        tr.visitInsn(Opcodes.ARETURN);
        tr.visitMaxs(3, 4);
        tr.visitEnd();
        cw.visitEnd();

        return tcl.define(cw.toByteArray()).getDeclaredConstructor().newInstance();
    }

    @Test
    void delegatedLegacyPreservesReentrantExclusionAndSkipsCachingOnTrigger() throws Throwable {
        FakeLock lock = new FakeLock();
        FakeProvider provider = new FakeProvider();
        TestHooks.delegatedCalls.set(0);
        TestHooks.activeLock = lock;
        Object reentrantTr = newDynamicLegacyTransformer("demo.ReentrantTransformer", "onDelegated");
        byte[] sample = {1, 2, 3, 4};

        try {
            byte[] out = TransformChainCache.runDelegatedLegacy(
                    List.of(reentrantTr), lock, provider, "demo.Target", "demo.Target", sample);
            assertArrayEquals(sample, out);
            assertEquals(1, TestHooks.delegatedCalls.get());
            assertEquals(List.of("demo.ReentrantTransformer"), provider.excluded);
            assertFalse(lock.isSet());
        } finally {
            TestHooks.activeLock = null;
        }
    }

    @Test
    void directLegacyUsesTransformClassBytesEvenWhenBothInterfacesArePresent() throws Throwable {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var ordinary = game.loadClass("net.minecraft.launchwrapper.IClassTransformer");
            var legacy = game.loadClass("org.spongepowered.asm.service.ILegacyClassTransformer");
            Object both = Proxy.newProxyInstance(game, new Class<?>[] {ordinary, legacy},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "transform" -> new byte[] {1};
                        case "transformClassBytes" -> new byte[] {2};
                        default -> throw new AssertionError(method);
                    });
            Object wrapped = game.loadClass("org.spongepowered.asm.service.mojang.LegacyTransformerHandle")
                    .getConstructor(ordinary).newInstance(both);
            assertArrayEquals(new byte[] {2}, TransformChainCache.runDelegatedLegacy(
                    List.of(both), null, null, "A", "A", new byte[1]));
            assertArrayEquals(new byte[] {1}, TransformChainCache.runDelegatedLegacy(
                    List.of(wrapped), null, null, "A", "A", new byte[1]));
        }
    }
}
